package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
	"github.com/redis/go-redis/v9"
)

// Messaging (slides 11 a 16). O gateway segura a conexão; aqui moram as
// regras e o histórico. A mensagem é aceita quando está gravada: o ACK sai
// depois do commit, nunca antes.
var (
	chatAccepted   = promauto.NewCounterVec(prometheus.CounterOpts{Name: "chat_messages_total", Help: "Envios aceitos; duplicate=true é um retry reconhecido pelo client_message_id."}, []string{"kind", "duplicate"})
	chatDeliveries = promauto.NewCounterVec(prometheus.CounterOpts{Name: "chat_deliveries_total", Help: "Entregas potenciais por destinatário: live (sessão ativa) ou offline (vai por push e histórico)."}, []string{"path"})
	chatReplay     = promauto.NewCounter(prometheus.CounterOpts{Name: "chat_replay_requests_total", Help: "Recuperações de lacuna (GET …/messages?after=)."})
	chatSendDur    = promauto.NewHistogram(prometheus.HistogramOpts{Name: "chat_send_seconds", Help: "Do pedido ao ACK: gravar mensagem + outbox.", Buckets: []float64{.001, .0025, .005, .01, .025, .05, .1, .25, .5, 1}})
)

type message struct {
	ID             int64     `json:"message_id"`
	ConversationID int64     `json:"conversation_id"`
	Seq            int64     `json:"seq"`
	Sender         string    `json:"sender"`
	ClientID       string    `json:"client_message_id"`
	Body           string    `json:"text"`
	AssetID        *string   `json:"asset_id,omitempty"`
	CreatedAt      time.Time `json:"created_at"`
	senderID       int64
}

func decode(r *http.Request, v any) error {
	return json.NewDecoder(http.MaxBytesReader(nil, r.Body, 1<<20)).Decode(v)
}

// member confere se o usuário participa da conversa. O remetente vem da sessão,
// nunca do corpo da mensagem (slide 12).
func (a *API) member(ctx context.Context, w http.ResponseWriter, r *http.Request) (uid, conv int64, kind string, ok bool) {
	uid, err := users.id(ctx, a.db, r.Header.Get("X-User"))
	if err != nil {
		fail(w, 401, "%v", err)
		return
	}
	conv, _ = strconv.ParseInt(r.PathValue("id"), 10, 64)
	err = a.db.QueryRow(ctx, `SELECT c.kind FROM members m JOIN conversations c ON c.id = m.conversation_id
		WHERE m.conversation_id = $1 AND m.user_id = $2`, conv, uid).Scan(&kind)
	if errors.Is(err, pgx.ErrNoRows) {
		fail(w, 403, "%s não participa da conversa %d", r.Header.Get("X-User"), conv)
		return
	} else if err != nil {
		fail(w, 500, "%v", err)
		return
	}
	return uid, conv, kind, true
}

func (a *API) conversations(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	uid, err := users.id(ctx, a.db, r.Header.Get("X-User"))
	if err != nil {
		fail(w, 401, "%v", err)
		return
	}
	rows, err := a.db.Query(ctx, `
		SELECT c.id, c.kind, c.title, c.next_seq - 1, m.read_seq, m.delivered_seq,
		       (SELECT array_agg(u.username ORDER BY u.id) FROM members mm JOIN users u ON u.id = mm.user_id WHERE mm.conversation_id = c.id)
		FROM members m JOIN conversations c ON c.id = m.conversation_id
		WHERE m.user_id = $1 ORDER BY c.id`, uid)
	if err != nil {
		fail(w, 500, "%v", err)
		return
	}
	defer rows.Close()
	out := []map[string]any{}
	for rows.Next() {
		var id, last, read, deliv int64
		var kind, title string
		var members []string
		rows.Scan(&id, &kind, &title, &last, &read, &deliv, &members)
		out = append(out, map[string]any{"id": id, "kind": kind, "title": title, "last_seq": last,
			"read_seq": read, "delivered_seq": deliv, "members": members})
	}
	writeJSON(w, 200, out)
}

// GET /api/conversations/{id}/messages?after=41   recuperação de lacuna (slide 12/15)
// GET /api/conversations/{id}/messages?before=90  histórico para trás
func (a *API) history(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	_, conv, _, ok := a.member(ctx, w, r)
	if !ok {
		return
	}
	q := r.URL.Query()
	limit := min(max(atoiDef(q.Get("limit"), 50), 1), 200)
	var rows pgx.Rows
	var err error
	if after := q.Get("after"); after != "" {
		chatReplay.Inc()
		if d := envInt("REPLAY_DELAY_MS", 0); d > 0 { // a rede do metrô (Lab 6)
			time.Sleep(time.Duration(d) * time.Millisecond)
		}
		rows, err = a.db.Query(ctx, `SELECT m.id, m.conversation_id, m.seq, u.username, m.client_message_id, m.body, m.asset_id, m.created_at
			FROM messages m JOIN users u ON u.id = m.sender_id
			WHERE m.conversation_id = $1 AND m.seq > $2 ORDER BY m.seq LIMIT $3`, conv, atoiDef(after, 0), limit)
	} else {
		before := int64(atoiDef(q.Get("before"), 1<<62))
		rows, err = a.db.Query(ctx, `SELECT * FROM (
			SELECT m.id, m.conversation_id, m.seq, u.username, m.client_message_id, m.body, m.asset_id, m.created_at
			FROM messages m JOIN users u ON u.id = m.sender_id
			WHERE m.conversation_id = $1 AND m.seq < $2 ORDER BY m.seq DESC LIMIT $3) x ORDER BY seq`, conv, before, limit)
	}
	if err != nil {
		fail(w, 500, "%v", err)
		return
	}
	defer rows.Close()
	out := []message{}
	for rows.Next() {
		var m message
		rows.Scan(&m.ID, &m.ConversationID, &m.Seq, &m.Sender, &m.ClientID, &m.Body, &m.AssetID, &m.CreatedAt)
		out = append(out, m)
	}
	writeJSON(w, 200, out)
}

// POST /api/conversations/{id}/messages {client_message_id, text | asset_id}
// O gateway chama esta rota quando recebe send_message pelo WebSocket.
func (a *API) sendMessage(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	start := time.Now()
	uid, conv, kind, ok := a.member(ctx, w, r)
	if !ok {
		return
	}
	var in struct {
		ClientID string  `json:"client_message_id"`
		Text     string  `json:"text"`
		AssetID  *string `json:"asset_id"`
	}
	if decode(r, &in) != nil || in.ClientID == "" || (strings.TrimSpace(in.Text) == "" && in.AssetID == nil) {
		fail(w, 400, "envie {client_message_id, text | asset_id}")
		return
	}
	if in.AssetID != nil { // slide 17: só referência a um ativo pronto, do próprio remetente
		var state string
		var owner int64
		err := a.db.QueryRow(ctx, `SELECT state, owner_id FROM assets WHERE id = $1`, *in.AssetID).Scan(&state, &owner)
		if err != nil || owner != uid {
			fail(w, 404, "asset %s não encontrado", *in.AssetID)
			return
		}
		if state != "READY" {
			fail(w, 409, "asset %s ainda está %s: a mensagem fica pendente no app", *in.AssetID, state)
			return
		}
	}
	m, dup, err := a.persist(ctx, conv, uid, in.ClientID, in.Text, in.AssetID)
	if err != nil {
		fail(w, 500, "%v", err)
		return
	}
	m.Sender = r.Header.Get("X-User")
	chatAccepted.WithLabelValues(kind, strconv.FormatBool(dup)).Inc()
	chatSendDur.Observe(time.Since(start).Seconds())
	if !dup {
		a.kick() // o relay sai do publicador, logo depois do commit
	}
	writeJSON(w, 201, map[string]any{"message_id": m.ID, "seq": m.Seq, "duplicate": dup, "message": m})
}

// persist é o 14A: trava o contador da conversa, reconhece o reenvio e só
// então atribui seq. Mensagem e outbox entram no mesmo commit.
func (a *API) persist(ctx context.Context, conv, uid int64, clientID, text string, asset *string) (message, bool, error) {
	var m message
	tx, err := a.db.Begin(ctx)
	if err != nil {
		return m, false, err
	}
	defer tx.Rollback(ctx)
	var next int64
	if err := tx.QueryRow(ctx, `SELECT next_seq FROM conversations WHERE id = $1 FOR UPDATE`, conv).Scan(&next); err != nil {
		return m, false, err
	}
	err = tx.QueryRow(ctx, `SELECT id, conversation_id, seq, client_message_id, body, asset_id, created_at FROM messages
		WHERE conversation_id = $1 AND sender_id = $2 AND client_message_id = $3`, conv, uid, clientID).
		Scan(&m.ID, &m.ConversationID, &m.Seq, &m.ClientID, &m.Body, &m.AssetID, &m.CreatedAt)
	if err == nil {
		return m, true, nil // o ACK se perdeu e o Rafa reenviou: devolve o mesmo resultado
	} else if !errors.Is(err, pgx.ErrNoRows) {
		return m, false, err
	}
	err = tx.QueryRow(ctx, `INSERT INTO messages (conversation_id, seq, sender_id, client_message_id, body, asset_id)
		VALUES ($1, $2, $3, $4, $5, $6) RETURNING id, conversation_id, seq, client_message_id, body, asset_id, created_at`,
		conv, next, uid, clientID, text, asset).Scan(&m.ID, &m.ConversationID, &m.Seq, &m.ClientID, &m.Body, &m.AssetID, &m.CreatedAt)
	if err != nil {
		return m, false, err
	}
	tx.Exec(ctx, `UPDATE conversations SET next_seq = next_seq + 1 WHERE id = $1`, conv)
	if _, err := tx.Exec(ctx, `INSERT INTO outbox (topic, payload) VALUES ('messages', jsonb_build_object('message_id', $1::bigint))`, m.ID); err != nil {
		return m, false, err
	}
	m.senderID = uid
	return m, false, tx.Commit(ctx)
}

// ---------- relay (slide 13) e push (slide 18) ----------

type session struct {
	Device  string `json:"device"`
	Gateway string `json:"gateway"`
	Expires int64  `json:"expires_in_s"`
}

// sessions lê o diretório: sessions:{uid} é um sorted set "device|gateway" → expiração.
func sessions(ctx context.Context, rdb *redis.Client, uid int64) []session {
	now := time.Now().Unix()
	key := fmt.Sprintf("sessions:%d", uid)
	rdb.ZRemRangeByScore(ctx, key, "-inf", strconv.FormatInt(now, 10))
	zs, _ := rdb.ZRangeWithScores(ctx, key, 0, -1).Result()
	out := []session{}
	for _, z := range zs {
		dev, gw, _ := strings.Cut(z.Member.(string), "|")
		out = append(out, session{Device: dev, Gateway: gw, Expires: int64(z.Score) - now})
	}
	return out
}

// relayMessage roda no publicador, depois do commit: encaminha o evento aos
// gateways onde cada membro tem sessão e manda para a fila de push quem não tem.
func (a *API) relayMessage(ctx context.Context, payload []byte) error {
	var p struct {
		MessageID int64 `json:"message_id"`
	}
	json.Unmarshal(payload, &p)
	var m message
	var title string
	err := a.db.QueryRow(ctx, `SELECT m.id, m.conversation_id, m.seq, m.sender_id, u.username, m.client_message_id, m.body, m.asset_id, m.created_at, c.title
		FROM messages m JOIN users u ON u.id = m.sender_id JOIN conversations c ON c.id = m.conversation_id WHERE m.id = $1`, p.MessageID).
		Scan(&m.ID, &m.ConversationID, &m.Seq, &m.senderID, &m.Sender, &m.ClientID, &m.Body, &m.AssetID, &m.CreatedAt, &title)
	if err != nil {
		return err
	}
	rows, err := a.db.Query(ctx, `SELECT user_id FROM members WHERE conversation_id = $1`, m.ConversationID)
	if err != nil {
		return err
	}
	var members []int64
	for rows.Next() {
		var id int64
		rows.Scan(&id)
		members = append(members, id)
	}
	rows.Close()
	ev, _ := json.Marshal(map[string]any{"type": "message_created", "message": m})
	for _, uid := range members {
		ss := sessions(ctx, a.rdb, uid)
		gws := map[string]bool{}
		for _, s := range ss {
			gws[s.Gateway] = true
		}
		for gw := range gws {
			a.rdb.Publish(ctx, "gw:"+gw, fmt.Sprintf("%d\n%s", uid, ev))
		}
		if uid == m.senderID {
			continue
		}
		if len(ss) > 0 {
			chatDeliveries.WithLabelValues("live").Inc()
			continue
		}
		// Offline: avisa por push. Quem entrega o conteúdo é o histórico.
		chatDeliveries.WithLabelValues("offline").Inc()
		body := m.Body
		if m.AssetID != nil {
			body = "📷 foto"
		}
		a.rdb.XAdd(ctx, &redis.XAddArgs{Stream: streamPush, Values: map[string]any{
			"user_id": uid, "dedup_key": fmt.Sprintf("msg:%d:user:%d", m.ID, uid),
			"title": m.Sender + " em " + title, "body": body, "conversation_id": m.ConversationID,
			"enqueued_ms": time.Now().UnixMilli(),
		}})
	}
	return nil
}

// POST /api/conversations/{id}/receipts {delivered_seq?, read_seq?}
// Uma posição por membro, não um recibo por mensagem (slide 16).
func (a *API) receipt(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	uid, conv, _, ok := a.member(ctx, w, r)
	if !ok {
		return
	}
	var in struct {
		Delivered int64 `json:"delivered_seq"`
		Read      int64 `json:"read_seq"`
	}
	decode(r, &in)
	var d, rd int64
	err := a.db.QueryRow(ctx, `UPDATE members SET delivered_seq = GREATEST(delivered_seq, $3, $4), read_seq = GREATEST(read_seq, $4)
		WHERE conversation_id = $1 AND user_id = $2 RETURNING delivered_seq, read_seq`, conv, uid, in.Delivered, in.Read).Scan(&d, &rd)
	if err != nil {
		fail(w, 500, "%v", err)
		return
	}
	// avisa os outros membros online (os tiques ✓✓ do remetente)
	ev, _ := json.Marshal(map[string]any{"type": "receipt", "conversation_id": conv, "user": r.Header.Get("X-User"), "delivered_seq": d, "read_seq": rd})
	rows, _ := a.db.Query(ctx, `SELECT user_id FROM members WHERE conversation_id = $1 AND user_id <> $2`, conv, uid)
	for rows.Next() {
		var other int64
		rows.Scan(&other)
		for _, s := range sessions(ctx, a.rdb, other) {
			a.rdb.Publish(ctx, "gw:"+s.Gateway, fmt.Sprintf("%d\n%s", other, ev))
		}
	}
	rows.Close()
	writeJSON(w, 200, map[string]any{"delivered_seq": d, "read_seq": rd})
}

// GET /api/presence?users=lia,rafa — presença é uma estimativa: sessões com TTL.
func (a *API) presence(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	out := map[string]any{}
	for _, u := range strings.Split(r.URL.Query().Get("users"), ",") {
		if uid, err := users.id(ctx, a.db, u); err == nil {
			out[u] = sessions(ctx, a.rdb, uid)
		}
	}
	writeJSON(w, 200, out)
}

// ---------- o celular de cada pessoa (o que o push entregou) ----------

func (a *API) notifications(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	uid, err := users.id(ctx, a.db, r.URL.Query().Get("user"))
	if err != nil {
		fail(w, 404, "%v", err)
		return
	}
	rows, err := a.db.Query(ctx, `SELECT id, dedup_key, title, body, created_at FROM notifications WHERE user_id = $1 ORDER BY id DESC LIMIT 30`, uid)
	if err != nil {
		fail(w, 500, "%v", err)
		return
	}
	defer rows.Close()
	out := []map[string]any{}
	for rows.Next() {
		var id int64
		var key, title, body string
		var at time.Time
		rows.Scan(&id, &key, &title, &body, &at)
		out = append(out, map[string]any{"id": id, "dedup_key": key, "title": title, "body": body, "at": at})
	}
	writeJSON(w, 200, out)
}

func (a *API) clearNotifications(w http.ResponseWriter, r *http.Request) {
	uid, err := users.id(r.Context(), a.db, r.URL.Query().Get("user"))
	if err != nil {
		fail(w, 404, "%v", err)
		return
	}
	a.db.Exec(r.Context(), `DELETE FROM notifications WHERE user_id = $1`, uid)
	writeJSON(w, 200, map[string]any{"cleared": true})
}
