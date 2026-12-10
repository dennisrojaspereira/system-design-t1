package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"math/rand/v2"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/coder/websocket"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"github.com/prometheus/client_golang/prometheus/promhttp"
	"github.com/redis/go-redis/v9"
)

// Gateway WebSocket (slides 12 e 13).
//
// Segura as conexões abertas e mais nada: valida a sessão, repassa o envio
// ao Messaging (que grava antes do ACK) e entrega os eventos que o relay
// publica no canal gw:{nome}. Registra cada sessão no diretório com TTL; o
// heartbeat do app renova a expiração.
var (
	wsConns   = promauto.NewGaugeVec(prometheus.GaugeOpts{Name: "ws_connections", Help: "Conexões WebSocket abertas."}, []string{"gateway"})
	wsEvents  = promauto.NewCounterVec(prometheus.CounterOpts{Name: "ws_events_total", Help: "Eventos no gateway por tipo e direção."}, []string{"gateway", "dir", "type"})
	acksDropd = promauto.NewCounterVec(prometheus.CounterOpts{Name: "ws_acks_dropped_total", Help: "ACKs descartados de propósito (DROP_ACK_RATE)."}, []string{"gateway"})
)

type gateway struct {
	name    string
	rdb     *redis.Client
	api     string
	ttl     time.Duration
	dropAck float64

	mu    sync.Mutex
	conns map[int64]map[*wsConn]bool
}

type wsConn struct {
	c      *websocket.Conn
	user   string
	uid    int64
	device string
	out    chan []byte
}

func runGateway(ctx context.Context) {
	g := &gateway{
		name:    env("GATEWAY_NAME", hostname()),
		rdb:     mustRedis(ctx),
		api:     env("API_URL", "http://api:8080"),
		ttl:     time.Duration(envInt("SESSION_TTL_S", 30)) * time.Second,
		dropAck: envFloat("DROP_ACK_RATE", 0),
		conns:   map[int64]map[*wsConn]bool{},
	}
	go g.relay(ctx)

	mux := http.NewServeMux()
	mux.Handle("GET /metrics", promhttp.Handler())
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, r *http.Request) { w.Write([]byte("ok")) })
	mux.HandleFunc("GET /ws", g.accept)
	log.Printf("gateway %s: TTL da sessão %s, DROP_ACK_RATE=%.2f", g.name, g.ttl, g.dropAck)
	serve(ctx, ":8082", mux)
}

// relay recebe do Redis os eventos destinados a usuários conectados aqui.
func (g *gateway) relay(ctx context.Context) {
	sub := g.rdb.Subscribe(ctx, "gw:"+g.name)
	defer sub.Close()
	for msg := range sub.Channel() {
		uidStr, ev, _ := strings.Cut(msg.Payload, "\n")
		uid, _ := strconv.ParseInt(uidStr, 10, 64)
		g.mu.Lock()
		for c := range g.conns[uid] {
			select {
			case c.out <- []byte(ev):
			default: // cliente lento: descarta; o histórico cobre
			}
		}
		g.mu.Unlock()
	}
}

func (g *gateway) accept(w http.ResponseWriter, r *http.Request) {
	user := strings.ToLower(r.URL.Query().Get("user"))
	device := r.URL.Query().Get("device")
	if device == "" {
		device = "web"
	}
	// "Autenticação" do laboratório: o nome do usuário. Em produção, o token da sessão.
	uid, err := g.lookup(r.Context(), user)
	if err != nil {
		http.Error(w, err.Error(), 401)
		return
	}
	c, err := websocket.Accept(w, r, &websocket.AcceptOptions{InsecureSkipVerify: true})
	if err != nil {
		return
	}
	conn := &wsConn{c: c, user: user, uid: uid, device: device, out: make(chan []byte, 64)}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	g.mu.Lock()
	if g.conns[uid] == nil {
		g.conns[uid] = map[*wsConn]bool{}
	}
	g.conns[uid][conn] = true
	g.mu.Unlock()
	wsConns.WithLabelValues(g.name).Inc()
	g.register(ctx, conn)
	defer func() {
		g.mu.Lock()
		delete(g.conns[uid], conn)
		g.mu.Unlock()
		wsConns.WithLabelValues(g.name).Dec()
		// Fechamento limpo: tira do diretório. Se o gateway morrer, isso não roda
		// e a sessão só some quando o TTL vencer.
		g.rdb.ZRem(context.Background(), fmt.Sprintf("sessions:%d", uid), device+"|"+g.name)
		c.CloseNow()
	}()

	hello, _ := json.Marshal(map[string]any{"type": "hello", "gateway": g.name, "user": user, "device": device, "session_ttl_s": g.ttl.Seconds()})
	conn.out <- hello
	go func() {
		for {
			select {
			case <-ctx.Done():
				return
			case b := <-conn.out:
				var t struct{ Type string }
				json.Unmarshal(b, &t)
				wsEvents.WithLabelValues(g.name, "out", t.Type).Inc()
				wctx, wc := context.WithTimeout(ctx, 5*time.Second)
				err := c.Write(wctx, websocket.MessageText, b)
				wc()
				if err != nil {
					cancel()
					return
				}
			}
		}
	}()

	for {
		_, data, err := c.Read(ctx)
		if err != nil {
			return
		}
		var in struct {
			Type           string  `json:"type"`
			ConversationID int64   `json:"conversation_id"`
			ClientID       string  `json:"client_message_id"`
			Text           string  `json:"text"`
			AssetID        *string `json:"asset_id"`
			Seq            int64   `json:"seq"`
		}
		if json.Unmarshal(data, &in) != nil {
			continue
		}
		wsEvents.WithLabelValues(g.name, "in", in.Type).Inc()
		switch in.Type {
		case "ping": // heartbeat: renova a sessão no diretório
			g.register(ctx, conn)
			conn.out <- []byte(`{"type":"pong"}`)
		case "send_message":
			go g.send(ctx, conn, in.ConversationID, in.ClientID, in.Text, in.AssetID)
		case "delivered":
			go g.call(ctx, conn.user, "POST", fmt.Sprintf("/api/conversations/%d/receipts", in.ConversationID), map[string]any{"delivered_seq": in.Seq})
		case "read":
			go g.call(ctx, conn.user, "POST", fmt.Sprintf("/api/conversations/%d/receipts", in.ConversationID), map[string]any{"read_seq": in.Seq})
		}
	}
}

func (g *gateway) register(ctx context.Context, c *wsConn) {
	key := fmt.Sprintf("sessions:%d", c.uid)
	g.rdb.ZAdd(ctx, key, redis.Z{Score: float64(time.Now().Add(g.ttl).Unix()), Member: c.device + "|" + g.name})
	g.rdb.Expire(ctx, key, g.ttl*4)
}

// send repassa ao Messaging e devolve o ACK só depois da gravação.
func (g *gateway) send(ctx context.Context, c *wsConn, conv int64, clientID, text string, asset *string) {
	body := map[string]any{"client_message_id": clientID, "text": text}
	if asset != nil {
		body["asset_id"] = *asset
	}
	code, res := g.call(ctx, c.user, "POST", fmt.Sprintf("/api/conversations/%d/messages", conv), body)
	if code != 201 {
		var e struct{ Error string }
		json.Unmarshal(res, &e)
		b, _ := json.Marshal(map[string]any{"type": "error", "client_message_id": clientID, "status": code, "error": e.Error})
		c.out <- b
		return
	}
	if g.dropAck > 0 && rand.Float64() < g.dropAck {
		acksDropd.WithLabelValues(g.name).Inc()
		log.Printf("DROP_ACK_RATE: mensagem %s gravada, ACK descartado", clientID)
		return // gravou, mas o ACK "se perdeu na rede"
	}
	var ack map[string]any
	json.Unmarshal(res, &ack)
	ack["type"] = "ack"
	ack["client_message_id"] = clientID
	delete(ack, "message")
	b, _ := json.Marshal(ack)
	c.out <- b
}

var httpc = &http.Client{Timeout: 10 * time.Second}

func (g *gateway) call(ctx context.Context, user, method, path string, body any) (int, []byte) {
	b, _ := json.Marshal(body)
	req, _ := http.NewRequestWithContext(ctx, method, g.api+path, bytes.NewReader(b))
	req.Header.Set("X-User", user)
	req.Header.Set("Content-Type", "application/json")
	res, err := httpc.Do(req)
	if err != nil {
		return 502, []byte(`{"error":"messaging indisponível"}`)
	}
	defer res.Body.Close()
	out, _ := io.ReadAll(res.Body)
	return res.StatusCode, out
}

func (g *gateway) lookup(ctx context.Context, user string) (int64, error) {
	var out struct {
		ID int64 `json:"id"`
	}
	code, res := g.call(ctx, user, "GET", "/api/me", nil)
	if code != 200 || json.Unmarshal(res, &out) != nil {
		return 0, fmt.Errorf("usuário %q inválido", user)
	}
	return out.ID, nil
}
