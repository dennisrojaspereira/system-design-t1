package main

import (
	"context"
	"errors"
	"log"
	"os"
	"strconv"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"github.com/redis/go-redis/v9"
)

// Worker de fan-out (slides 06 a 08).
//
// Lê PostPublished do stream, busca os seguidores do autor pelo índice
// inverso em lotes e grava uma referência por seguidor no Feed Store.
// Confirma o evento (XACK) só depois do último lote. Se cair no meio, outro
// worker reivindica o evento e repete o lote: UNIQUE(user_id, post_id) segura.
var (
	fanoutWrites    = promauto.NewCounter(prometheus.CounterOpts{Name: "fanout_writes_total", Help: "Referências gravadas no Feed Store."})
	fanoutConflicts = promauto.NewCounter(prometheus.CounterOpts{Name: "fanout_conflicts_total", Help: "Referências que já existiam (lote repetido após falha)."})
	fanoutPosts     = promauto.NewCounterVec(prometheus.CounterOpts{Name: "fanout_posts_total", Help: "Posts processados pelo fan-out."}, []string{"mode"})
	fanoutThrottle  = promauto.NewCounter(prometheus.CounterOpts{Name: "fanout_throttled_seconds_total", Help: "Tempo esperando capacidade do Feed Store."})
	fanoutReclaimed = promauto.NewCounter(prometheus.CounterOpts{Name: "fanout_reclaimed_total", Help: "Eventos reivindicados de um worker que parou sem ACK."})
	postVisible     = promauto.NewHistogramVec(prometheus.HistogramOpts{
		Name:    "post_visible_seconds",
		Help:    "Do commit do post até a última referência gravada (inclui o tempo na fila).",
		Buckets: []float64{.1, .25, .5, 1, 2, 5, 10, 15, 20, 30, 60, 120},
	}, []string{"author_kind"})
)

type fanoutWorker struct {
	db        *pgxpool.Pool
	rdb       *redis.Client
	name      string
	mode      string
	threshold int
	batch     int
	wps       int // capacidade de escrita do Feed Store, compartilhada por todos os workers
}

func runFanout(ctx context.Context) {
	f := &fanoutWorker{
		db: mustDB(ctx), rdb: mustRedis(ctx), name: hostname(),
		mode:      env("FEED_MODE", "pull"),
		threshold: envInt("CELEB_THRESHOLD", 10000),
		batch:     envInt("FANOUT_BATCH", 1000),
		wps:       envInt("FEED_STORE_WPS", 0),
	}
	ensureGroup(ctx, f.rdb, streamPosts, groupFanout)
	metricsOnly(ctx, ":8080")
	log.Printf("fanout %s: FEED_MODE=%s lote=%d capacidade=%d escritas/s", f.name, f.mode, f.batch, f.wps)

	reclaimAfter := time.Duration(envInt("RECLAIM_S", 10)) * time.Second
	for ctx.Err() == nil {
		// 1. eventos que ficaram com um worker que morreu sem ACK
		msgs, _, err := f.rdb.XAutoClaim(ctx, &redis.XAutoClaimArgs{
			Stream: streamPosts, Group: groupFanout, Consumer: f.name, MinIdle: reclaimAfter, Start: "0", Count: 1,
		}).Result()
		if err == nil && len(msgs) > 0 {
			fanoutReclaimed.Add(float64(len(msgs)))
			log.Printf("reivindiquei %d evento(s) parado(s) sem ACK", len(msgs))
		} else {
			// 2. eventos novos
			res, err := f.rdb.XReadGroup(ctx, &redis.XReadGroupArgs{
				Group: groupFanout, Consumer: f.name, Streams: []string{streamPosts, ">"}, Count: 1, Block: 2 * time.Second,
			}).Result()
			if err != nil {
				if !errors.Is(err, redis.Nil) && ctx.Err() == nil {
					log.Printf("xreadgroup: %v", err)
					time.Sleep(time.Second)
				}
				continue
			}
			msgs = res[0].Messages
		}
		for _, m := range msgs {
			if err := f.process(ctx, m); err != nil {
				log.Printf("post %v: %v (o evento fica pendente e volta)", m.Values["post_id"], err)
				continue
			}
			f.rdb.XAck(ctx, streamPosts, groupFanout, m.ID)
		}
	}
}

func (f *fanoutWorker) process(ctx context.Context, m redis.XMessage) error {
	postID, _ := strconv.ParseInt(str(m.Values["post_id"]), 10, 64)
	authorID, _ := strconv.ParseInt(str(m.Values["author_id"]), 10, 64)
	var created time.Time
	var followers int
	err := f.db.QueryRow(ctx, `SELECT p.created_at, u.followers_count FROM posts p JOIN users u ON u.id = p.author_id WHERE p.id = $1`,
		postID).Scan(&created, &followers)
	if errors.Is(err, pgx.ErrNoRows) {
		return nil // post apagado: nada a distribuir
	} else if err != nil {
		return err
	}
	kind := "comum"
	if followers >= f.threshold {
		kind = "gigante"
	}

	// V3: autor gigante não é materializado; entra no feed na leitura (slide 08).
	mode := "push"
	if f.mode == "hybrid" && followers >= f.threshold {
		mode = "skip"
	}
	var last int64
	var done int
	err = f.db.QueryRow(ctx, `
		INSERT INTO fanout_progress (post_id, author_id, mode, total) VALUES ($1, $2, $3, $4)
		ON CONFLICT (post_id) DO UPDATE SET attempts = fanout_progress.attempts + 1
		RETURNING last_follower, done`, postID, authorID, mode, followers).Scan(&last, &done)
	if err != nil {
		return err
	}
	if mode == "skip" {
		f.db.Exec(ctx, `UPDATE fanout_progress SET finished_at = clock_timestamp() WHERE post_id = $1`, postID)
		fanoutPosts.WithLabelValues("skip").Inc()
		return nil
	}

	crashOnce := os.Getenv("FAULT") == "crash_after_write"
	for {
		f.throttle(ctx, f.batch)
		// Feed Store: grava o lote. Seguidores lidos pelo índice inverso (followee_id, follower_id).
		var picked, inserted int
		var maxFollower int64
		err := f.db.QueryRow(ctx, `
			WITH batch AS (
				SELECT follower_id FROM follows
				WHERE followee_id = $1 AND follower_id > $2
				ORDER BY follower_id LIMIT $3
			), ins AS (
				INSERT INTO feed_items (user_id, post_id, created_at)
				SELECT follower_id, $4, $5 FROM batch
				ON CONFLICT (user_id, post_id) DO NOTHING
				RETURNING 1
			)
			SELECT (SELECT count(*) FROM batch), (SELECT count(*) FROM ins), COALESCE((SELECT max(follower_id) FROM batch), 0)`,
			authorID, last, f.batch, postID, created).Scan(&picked, &inserted, &maxFollower)
		if err != nil {
			return err
		}
		fanoutWrites.Add(float64(inserted))
		fanoutConflicts.Add(float64(picked - inserted))
		if picked == 0 {
			break
		}

		// Falha simulada: o lote foi gravado, mas o worker cai antes de registrar
		// o progresso e de dar ACK. Acontece uma vez por post.
		if crashOnce && f.rdb.SetNX(ctx, "fault:crashed:"+strconv.FormatInt(postID, 10), f.name, time.Hour).Val() {
			log.Printf("FAULT=crash_after_write: gravei %d referências do post %d e vou cair antes do ACK", inserted, postID)
			os.Exit(1)
		}

		last = maxFollower
		done += picked
		f.db.Exec(ctx, `UPDATE fanout_progress SET last_follower = $2, done = $3 WHERE post_id = $1`, postID, last, done)
		if picked < f.batch {
			break
		}
	}
	var visible float64
	f.db.QueryRow(ctx, `UPDATE fanout_progress SET finished_at = clock_timestamp() WHERE post_id = $1
		RETURNING extract(epoch FROM finished_at - $2::timestamptz)`, postID, created).Scan(&visible)
	postVisible.WithLabelValues(kind).Observe(visible)
	fanoutPosts.WithLabelValues("push").Inc()
	log.Printf("post %d de %d: %d referências em %.1fs desde o commit", postID, authorID, done, visible)
	return nil
}

// throttle espera capacidade no Feed Store. O balde é um só, no Redis, para
// todos os workers: adicionar workers não aumenta a vazão do storage (slide 07).
var takeScript = redis.NewScript(`
local rate, n, now = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3])
local t = tonumber(redis.call('GET', KEYS[1]) or now)
if t < now then t = now end
redis.call('SET', KEYS[1], t + n * 1000 / rate, 'PX', 600000)
return math.floor(t - now)`)

func (f *fanoutWorker) throttle(ctx context.Context, n int) {
	if f.wps <= 0 {
		return
	}
	wait, err := takeScript.Run(ctx, f.rdb, []string{feedBucket}, f.wps, n, time.Now().UnixMilli()).Int64()
	if err != nil || wait <= 0 {
		return
	}
	fanoutThrottle.Add(float64(wait) / 1000)
	select {
	case <-ctx.Done():
	case <-time.After(time.Duration(wait) * time.Millisecond):
	}
}

func str(v any) string {
	s, _ := v.(string)
	return s
}
