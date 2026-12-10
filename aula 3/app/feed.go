package main

import (
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"log"
	"math/rand/v2"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
)

var (
	postsCreated  = promauto.NewCounterVec(prometheus.CounterOpts{Name: "posts_created_total", Help: "Posts publicados."}, []string{"author_kind"})
	feedReads     = promauto.NewCounterVec(prometheus.CounterOpts{Name: "feed_reads_total", Help: "Leituras do feed por modo e resultado."}, []string{"mode", "result"})
	feedAuthors   = promauto.NewHistogram(prometheus.HistogramOpts{Name: "feed_authors_scanned", Help: "Autores consultados para montar uma página (V1 e ramo pull do V3).", Buckets: []float64{1, 10, 50, 100, 250, 500, 1000, 2500, 5000}})
	feedDeduped   = promauto.NewCounter(prometheus.CounterOpts{Name: "feed_merge_deduped_total", Help: "Posts que vieram das duas fontes e foram deduplicados no merge (V3)."})
	feedSourceErr = promauto.NewCounterVec(prometheus.CounterOpts{Name: "feed_source_failures_total", Help: "Falhas de uma fonte no merge (V3) e o que a API fez."}, []string{"policy"})
)

// ---------- dados iniciais ----------

// seed cria a multidão da história: os autores que o Rafa segue (para o V1
// sentir o custo) e os seguidores do perfil gigante (para o V2 estourar).
func (a *API) seed(ctx context.Context) {
	var n int
	a.db.QueryRow(ctx, `SELECT count(*) FROM users`).Scan(&n)
	if n > 10 {
		return
	}
	rafaFollows := envInt("RAFA_FOLLOWS", 500)
	postsPer := envInt("POSTS_PER_AUTHOR", 20)
	fans := envInt("CELEB_FOLLOWERS", 300000)
	start := time.Now()
	log.Printf("seed: %d autores seguidos pelo Rafa, %d posts cada, %d seguidores da estrela…", rafaFollows, postsPer, fans)
	steps := []struct{ what, sql string }{
		{"autores", fmt.Sprintf(`INSERT INTO users (id, username, name)
			SELECT 1000 + i, 'autor' || i, 'Autor ' || i FROM generate_series(0, %d) i`, rafaFollows-1)},
		{"rafa segue", fmt.Sprintf(`INSERT INTO follows (follower_id, followee_id)
			SELECT 2, 1000 + i FROM generate_series(0, %d) i`, rafaFollows-1)},
		{"posts antigos", fmt.Sprintf(`INSERT INTO posts (author_id, caption, created_at)
			SELECT 1000 + a, 'Post ' || p || ' do autor ' || a,
			       now() - interval '7 days' * random()
			FROM generate_series(0, %d) a, generate_series(1, %d) p
			ORDER BY 3`, rafaFollows-1, postsPer)},
		{"posts da história", `INSERT INTO posts (author_id, caption, created_at) VALUES
			(1, 'Cachoeira no fim da trilha', now() - interval '3 hours'),
			(3, 'Mapa da trilha de sábado',  now() - interval '2 hours'),
			(5, 'Bom dia, trilheiros!',      now() - interval '90 minutes'),
			(1, 'Pôr do sol no mirante',     now() - interval '1 hour')`},
		{"fãs", fmt.Sprintf(`INSERT INTO users (id, username, name)
			SELECT 100000 + i, 'fa' || i, 'Fã ' || i FROM generate_series(0, %d) i`, fans-1)},
		{"fãs seguem a estrela", fmt.Sprintf(`INSERT INTO follows (follower_id, followee_id)
			SELECT 100000 + i, 5 FROM generate_series(0, %d) i`, fans-1)},
		{"contagem", `UPDATE users u SET followers_count = c.n
			FROM (SELECT followee_id, count(*) n FROM follows GROUP BY 1) c WHERE c.followee_id = u.id`},
		// O Feed Store já nasce com as timelines dos autores comuns, como se o V2
		// estivesse no ar antes. Os posts da estrela ficam de fora: 300 mil escritas.
		{"timelines", fmt.Sprintf(`INSERT INTO feed_items (user_id, post_id, created_at)
			SELECT f.follower_id, p.id, p.created_at FROM posts p
			JOIN users u ON u.id = p.author_id AND u.followers_count < %d
			JOIN follows f ON f.followee_id = p.author_id`, a.threshold)},
		{"analyze", `ANALYZE`},
	}
	for _, s := range steps {
		if _, err := a.db.Exec(ctx, s.sql); err != nil {
			log.Fatalf("seed (%s): %v", s.what, err)
		}
	}
	log.Printf("seed pronto em %s", time.Since(start).Round(time.Millisecond))
}

// ---------- publicar e seguir ----------

func (a *API) createPost(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	uid, err := users.id(ctx, a.db, r.Header.Get("X-User"))
	if err != nil {
		fail(w, 401, "%v", err)
		return
	}
	var in struct {
		Caption  string `json:"caption"`
		MediaURL string `json:"media_url"`
	}
	if decode(r, &in) != nil || strings.TrimSpace(in.Caption) == "" {
		fail(w, 400, "envie {\"caption\": \"...\"}")
		return
	}
	id, created, err := a.insertPost(ctx, uid, in.Caption)
	if err != nil {
		fail(w, 500, "%v", err)
		return
	}
	writeJSON(w, 201, map[string]any{"post_id": id, "created_at": created, "feed_mode": a.mode,
		"note": "aceito: o post está no Post Store; a distribuição é assíncrona"})
}

// insertPost grava o post e o evento de outbox no mesmo commit (slide 06).
func (a *API) insertPost(ctx context.Context, uid int64, caption string) (int64, time.Time, error) {
	tx, err := a.db.Begin(ctx)
	if err != nil {
		return 0, time.Time{}, err
	}
	defer tx.Rollback(ctx)
	var id int64
	var created time.Time
	var followers int
	if err := tx.QueryRow(ctx, `INSERT INTO posts (author_id, caption) VALUES ($1, $2) RETURNING id, created_at`,
		uid, caption).Scan(&id, &created); err != nil {
		return 0, created, err
	}
	tx.QueryRow(ctx, `SELECT followers_count FROM users WHERE id = $1`, uid).Scan(&followers)
	if _, err := tx.Exec(ctx, `INSERT INTO outbox (topic, payload) VALUES ('posts', jsonb_build_object('post_id', $1::bigint, 'author_id', $2::bigint))`,
		id, uid); err != nil {
		return 0, created, err
	}
	if err := tx.Commit(ctx); err != nil {
		return 0, created, err
	}
	kind := "comum"
	if followers >= a.threshold {
		kind = "gigante"
	}
	postsCreated.WithLabelValues(kind).Inc()
	a.kick()
	return id, created, nil
}

func (a *API) viral(w http.ResponseWriter, r *http.Request) {
	id, created, err := a.insertPost(r.Context(), 5, fmt.Sprintf("Trilha secreta revelada! (%s)", time.Now().Format("15:04:05")))
	if err != nil {
		fail(w, 500, "%v", err)
		return
	}
	var fans int
	a.db.QueryRow(r.Context(), `SELECT followers_count FROM users WHERE id = 5`).Scan(&fans)
	writeJSON(w, 201, map[string]any{"post_id": id, "created_at": created, "author": "estrela", "followers": fans, "feed_mode": a.mode})
}

func (a *API) follow(w http.ResponseWriter, r *http.Request)   { a.setFollow(w, r, true) }
func (a *API) unfollow(w http.ResponseWriter, r *http.Request) { a.setFollow(w, r, false) }

func (a *API) setFollow(w http.ResponseWriter, r *http.Request, on bool) {
	ctx := r.Context()
	me, err := users.id(ctx, a.db, r.Header.Get("X-User"))
	if err != nil {
		fail(w, 401, "%v", err)
		return
	}
	other, err := users.id(ctx, a.db, r.PathValue("username"))
	if err != nil {
		fail(w, 404, "%v", err)
		return
	}
	q := `WITH c AS (INSERT INTO follows (follower_id, followee_id) VALUES ($1, $2) ON CONFLICT DO NOTHING RETURNING 1)
		UPDATE users SET followers_count = followers_count + (SELECT count(*) FROM c) WHERE id = $2`
	if !on {
		q = `WITH c AS (DELETE FROM follows WHERE follower_id = $1 AND followee_id = $2 RETURNING 1)
		UPDATE users SET followers_count = followers_count - (SELECT count(*) FROM c) WHERE id = $2`
	}
	if _, err := a.db.Exec(ctx, q, me, other); err != nil {
		fail(w, 500, "%v", err)
		return
	}
	writeJSON(w, 200, map[string]any{"follower": r.Header.Get("X-User"), "followee": r.PathValue("username"), "following": on})
}

// ---------- ler o feed ----------

type feedItem struct {
	ID        int64     `json:"id"`
	Author    string    `json:"author"`
	Caption   string    `json:"caption"`
	CreatedAt time.Time `json:"created_at"`
	Source    string    `json:"source"` // pull | timeline | celeb | ambas
	authorID  int64
}

// O cursor é opaco para o app: base64 de "microssegundos:id" (slide 04).
func encodeCursor(t time.Time, id int64) string {
	return base64.RawURLEncoding.EncodeToString([]byte(fmt.Sprintf("%d:%d", t.UnixMicro(), id)))
}

func decodeCursor(s string) (time.Time, int64, bool) {
	b, err := base64.RawURLEncoding.DecodeString(s)
	if err != nil {
		return time.Time{}, 0, false
	}
	ts, id, ok := strings.Cut(string(b), ":")
	us, err1 := strconv.ParseInt(ts, 10, 64)
	n, err2 := strconv.ParseInt(id, 10, 64)
	if !ok || err1 != nil || err2 != nil {
		return time.Time{}, 0, false
	}
	return time.UnixMicro(us), n, true
}

// GET /api/feed?limit=20&cursor=… (ou &paging=offset&offset=N para comparar).
// O contrato é o mesmo nos três modos; só muda como a página é montada.
func (a *API) feed(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	uid, err := users.id(ctx, a.db, r.Header.Get("X-User"))
	if err != nil {
		fail(w, 401, "%v", err)
		return
	}
	q := r.URL.Query()
	limit := min(max(atoiDef(q.Get("limit"), 20), 1), 100)
	mode := a.mode
	if m := q.Get("mode"); m == "pull" || m == "push" || m == "hybrid" {
		mode = m // a interface pode comparar os modos lado a lado
	}
	var curT time.Time
	var curID int64
	hasCursor := false
	if c := q.Get("cursor"); c != "" {
		if curT, curID, hasCursor = decodeCursor(c); !hasCursor {
			fail(w, 400, "cursor inválido")
			return
		}
	}

	resp := map[string]any{"mode": mode, "limit": limit}
	var items []feedItem

	if q.Get("paging") == "offset" { // o jeito que quebra (slide 04)
		off := atoiDef(q.Get("offset"), 0)
		items, err = a.pullPage(ctx, uid, time.Time{}, 0, false, limit+1, off)
		resp["paging"] = "offset"
		if err == nil && len(items) > limit {
			resp["next_offset"] = off + limit
		}
	} else {
		switch mode {
		case "pull":
			items, err = a.pullPage(ctx, uid, curT, curID, hasCursor, limit+1, 0)
		case "push":
			items, err = a.timelinePage(ctx, uid, curT, curID, hasCursor, limit+1)
		case "hybrid":
			items, err = a.hybridPage(ctx, uid, curT, curID, hasCursor, limit+1, resp)
		}
		if err == nil && len(items) > limit {
			last := items[limit-1]
			resp["next_cursor"] = encodeCursor(last.CreatedAt, last.ID)
		}
	}
	if err != nil {
		var pe partialErr
		if errors.As(err, &pe) {
			feedReads.WithLabelValues(mode, "retry").Inc()
			resp["error"] = pe.Error()
			resp["retry_cursor"] = q.Get("cursor")
			writeJSON(w, 503, resp)
			return
		}
		feedReads.WithLabelValues(mode, "error").Inc()
		fail(w, 500, "%v", err)
		return
	}
	if len(items) > limit {
		items = items[:limit]
	}
	if items == nil {
		items = []feedItem{}
	}
	for i := range items {
		items[i].Author = users.username(ctx, a.db, items[i].authorID)
	}
	resp["items"] = items
	feedReads.WithLabelValues(mode, "ok").Inc()
	writeJSON(w, 200, resp)
}

func atoiDef(s string, def int) int {
	if n, err := strconv.Atoi(s); err == nil {
		return n
	}
	return def
}

// V1 · fan-out on read (slide 05): quem o Rafa segue × posts recentes desses autores.
func (a *API) pullPage(ctx context.Context, uid int64, t time.Time, id int64, hasCursor bool, n, offset int) ([]feedItem, error) {
	var authors int
	a.db.QueryRow(ctx, `SELECT count(*) FROM follows WHERE follower_id = $1`, uid).Scan(&authors)
	feedAuthors.Observe(float64(authors))
	rows, err := a.db.Query(ctx, `
		SELECT p.id, p.author_id, p.caption, p.created_at
		FROM follows f JOIN posts p ON p.author_id = f.followee_id
		WHERE f.follower_id = $1
		  AND ($2::boolean = false OR (p.created_at, p.id) < ($3, $4))
		ORDER BY p.created_at DESC, p.id DESC
		LIMIT $5 OFFSET $6`, uid, hasCursor, t, id, n, offset)
	return scanItems(rows, err, "pull")
}

// V2 · fan-out on write (slide 06): a timeline já está pronta no Feed Store.
func (a *API) timelinePage(ctx context.Context, uid int64, t time.Time, id int64, hasCursor bool, n int) ([]feedItem, error) {
	rows, err := a.db.Query(ctx, `
		SELECT p.id, p.author_id, p.caption, fi.created_at
		FROM feed_items fi JOIN posts p ON p.id = fi.post_id
		WHERE fi.user_id = $1
		  AND ($2::boolean = false OR (fi.created_at, fi.post_id) < ($3, $4))
		ORDER BY fi.created_at DESC, fi.post_id DESC
		LIMIT $5`, uid, hasCursor, t, id, n)
	return scanItems(rows, err, "timeline")
}

// Ramo pull do V3: posts recentes só dos perfis gigantes que o usuário segue.
func (a *API) celebPage(ctx context.Context, uid int64, t time.Time, id int64, hasCursor bool, n int) ([]feedItem, error) {
	if rate := envFloat("POST_STORE_FAIL_RATE", 0); rate > 0 && rand.Float64() < rate {
		time.Sleep(time.Duration(envInt("POST_STORE_TIMEOUT_MS", 300)) * time.Millisecond)
		return nil, errors.New("Post Store não respondeu a tempo (perfis gigantes)")
	}
	rows, err := a.db.Query(ctx, `
		SELECT p.id, p.author_id, p.caption, p.created_at
		FROM follows f
		JOIN users u ON u.id = f.followee_id AND u.followers_count >= $6
		JOIN posts p ON p.author_id = f.followee_id
		WHERE f.follower_id = $1
		  AND ($2::boolean = false OR (p.created_at, p.id) < ($3, $4))
		ORDER BY p.created_at DESC, p.id DESC
		LIMIT $5`, uid, hasCursor, t, id, n, a.threshold)
	return scanItems(rows, err, "celeb")
}

type partialErr struct{ msg string }

func (e partialErr) Error() string { return e.msg }

// V3 · leitura híbrida (slide 09): merge das duas fontes pela mesma ordem,
// dedup por post_id e um cursor que nasce do que foi entregue.
func (a *API) hybridPage(ctx context.Context, uid int64, t time.Time, id int64, hasCursor bool, n int, resp map[string]any) ([]feedItem, error) {
	type res struct {
		items []feedItem
		err   error
	}
	tc, cc := make(chan res, 1), make(chan res, 1)
	go func() { it, err := a.timelinePage(ctx, uid, t, id, hasCursor, n); tc <- res{it, err} }()
	go func() { it, err := a.celebPage(ctx, uid, t, id, hasCursor, n); cc <- res{it, err} }()
	tl, ce := <-tc, <-cc
	if tl.err != nil {
		return nil, tl.err
	}
	sources := map[string]any{"timeline": len(tl.items), "celeb": len(ce.items)}
	resp["sources"] = sources
	if ce.err != nil {
		policy := env("PARTIAL_POLICY", "retry")
		feedSourceErr.WithLabelValues(policy).Inc()
		sources["celeb_error"] = ce.err.Error()
		if policy == "retry" {
			return nil, partialErr{"uma fonte falhou (" + ce.err.Error() + "): tente de novo com o mesmo cursor"}
		}
		// policy=advance: devolve só a timeline e deixa o cursor andar. É o bug do slide 09.
		resp["partial"] = true
	}
	seen := map[int64]int{}
	var out []feedItem
	for _, src := range [][]feedItem{tl.items, ce.items} {
		for _, it := range src {
			if i, ok := seen[it.ID]; ok {
				out[i].Source = "ambas"
				feedDeduped.Inc()
				continue
			}
			seen[it.ID] = len(out)
			out = append(out, it)
		}
	}
	sort.Slice(out, func(i, j int) bool {
		if !out[i].CreatedAt.Equal(out[j].CreatedAt) {
			return out[i].CreatedAt.After(out[j].CreatedAt)
		}
		return out[i].ID > out[j].ID
	})
	if len(out) > n {
		out = out[:n]
	}
	return out, nil
}

func scanItems(rows pgx.Rows, err error, source string) ([]feedItem, error) {
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []feedItem
	for rows.Next() {
		var it feedItem
		if err := rows.Scan(&it.ID, &it.authorID, &it.Caption, &it.CreatedAt); err != nil {
			return nil, err
		}
		it.Source = source
		out = append(out, it)
	}
	return out, rows.Err()
}

// ---------- acompanhar o fan-out ----------

func (a *API) fanoutList(w http.ResponseWriter, r *http.Request) {
	rows, err := a.db.Query(r.Context(), `
		SELECT fp.post_id, u.username, left(p.caption, 40), fp.mode, fp.total, fp.done, fp.attempts,
		       extract(epoch FROM COALESCE(fp.finished_at, clock_timestamp()) - p.created_at),
		       fp.finished_at IS NOT NULL
		FROM fanout_progress fp JOIN posts p ON p.id = fp.post_id JOIN users u ON u.id = fp.author_id
		ORDER BY fp.post_id DESC LIMIT 8`)
	if err != nil {
		fail(w, 500, "%v", err)
		return
	}
	defer rows.Close()
	type row struct {
		PostID   int64   `json:"post_id"`
		Author   string  `json:"author"`
		Caption  string  `json:"caption"`
		Mode     string  `json:"mode"`
		Total    int     `json:"total"`
		Done     int     `json:"done"`
		Attempts int     `json:"attempts"`
		Elapsed  float64 `json:"elapsed_s"`
		Finished bool    `json:"finished"`
	}
	out := []row{}
	for rows.Next() {
		var x row
		rows.Scan(&x.PostID, &x.Author, &x.Caption, &x.Mode, &x.Total, &x.Done, &x.Attempts, &x.Elapsed, &x.Finished)
		out = append(out, x)
	}
	writeJSON(w, 200, out)
}
