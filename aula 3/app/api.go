package main

import (
	"context"
	"encoding/json"
	"log"
	"net/http"
	"strconv"
	"sync/atomic"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"github.com/prometheus/client_golang/prometheus/promhttp"
	"github.com/redis/go-redis/v9"
)

// API: o "backend modular" do slide 01. Post, Follow, Feed, Messaging e Asset
// são módulos do mesmo processo, sobre o mesmo PostgreSQL. O publicador da
// outbox também roda aqui, numa goroutine.
type API struct {
	db  *pgxpool.Pool
	rdb *redis.Client

	mode      string // pull | push | hybrid
	threshold int    // seguidores para virar "perfil gigante" no V3

	publisherPaused atomic.Bool
	wake            chan struct{} // acorda o publicador logo após um commit
}

var (
	outboxPending = promauto.NewGauge(prometheus.GaugeOpts{Name: "outbox_pending", Help: "Eventos gravados e ainda não publicados."})
	outboxAge     = promauto.NewGauge(prometheus.GaugeOpts{Name: "outbox_oldest_age_seconds", Help: "Idade do evento mais antigo não publicado."})
	outboxSent    = promauto.NewCounterVec(prometheus.CounterOpts{Name: "outbox_published_total", Help: "Eventos levados da outbox ao broker."}, []string{"topic"})
	streamLag     = promauto.NewGaugeVec(prometheus.GaugeOpts{Name: "stream_lag", Help: "Eventos no stream ainda não entregues ao grupo."}, []string{"stream"})
	streamPend    = promauto.NewGaugeVec(prometheus.GaugeOpts{Name: "stream_pending", Help: "Eventos entregues a um worker e ainda sem ACK."}, []string{"stream"})
	feedStoreRows = promauto.NewGauge(prometheus.GaugeOpts{Name: "feed_store_rows", Help: "Referências no Feed Store (estimativa)."})
)

func runAPI(ctx context.Context) {
	a := &API{
		db:        mustDB(ctx),
		rdb:       mustRedis(ctx),
		mode:      env("FEED_MODE", "pull"),
		threshold: envInt("CELEB_THRESHOLD", 10000),
		wake:      make(chan struct{}, 1),
	}
	ensureGroup(ctx, a.rdb, streamPosts, groupFanout)
	ensureGroup(ctx, a.rdb, streamPush, groupPush)
	a.seed(ctx)
	go a.publisher(ctx)
	go a.gauges(ctx)
	go a.assetJanitor(ctx)

	mux := http.NewServeMux()
	mux.Handle("GET /metrics", promhttp.Handler())
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) { w.Write([]byte("ok")) })
	route(mux, "GET /api/config", a.config)
	route(mux, "GET /api/stats", a.stats)
	route(mux, "GET /api/me", a.me)

	// feed (slides 03 a 10)
	route(mux, "POST /api/posts", a.createPost)
	route(mux, "POST /api/follows/{username}", a.follow)
	route(mux, "DELETE /api/follows/{username}", a.unfollow)
	route(mux, "GET /api/feed", a.feed)
	route(mux, "GET /api/fanout", a.fanoutList)
	route(mux, "POST /api/admin/viral", a.viral)
	route(mux, "POST /api/admin/publisher", a.publisherToggle)

	// chat (slides 11 a 16)
	route(mux, "GET /api/conversations", a.conversations)
	route(mux, "GET /api/conversations/{id}/messages", a.history)
	route(mux, "POST /api/conversations/{id}/messages", a.sendMessage)
	route(mux, "POST /api/conversations/{id}/receipts", a.receipt)
	route(mux, "GET /api/presence", a.presence)

	// mídia (slide 17) e push (slide 18)
	route(mux, "POST /api/assets", a.createAsset)
	route(mux, "GET /api/assets/{id}", a.getAsset)
	route(mux, "GET /api/assets/{id}/access", a.assetAccess)
	route(mux, "PUT /media/put/{id}", a.uploadAsset)
	route(mux, "GET /media/get/{id}", a.downloadAsset)
	route(mux, "GET /api/notifications", a.notifications)
	route(mux, "DELETE /api/notifications", a.clearNotifications)

	log.Printf("api: FEED_MODE=%s CELEB_THRESHOLD=%d", a.mode, a.threshold)
	serve(ctx, ":8080", mux)
}

func (a *API) config(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, 200, map[string]any{
		"feed_mode":        a.mode,
		"celeb_threshold":  a.threshold,
		"feed_store_wps":   envInt("FEED_STORE_WPS", 0),
		"post_store_fail":  envFloat("POST_STORE_FAIL_RATE", 0),
		"partial_policy":   env("PARTIAL_POLICY", "retry"),
		"replay_delay_ms":  envInt("REPLAY_DELAY_MS", 0),
		"session_ttl_s":    envInt("SESSION_TTL_S", 30),
		"publisher_paused": a.publisherPaused.Load(),
	})
}

func (a *API) me(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	uid, err := users.id(ctx, a.db, r.Header.Get("X-User"))
	if err != nil {
		fail(w, 401, "%v", err)
		return
	}
	var name string
	var followers, following int
	a.db.QueryRow(ctx, `SELECT name, followers_count, (SELECT count(*) FROM follows WHERE follower_id = $1) FROM users WHERE id = $1`, uid).
		Scan(&name, &followers, &following)
	writeJSON(w, 200, map[string]any{"id": uid, "username": r.Header.Get("X-User"), "name": name,
		"followers": followers, "following": following, "celeb": followers >= a.threshold})
}

// ---------- publicador da outbox (slide 06A) ----------

// publisher leva os eventos da outbox ao broker. Se cair depois de enviar e
// antes de marcar sent_at, o evento sai de novo: quem consome precisa ser idempotente.
func (a *API) publisher(ctx context.Context) {
	tick := time.NewTicker(250 * time.Millisecond)
	defer tick.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-tick.C:
		case <-a.wake:
		}
		if a.publisherPaused.Load() {
			continue
		}
		for a.publishBatch(ctx) == 200 {
		}
	}
}

func (a *API) kick() {
	select {
	case a.wake <- struct{}{}:
	default:
	}
}

func (a *API) publishBatch(ctx context.Context) int {
	tx, err := a.db.Begin(ctx)
	if err != nil {
		return 0
	}
	defer tx.Rollback(ctx)
	rows, err := tx.Query(ctx, `SELECT id, topic, payload FROM outbox WHERE sent_at IS NULL
		ORDER BY id LIMIT 200 FOR UPDATE SKIP LOCKED`)
	if err != nil {
		return 0
	}
	type ev struct {
		id      int64
		topic   string
		payload []byte
	}
	var evs []ev
	for rows.Next() {
		var e ev
		rows.Scan(&e.id, &e.topic, &e.payload)
		evs = append(evs, e)
	}
	rows.Close()
	var sent []int64
	for _, e := range evs {
		var err error
		switch e.topic {
		case "posts":
			var p struct {
				PostID   int64 `json:"post_id"`
				AuthorID int64 `json:"author_id"`
			}
			json.Unmarshal(e.payload, &p)
			err = a.rdb.XAdd(ctx, &redis.XAddArgs{Stream: streamPosts, Values: map[string]any{
				"event": "PostPublished", "post_id": p.PostID, "author_id": p.AuthorID,
				"outbox_id": e.id,
			}}).Err()
		case "messages":
			err = a.relayMessage(ctx, e.payload)
		}
		if err != nil {
			log.Printf("publicador: evento %d: %v (fica para a próxima)", e.id, err)
			break
		}
		outboxSent.WithLabelValues(e.topic).Inc()
		sent = append(sent, e.id)
	}
	if len(sent) > 0 {
		tx.Exec(ctx, `UPDATE outbox SET sent_at = clock_timestamp() WHERE id = ANY($1)`, sent)
	}
	tx.Commit(ctx)
	return len(evs)
}

func (a *API) publisherToggle(w http.ResponseWriter, r *http.Request) {
	paused, _ := strconv.ParseBool(r.URL.Query().Get("paused"))
	a.publisherPaused.Store(paused)
	if !paused {
		a.kick()
	}
	writeJSON(w, 200, map[string]any{"publisher_paused": paused})
}

// ---------- números para o Grafana e para a interface ----------

type statsView struct {
	FeedMode       string  `json:"feed_mode"`
	OutboxPending  int64   `json:"outbox_pending"`
	OutboxOldestS  float64 `json:"outbox_oldest_s"`
	PostsLag       int64   `json:"posts_lag"`
	PostsPending   int64   `json:"posts_pending"`
	PushLag        int64   `json:"push_lag"`
	PushPending    int64   `json:"push_pending"`
	FeedStoreRows  int64   `json:"feed_store_rows"`
	PublisherPause bool    `json:"publisher_paused"`
}

func (a *API) readStats(ctx context.Context) statsView {
	s := statsView{FeedMode: a.mode, PublisherPause: a.publisherPaused.Load()}
	a.db.QueryRow(ctx, `SELECT count(*), COALESCE(extract(epoch FROM clock_timestamp() - min(created_at)), 0)
		FROM outbox WHERE sent_at IS NULL`).Scan(&s.OutboxPending, &s.OutboxOldestS)
	a.db.QueryRow(ctx, `SELECT COALESCE(reltuples, 0)::bigint FROM pg_class WHERE relname = 'feed_items'`).Scan(&s.FeedStoreRows)
	s.PostsLag, s.PostsPending = groupInfo(ctx, a.rdb, streamPosts, groupFanout)
	s.PushLag, s.PushPending = groupInfo(ctx, a.rdb, streamPush, groupPush)
	return s
}

func groupInfo(ctx context.Context, rdb *redis.Client, stream, group string) (lag, pending int64) {
	gs, err := rdb.XInfoGroups(ctx, stream).Result()
	if err != nil {
		return 0, 0
	}
	for _, g := range gs {
		if g.Name == group {
			return max(g.Lag, 0), g.Pending
		}
	}
	return 0, 0
}

func (a *API) stats(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, 200, a.readStats(r.Context()))
}

func (a *API) gauges(ctx context.Context) {
	for {
		s := a.readStats(ctx)
		outboxPending.Set(float64(s.OutboxPending))
		outboxAge.Set(s.OutboxOldestS)
		streamLag.WithLabelValues(streamPosts).Set(float64(s.PostsLag))
		streamPend.WithLabelValues(streamPosts).Set(float64(s.PostsPending))
		streamLag.WithLabelValues(streamPush).Set(float64(s.PushLag))
		streamPend.WithLabelValues(streamPush).Set(float64(s.PushPending))
		feedStoreRows.Set(float64(s.FeedStoreRows))
		select {
		case <-ctx.Done():
			return
		case <-time.After(time.Second):
		}
	}
}
