# Atalhos do laboratório. Tudo aqui é só `docker compose` — veja o README
# se preferir digitar os comandos na mão (ou estiver no Windows sem make).
DC := docker compose --env-file .env $(if $(wildcard local.env),--env-file local.env)
ALL := --profile tools --profile demo

SCRIPT ?= feed
K6_VARS := VUS DURATION READER LIMIT MODE
K6_ENV := $(foreach v,$(K6_VARS),$(if $($(v)),-e $(v)=$($(v))))

.PHONY: lab1 lab2 lab3 lab4 lab5 lab6 lab7 caso-a caso-b apply demo demo-stop viral publisher-pause publisher-resume \
        push-down push-up kill-worker kill-gateway-b load fila outbox stream sessions ps logs down reset urls

# Troca de laboratório: mantém os dados e o histórico de métricas.
lab1 lab2 lab3 lab4 lab5 lab6 lab7 caso-b:
	cp labs/$@.env .env
	$(DC) $(ALL) down --remove-orphans
	$(DC) build
	$(DC) up -d --wait
	@$(MAKE) --no-print-directory urls

# Caso A já sobe com dois posts virais na frente da fila.
caso-a:
	cp labs/$@.env .env
	$(DC) $(ALL) down --remove-orphans
	$(DC) build
	$(DC) up -d --wait
	@$(DC) exec -T api social viral >/dev/null; $(DC) exec -T api social viral >/dev/null
	@$(MAKE) --no-print-directory urls

# Reaplica o .env depois de editar uma variável.
apply:
	$(DC) up -d --wait

# Tráfego simulado: o Grafana fica com dados em todos os painéis.
demo:
	$(DC) --profile demo up -d demo
	@echo "Demo ligada: abra o Grafana. Para desligar: make demo-stop"

demo-stop:
	$(DC) --profile demo stop demo

# O perfil gigante (300 mil seguidores) publica.
viral:
	@$(DC) exec -T api social viral

# Segura o publicador da outbox: o post é aceito, mas o evento não sai (Lab 2).
publisher-pause:
	@$(DC) exec -T api social call "/api/admin/publisher?paused=true"
publisher-resume:
	@$(DC) exec -T api social call "/api/admin/publisher?paused=false"

# Derruba e religa o provedor de push (APNs/FCM simulado) sem reiniciar nada.
push-down:
	@$(DC) exec -T redis redis-cli SET push:provider down >/dev/null; echo "provedor de push: fora do ar"
push-up:
	@$(DC) exec -T redis redis-cli SET push:provider up >/dev/null; echo "provedor de push: no ar (a fila drena com backoff)"

# Mata, sem aviso, um worker de fan-out.
kill-worker:
	@W=$$($(DC) ps -q fanout | head -1); \
	if [ -z "$$W" ]; then echo "Nenhum worker de fan-out rodando (WORKERS=0?)."; \
	else echo "kill -9 em $$W"; docker kill $$W >/dev/null; fi

# Derruba o gateway da Lia sem fechar as sessões: a presença fica velha até o TTL.
kill-gateway-b:
	$(DC) kill gateway-b
	@echo "gateway-b morto. 'make apply' traz de volta."

# make load SCRIPT=feed VUS=50 DURATION=1m READER=rafa
load:
	$(DC) run --rm $(K6_ENV) k6 run /scripts/$(SCRIPT).js

# O que está acontecendo, direto da fonte.
fila:
	@$(DC) exec -T pg psql -U social -c "SELECT post_id, author_id, mode, done || '/' || total AS progresso, attempts, round(extract(epoch FROM COALESCE(finished_at, clock_timestamp()) - started_at)::numeric, 1) AS s FROM fanout_progress ORDER BY post_id DESC LIMIT 10"
	@$(DC) exec -T redis redis-cli XINFO GROUPS posts

outbox:
	@$(DC) exec -T pg psql -U social -c "SELECT id, topic, payload, created_at, sent_at FROM outbox ORDER BY id DESC LIMIT 10"

sessions:
	@$(DC) exec -T redis sh -c 'for k in $$(redis-cli --scan --pattern "sessions:*"); do echo "$$k"; redis-cli ZRANGE $$k 0 -1 WITHSCORES; done; echo "agora: $$(date +%s)"'

ps:
	$(DC) ps

logs:
	$(DC) logs -f --tail 50 api fanout gateway-a gateway-b push

# Para tudo, mantém os volumes.
down:
	$(DC) $(ALL) down --remove-orphans

# Apaga tudo: banco, filas, fotos e histórico do Prometheus.
reset:
	$(DC) $(ALL) down -v --remove-orphans

urls:
	@echo ""
	@U=$$(sed -n 's/^UI_PORT=//p' local.env .env 2>/dev/null | tr -d '\r' | tail -1); echo "  Laboratório  http://localhost:$${U:-8090}   (feed, chat, grupo, push, mídia)"
	@G=$$(sed -n 's/^GRAFANA_PORT=//p' local.env .env 2>/dev/null | tr -d '\r' | tail -1); echo "  Grafana      http://localhost:$${G:-3000}"
	@P=$$(sed -n 's/^PROM_PORT=//p' local.env .env 2>/dev/null | tr -d '\r' | tail -1); echo "  Prometheus   http://localhost:$${P:-9090}"
	@A=$$(sed -n 's/^API_PORT=//p' local.env .env 2>/dev/null | tr -d '\r' | tail -1); echo "  API          http://localhost:$${A:-8080}"
	@echo ""
	@echo "  Modo do feed: $$(sed -n 's/^FEED_MODE=//p' .env | tr -d '\r')    Para a aula: make demo (Grafana com dados)."
	@echo ""
