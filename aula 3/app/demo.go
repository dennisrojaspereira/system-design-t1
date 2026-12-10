package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"log"
	"math/rand/v2"
	"net/http"
	"time"
)

// Modo demonstração (make demo): tráfego simulado para o Grafana ter dados
// em todos os painéis durante a aula, sem rodar k6 nem clicar na interface.
//
//	• leitores abrindo o feed (Rafa, Lia e fãs da estrela)
//	• autores comuns publicando
//	• conversa no grupo Trilhas por HTTP (a Nina, offline, recebe push)
func runDemo(ctx context.Context) {
	api := env("API_URL", "http://api:8080")
	readers := envInt("DEMO_READERS", 20)
	log.Printf("demo: %d leitores, posts e mensagens contínuos", readers)
	call := func(user, method, path string, body any) {
		var b []byte
		if body != nil {
			b, _ = json.Marshal(body)
		}
		req, _ := http.NewRequestWithContext(ctx, method, api+path, bytes.NewReader(b))
		req.Header.Set("X-User", user)
		req.Header.Set("Content-Type", "application/json")
		if res, err := httpc.Do(req); err == nil {
			res.Body.Close()
		}
	}
	for i := 0; i < readers; i++ {
		go func(i int) {
			for ctx.Err() == nil {
				user := []string{"rafa", "lia", "bia", fmt.Sprintf("fa%d", rand.IntN(1000))}[rand.IntN(4)]
				call(user, "GET", "/api/feed?limit=20", nil)
				time.Sleep(time.Duration(200+rand.IntN(400)) * time.Millisecond)
			}
		}(i)
	}
	go func() {
		for ctx.Err() == nil {
			call(fmt.Sprintf("autor%d", rand.IntN(100)), "POST", "/api/posts", map[string]string{"caption": "post da demo"})
			time.Sleep(time.Duration(500+rand.IntN(1000)) * time.Millisecond)
		}
	}()
	n := 0
	for ctx.Err() == nil {
		n++
		from := []string{"rafa", "bia", "lia"}[rand.IntN(3)]
		call(from, "POST", "/api/conversations/2/messages", map[string]string{
			"client_message_id": fmt.Sprintf("demo-%d-%d", time.Now().UnixNano(), n), "text": "mensagem da demo"})
		time.Sleep(time.Duration(1500+rand.IntN(2000)) * time.Millisecond)
	}
}
