// Rede social com feed, chat e notificações — System Design na Prática, Aula 03.
//
// Um único binário, cinco papéis. O primeiro argumento escolhe qual:
//
//	social api       posts, follows, feed (V1, V2, V3), chat por HTTP, mídia e o publicador da outbox
//	social fanout    worker do fan-out: lê PostPublished e grava referências no Feed Store (V2/V3)
//	social gateway   WebSocket: sessões, presença com TTL e entrega ao vivo (relay)
//	social push      worker de push: fila → regras → provedor simulado (APNs/FCM)
//	social demo      tráfego simulado para o Grafana ter dados durante a aula
//
// O slide fala em Kafka; no laboratório o papel é do Redis Streams (grupo de
// consumidores, ACK, mensagens pendentes e reentrega). O Redis também guarda o
// diretório de sessões e faz o relay entre gateways (pub/sub).
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"github.com/prometheus/client_golang/prometheus/promhttp"
	"github.com/redis/go-redis/v9"
)

// ---------- configuração ----------

func env(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}

func envInt(key string, def int) int {
	if n, err := strconv.Atoi(strings.TrimSpace(os.Getenv(key))); err == nil {
		return n
	}
	return def
}

func envFloat(key string, def float64) float64 {
	if f, err := strconv.ParseFloat(strings.TrimSpace(os.Getenv(key)), 64); err == nil {
		return f
	}
	return def
}

// Nomes no Redis.
const (
	streamPosts = "posts"   // PostPublished (o "Kafka" do feed)
	streamPush  = "push"    // eventos para notificar
	groupFanout = "fanout"  // grupo de consumidores dos workers de fan-out
	groupPush   = "push"    // grupo de consumidores dos workers de push
	feedBucket  = "feedstore:bucket"
)

func main() {
	role := "api"
	if len(os.Args) > 1 {
		role = os.Args[1]
	}
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer stop()

	switch role {
	case "api":
		runAPI(ctx)
	case "fanout":
		runFanout(ctx)
	case "gateway":
		runGateway(ctx)
	case "push":
		runPush(ctx)
	case "demo":
		runDemo(ctx)
	case "health": // healthcheck do Compose: social health <porta>
		res, err := http.Get("http://127.0.0.1:" + os.Args[2] + "/healthz")
		if err != nil || res.StatusCode != 200 {
			os.Exit(1)
		}
	case "viral": // make viral: o perfil gigante publica
		post("http://127.0.0.1:8080/api/admin/viral")
	case "call": // make call PATH=/api/admin/...: atalho genérico
		post("http://127.0.0.1:8080" + os.Args[2])
	default:
		log.Fatalf("papel desconhecido %q (use api, fanout, gateway, push ou demo)", role)
	}
}

func post(url string) {
	res, err := http.Post(url, "application/json", nil)
	if err != nil {
		log.Fatal(err)
	}
	io.Copy(os.Stdout, res.Body)
	fmt.Println()
}

// ---------- dependências ----------

func mustDB(ctx context.Context) *pgxpool.Pool {
	cfg, err := pgxpool.ParseConfig(env("DATABASE_URL", "postgres://social:social@pg:5432/social"))
	if err != nil {
		log.Fatalf("DATABASE_URL: %v", err)
	}
	cfg.MaxConns = int32(envInt("DB_POOL_MAX", 10))
	db, err := pgxpool.NewWithConfig(ctx, cfg)
	if err != nil {
		log.Fatalf("postgres: %v", err)
	}
	for i := 0; ; i++ {
		if err = db.Ping(ctx); err == nil {
			return db
		}
		if i == 60 || ctx.Err() != nil {
			log.Fatalf("postgres não respondeu: %v", err)
		}
		time.Sleep(time.Second)
	}
}

func mustRedis(ctx context.Context) *redis.Client {
	rdb := redis.NewClient(&redis.Options{Addr: env("REDIS_ADDR", "redis:6379")})
	for i := 0; ; i++ {
		if err := rdb.Ping(ctx).Err(); err == nil {
			return rdb
		} else if i == 60 || ctx.Err() != nil {
			log.Fatalf("redis não respondeu: %v", err)
		}
		time.Sleep(time.Second)
	}
}

// ensureGroup cria o grupo de consumidores (e o stream) se ainda não existirem.
func ensureGroup(ctx context.Context, rdb *redis.Client, stream, group string) {
	err := rdb.XGroupCreateMkStream(ctx, stream, group, "0").Err()
	if err != nil && !strings.Contains(err.Error(), "BUSYGROUP") {
		log.Fatalf("grupo %s/%s: %v", stream, group, err)
	}
}

// ---------- usuários ----------

type userCache struct {
	mu   sync.RWMutex
	ids  map[string]int64
	name map[int64]string
}

var users = &userCache{ids: map[string]int64{}, name: map[int64]string{}}

func (u *userCache) id(ctx context.Context, db *pgxpool.Pool, username string) (int64, error) {
	username = strings.ToLower(strings.TrimSpace(username))
	if username == "" {
		return 0, errors.New("sem usuário: envie o cabeçalho X-User")
	}
	u.mu.RLock()
	id, ok := u.ids[username]
	u.mu.RUnlock()
	if ok {
		return id, nil
	}
	err := db.QueryRow(ctx, `SELECT id FROM users WHERE username = $1`, username).Scan(&id)
	if errors.Is(err, pgx.ErrNoRows) {
		return 0, fmt.Errorf("usuário %q não existe", username)
	} else if err != nil {
		return 0, err
	}
	u.mu.Lock()
	u.ids[username], u.name[id] = id, username
	u.mu.Unlock()
	return id, nil
}

func (u *userCache) username(ctx context.Context, db *pgxpool.Pool, id int64) string {
	u.mu.RLock()
	n, ok := u.name[id]
	u.mu.RUnlock()
	if ok {
		return n
	}
	if db.QueryRow(ctx, `SELECT username FROM users WHERE id = $1`, id).Scan(&n) != nil {
		return fmt.Sprintf("user%d", id)
	}
	u.mu.Lock()
	u.ids[n], u.name[id] = id, n
	u.mu.Unlock()
	return n
}

// ---------- HTTP ----------

var httpDur = promauto.NewHistogramVec(prometheus.HistogramOpts{
	Name:    "http_request_duration_seconds",
	Help:    "Duração das requisições HTTP por rota.",
	Buckets: []float64{.002, .005, .01, .025, .05, .1, .2, .3, .5, 1, 2, 5},
}, []string{"route", "code"})

type statusWriter struct {
	http.ResponseWriter
	code int
}

func (w *statusWriter) WriteHeader(c int) { w.code = c; w.ResponseWriter.WriteHeader(c) }

// Hijack/Flush deixam o WebSocket funcionar através do middleware.
func (w *statusWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

// route registra um handler medido com o nome da rota no histograma.
func route(mux *http.ServeMux, pattern string, h http.HandlerFunc) {
	name := pattern
	if i := strings.Index(pattern, " "); i >= 0 {
		name = pattern[i+1:]
	}
	mux.HandleFunc(pattern, func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		sw := &statusWriter{ResponseWriter: w, code: 200}
		h(sw, r)
		httpDur.WithLabelValues(name, strconv.Itoa(sw.code)).Observe(time.Since(start).Seconds())
	})
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	json.NewEncoder(w).Encode(v)
}

func fail(w http.ResponseWriter, code int, msg string, args ...any) {
	writeJSON(w, code, map[string]string{"error": fmt.Sprintf(msg, args...)})
}

func serve(ctx context.Context, addr string, h http.Handler) {
	srv := &http.Server{Addr: addr, Handler: h}
	go func() {
		<-ctx.Done()
		sctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		srv.Shutdown(sctx)
	}()
	log.Printf("ouvindo em %s", addr)
	if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
}

// metricsOnly sobe /metrics e /healthz para os papéis sem API (workers).
func metricsOnly(ctx context.Context, addr string) {
	mux := http.NewServeMux()
	mux.Handle("GET /metrics", promhttp.Handler())
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) { w.Write([]byte("ok")) })
	go serve(ctx, addr, mux)
}

func hostname() string {
	h, _ := os.Hostname()
	return h
}
