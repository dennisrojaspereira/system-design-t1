package main

import (
	"context"
	"errors"
	"fmt"
	"log"
	"math/rand/v2"
	"strconv"
	"sync"
	"time"

	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"github.com/redis/go-redis/v9"
)

// Worker de push (slide 18): fila → regras → provedor.
//
// Fica fora da rota de envio do chat. Se o provedor cair, o chat continua
// aceitando mensagens; a fila cresce e drena quando ele volta. Push avisa;
// quem entrega o conteúdo é o histórico.
var (
	pushResult = promauto.NewCounterVec(prometheus.CounterOpts{Name: "push_total", Help: "Resultado de cada aviso: sent, deduped, retry, dead."}, []string{"result"})
	pushDelay  = promauto.NewHistogram(prometheus.HistogramOpts{Name: "push_delay_seconds", Help: "Da mensagem gravada até o provedor aceitar o aviso.", Buckets: []float64{.05, .1, .25, .5, 1, 2, 5, 10, 30, 60, 120}})
)

type pushWorker struct {
	db  *pgxpool.Pool
	rdb *redis.Client
}

func runPush(ctx context.Context) {
	p := &pushWorker{db: mustDB(ctx), rdb: mustRedis(ctx)}
	ensureGroup(ctx, p.rdb, streamPush, groupPush)
	metricsOnly(ctx, ":8080")
	conc := envInt("PUSH_CONCURRENCY", 8)
	p.rdb.Del(ctx, "push:provider") // cada subida começa pelo que está no .env
	log.Printf("push: provedor=%s latência=%dms falhas=%.0f%% duplicação=%.0f%%", env("PUSH_PROVIDER", "up"),
		envInt("PUSH_LATENCY_MS", 80), 100*envFloat("PUSH_FAIL_RATE", 0), 100*envFloat("PUSH_DUP_RATE", 0))
	sem := make(chan struct{}, conc)
	name := hostname()
	var mu sync.Mutex
	inFlight := map[string]bool{} // em retry aqui: não reivindicar de mim mesmo
	for ctx.Err() == nil {
		// Avisos de um worker que morreu no meio do retry voltam para a fila.
		msgs, _, err := p.rdb.XAutoClaim(ctx, &redis.XAutoClaimArgs{Stream: streamPush, Group: groupPush, Consumer: name, MinIdle: 20 * time.Second, Start: "0", Count: 10}).Result()
		mu.Lock()
		claimed := msgs[:0]
		for _, m := range msgs {
			if !inFlight[m.ID] {
				claimed = append(claimed, m)
			}
		}
		mu.Unlock()
		msgs = claimed
		if err != nil || len(msgs) == 0 {
			res, err := p.rdb.XReadGroup(ctx, &redis.XReadGroupArgs{Group: groupPush, Consumer: name, Streams: []string{streamPush, ">"}, Count: int64(conc), Block: 2 * time.Second}).Result()
			if err != nil {
				if !errors.Is(err, redis.Nil) && ctx.Err() == nil {
					time.Sleep(time.Second)
				}
				continue
			}
			msgs = res[0].Messages
		}
		for _, m := range msgs {
			sem <- struct{}{}
			mu.Lock()
			inFlight[m.ID] = true
			mu.Unlock()
			go func(m redis.XMessage) {
				defer func() { <-sem }()
				p.handle(ctx, m)
				p.rdb.XAck(ctx, streamPush, groupPush, m.ID)
				mu.Lock()
				delete(inFlight, m.ID)
				mu.Unlock()
			}(m)
		}
	}
}

func (p *pushWorker) handle(ctx context.Context, m redis.XMessage) {
	key := str(m.Values["dedup_key"])
	// Dedup por usuário + notificação: o mesmo evento pode chegar duas vezes.
	if p.rdb.Exists(ctx, "push:sent:"+key).Val() == 1 {
		pushResult.WithLabelValues("deduped").Inc()
		return
	}
	maxAttempts := envInt("PUSH_MAX_ATTEMPTS", 14)
	for attempt := 1; attempt <= maxAttempts; attempt++ {
		if err := p.provider(ctx, m); err == nil {
			p.rdb.Set(ctx, "push:sent:"+key, 1, 24*time.Hour)
			pushResult.WithLabelValues("sent").Inc()
			if ms, err := strconv.ParseInt(str(m.Values["enqueued_ms"]), 10, 64); err == nil {
				pushDelay.Observe(float64(time.Now().UnixMilli()-ms) / 1000)
			}
			return
		}
		pushResult.WithLabelValues("retry").Inc()
		// backoff exponencial com teto: não inunda o provedor quando ele volta
		wait := min(time.Duration(250<<attempt)*time.Millisecond, 15*time.Second)
		select {
		case <-ctx.Done():
			return
		case <-time.After(wait + time.Duration(rand.IntN(250))*time.Millisecond):
		}
		// renova a posse do aviso enquanto tenta (XCLAIM no próprio consumidor zera o idle)
		p.rdb.XClaimJustID(ctx, &redis.XClaimArgs{Stream: streamPush, Group: groupPush, Consumer: hostname(), MinIdle: 0, Messages: []string{m.ID}})
	}
	pushResult.WithLabelValues("dead").Inc()
	log.Printf("push %s descartado após %d tentativas (a mensagem continua no histórico)", key, maxAttempts)
}

// providerState: `make push-down` / `make push-up` trocam o estado sem reiniciar o
// worker (chave push:provider no Redis); sem a chave, vale PUSH_PROVIDER.
func providerState(ctx context.Context, rdb *redis.Client) string {
	if v, err := rdb.Get(ctx, "push:provider").Result(); err == nil {
		return v
	}
	return env("PUSH_PROVIDER", "up")
}

// provider simula APNs/FCM. "Aceite ≠ entrega": com PUSH_DUP_RATE o celular
// recebe o mesmo aviso duas vezes, e a conversa precisa continuar com uma mensagem.
func (p *pushWorker) provider(ctx context.Context, m redis.XMessage) error {
	time.Sleep(time.Duration(envInt("PUSH_LATENCY_MS", 80)) * time.Millisecond)
	switch providerState(ctx, p.rdb) {
	case "down":
		return fmt.Errorf("provedor indisponível")
	}
	if rand.Float64() < envFloat("PUSH_FAIL_RATE", 0) {
		return fmt.Errorf("falha temporária do provedor")
	}
	uid, _ := strconv.ParseInt(str(m.Values["user_id"]), 10, 64)
	conv, _ := strconv.ParseInt(str(m.Values["conversation_id"]), 10, 64)
	copies := 1
	if rand.Float64() < envFloat("PUSH_DUP_RATE", 0) {
		copies = 2
	}
	for i := 0; i < copies; i++ {
		if _, err := p.db.Exec(ctx, `INSERT INTO notifications (user_id, dedup_key, title, body, conversation_id) VALUES ($1, $2, $3, $4, $5)`,
			uid, str(m.Values["dedup_key"]), str(m.Values["title"]), str(m.Values["body"]), conv); err != nil {
			return err
		}
	}
	return nil
}
