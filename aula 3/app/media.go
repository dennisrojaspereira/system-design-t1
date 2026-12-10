package main

import (
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"time"

	"github.com/jackc/pgx/v5"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promauto"
)

// Asset Service (slide 17). A foto viaja fora do WebSocket:
//
//	1. app pede upload        → URL assinada (uma operação, um objeto, tempo curto)
//	2. app faz PUT direto     → o "object storage" do lab (um diretório)
//	3. serviço valida         → PROCESSING → READY | REJECTED
//	4. mensagem leva asset_id → quem recebe pede acesso e baixa com URL assinada
//
// No laboratório o storage e a "CDN privada" são a própria API servindo /media.
var assetEvents = promauto.NewCounterVec(prometheus.CounterOpts{Name: "assets_total", Help: "Ciclo de vida dos anexos."}, []string{"event"})

func mediaDir() string { return env("MEDIA_DIR", "/data/media") }

func sign(op, id string, exp int64) string {
	m := hmac.New(sha256.New, []byte(env("MEDIA_SECRET", "segredo-so-do-laboratorio")))
	fmt.Fprintf(m, "%s|%s|%d", op, id, exp)
	return hex.EncodeToString(m.Sum(nil))
}

func signedURL(op, id string, ttl time.Duration) string {
	exp := time.Now().Add(ttl).Unix()
	return fmt.Sprintf("/media/%s/%s?exp=%d&sig=%s", op, id, exp, sign(op, id, exp))
}

func checkSig(r *http.Request, op, id string) error {
	exp, _ := strconv.ParseInt(r.URL.Query().Get("exp"), 10, 64)
	if time.Now().Unix() > exp {
		return errors.New("URL assinada expirou")
	}
	if !hmac.Equal([]byte(sign(op, id, exp)), []byte(r.URL.Query().Get("sig"))) {
		return errors.New("assinatura inválida")
	}
	return nil
}

// POST /api/assets {mime, size} → {asset_id, upload_url}
func (a *API) createAsset(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	uid, err := users.id(ctx, a.db, r.Header.Get("X-User"))
	if err != nil {
		fail(w, 401, "%v", err)
		return
	}
	var in struct {
		Mime string `json:"mime"`
		Size int64  `json:"size"`
	}
	decode(r, &in)
	maxMB := int64(envInt("ASSET_MAX_MB", 10))
	if in.Size > maxMB<<20 {
		fail(w, 413, "o limite é %d MB", maxMB)
		return
	}
	b := make([]byte, 8)
	rand.Read(b)
	id := "as_" + hex.EncodeToString(b)
	if _, err := a.db.Exec(ctx, `INSERT INTO assets (id, owner_id, mime) VALUES ($1, $2, $3)`, id, uid, in.Mime); err != nil {
		fail(w, 500, "%v", err)
		return
	}
	assetEvents.WithLabelValues("created").Inc()
	ttl := time.Duration(envInt("SIGNED_URL_TTL_S", 300)) * time.Second
	writeJSON(w, 201, map[string]any{"asset_id": id, "upload_url": signedURL("put", id, ttl), "method": "PUT", "expires_in_s": ttl.Seconds()})
}

// PUT /media/put/{id}?exp&sig — os bytes chegam aqui, nunca pelo WebSocket.
func (a *API) uploadAsset(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if err := checkSig(r, "put", id); err != nil {
		fail(w, 403, "%v", err)
		return
	}
	maxMB := int64(envInt("ASSET_MAX_MB", 10))
	os.MkdirAll(mediaDir(), 0o755)
	f, err := os.Create(filepath.Join(mediaDir(), id))
	if err != nil {
		fail(w, 500, "%v", err)
		return
	}
	n, err := io.Copy(f, io.LimitReader(r.Body, maxMB<<20+1))
	f.Close()
	if err != nil {
		fail(w, 500, "%v", err)
		return
	}
	tag, _ := a.db.Exec(r.Context(), `UPDATE assets SET state = 'PROCESSING', size_bytes = $2 WHERE id = $1 AND state = 'PENDING'`, id, n)
	if tag.RowsAffected() == 0 {
		fail(w, 409, "asset %s já recebeu os bytes", id)
		return
	}
	assetEvents.WithLabelValues("uploaded").Inc()
	go a.validateAsset(id, n, maxMB)
	writeJSON(w, 200, map[string]any{"asset_id": id, "state": "PROCESSING", "bytes": n})
}

// validateAsset confere tipo e tamanho pelos bytes, não pelo que o app disse.
func (a *API) validateAsset(id string, size, maxMB int64) {
	ctx := context.Background()
	time.Sleep(time.Duration(envInt("ASSET_PROCESS_MS", 2500)) * time.Millisecond) // miniatura, antivírus…
	head := make([]byte, 512)
	f, err := os.Open(filepath.Join(mediaDir(), id))
	if err == nil {
		f.Read(head)
		f.Close()
	}
	mime := http.DetectContentType(head)
	state, why := "READY", ""
	switch {
	case size > maxMB<<20:
		state, why = "REJECTED", "maior que o limite"
	case mime != "image/jpeg" && mime != "image/png" && mime != "image/gif" && mime != "image/webp":
		state, why = "REJECTED", "não é uma imagem ("+mime+")"
	}
	a.db.Exec(ctx, `UPDATE assets SET state = $2, mime = $3, error = NULLIF($4, '') WHERE id = $1`, id, state, mime, why)
	assetEvents.WithLabelValues(state).Inc()
}

func (a *API) getAsset(w http.ResponseWriter, r *http.Request) {
	var state, mime string
	var size *int64
	var why *string
	err := a.db.QueryRow(r.Context(), `SELECT state, COALESCE(mime, ''), size_bytes, error FROM assets WHERE id = $1`, r.PathValue("id")).
		Scan(&state, &mime, &size, &why)
	if errors.Is(err, pgx.ErrNoRows) {
		fail(w, 404, "asset não existe")
		return
	}
	writeJSON(w, 200, map[string]any{"asset_id": r.PathValue("id"), "state": state, "mime": mime, "size": size, "error": why})
}

// GET /api/assets/{id}/access — só o dono ou quem está numa conversa onde o
// asset foi enviado recebe a URL de download.
func (a *API) assetAccess(w http.ResponseWriter, r *http.Request) {
	ctx := r.Context()
	uid, err := users.id(ctx, a.db, r.Header.Get("X-User"))
	if err != nil {
		fail(w, 401, "%v", err)
		return
	}
	id := r.PathValue("id")
	var ok bool
	a.db.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM assets WHERE id = $1 AND owner_id = $2 AND state = 'READY')
		OR EXISTS (SELECT 1 FROM messages m JOIN members mb ON mb.conversation_id = m.conversation_id
		           WHERE m.asset_id = $1 AND mb.user_id = $2)`, id, uid).Scan(&ok)
	if !ok {
		assetEvents.WithLabelValues("access_denied").Inc()
		fail(w, 403, "%s não tem acesso a %s", r.Header.Get("X-User"), id)
		return
	}
	ttl := time.Duration(envInt("SIGNED_URL_TTL_S", 300)) * time.Second
	writeJSON(w, 200, map[string]any{"url": signedURL("get", id, ttl), "expires_in_s": ttl.Seconds()})
}

func (a *API) downloadAsset(w http.ResponseWriter, r *http.Request) {
	id := r.PathValue("id")
	if err := checkSig(r, "get", id); err != nil {
		fail(w, 403, "%v", err)
		return
	}
	var mime string
	a.db.QueryRow(r.Context(), `SELECT COALESCE(mime, 'application/octet-stream') FROM assets WHERE id = $1 AND state = 'READY'`, id).Scan(&mime)
	if mime == "" {
		fail(w, 404, "asset não está pronto")
		return
	}
	w.Header().Set("Content-Type", mime)
	w.Header().Set("Cache-Control", "private, max-age=300")
	assetEvents.WithLabelValues("downloaded").Inc()
	http.ServeFile(w, r, filepath.Join(mediaDir(), id))
}

// assetJanitor apaga uploads que nunca chegaram (a regra de lifecycle do bucket).
func (a *API) assetJanitor(ctx context.Context) {
	for {
		select {
		case <-ctx.Done():
			return
		case <-time.After(time.Minute):
		}
		rows, err := a.db.Query(ctx, `DELETE FROM assets WHERE state = 'PENDING' AND created_at < now() - interval '1 hour' RETURNING id`)
		if err != nil {
			continue
		}
		for rows.Next() {
			var id string
			rows.Scan(&id)
			os.Remove(filepath.Join(mediaDir(), id))
			log.Printf("asset %s abandonado: removido", id)
		}
		rows.Close()
	}
}
