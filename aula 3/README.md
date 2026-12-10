# System Design na Prática — Aula 03

**Rede social com feed, chat e notificações** · 19h–21h

> Lia publica a foto da trilha e Rafa abre o feed. Para testar o desenho, a turma imagina um perfil com 10 milhões de seguidores. Depois Rafa chama Lia no chat. Lia perde a conexão, recupera a mensagem que faltava e recebe uma foto enviada por Rafa.

Material da terceira aula: um feed que evolui de **pull** para **push com workers** e depois para **híbrido**, e um chat com **WebSocket**, ACK depois de gravar, sequência por conversa, recuperação de lacunas, grupos, mídia por referência e push. Tudo roda no seu notebook e cada promessa aparece no Grafana.

| Arquivo | O que é |
|---|---|
| [ROTEIRO.md](ROTEIRO.md) | Roteiro da aula, slide a slide, com as contas, as perguntas e onde mostrar no lab |
| [Quadro no Excalidraw](https://app.excalidraw.com/l/4asILku8pYe/3mfmetwT7pe) | Os slides 01–19, o guia técnico 01A–01C, os aprofundamentos 06A e 14A–14D e os exercícios |
| [Roteiro de apresentação](https://docs.google.com/document/d/1jk4Yl1fFkmWnRd9dOmBxc-57Vh0pr9h08vCTvDsGLbY/edit) | Fala, pergunta e transição de cada slide |
| [LABS.md](LABS.md) | Os sete laboratórios e os dois casos de investigação, passo a passo |
| `app/` | A rede social (Go): um binário, cinco papéis — `api`, `fanout`, `gateway`, `push` e `demo` |
| `ui/` | Interface do laboratório: feed com selo de origem, OFFSET × cursor, progresso do fan-out, dois celulares em gateways diferentes, grupo, celular da Nina e painel de presença |
| `db/` | Esquema do Postgres: users, posts, follows, feed_items, outbox, conversas, mensagens, assets |
| `k6/` | Carga: leitores rolando o feed e autores publicando |
| `observability/` | Prometheus e o dashboard do Grafana |
| `labs/` | Um `.env` por laboratório |

## Pré-requisitos

- Docker com Compose v2 (Docker Desktop, OrbStack ou equivalente), com pelo menos 4 CPUs e 4 GB.
- `make`. Sem ele, veja "Sem make" abaixo.
- Portas livres: 8090 (laboratório), 3000 (Grafana), 9090 (Prometheus) e 8080 (API). Rode `make down` nas aulas anteriores antes. Para trocar as portas, copie `local.env.example` para `local.env`: o `make` lê esse arquivo depois do `.env` do lab, então as portas sobrevivem à troca de laboratório.

## Começando

```bash
make lab1
```

Abra **http://localhost:8090**. A primeira subida compila a aplicação e cria a história: Lia, Rafa, Bia, Nina, a **estrela** (300 mil seguidores) e os 500 autores que o Rafa segue. Leva cerca de 30 s.

O Grafana fica em http://localhost:3000 — o dashboard **Rede social — Aula 03** é a página inicial, sem login. A primeira fileira são as três promessas da aula: p95 do feed, tempo até o post ficar visível e tempo até o ACK do chat.

## Para a aula, sem esperar

```bash
make lab1     # sobe tudo
make demo     # leitores, autores e mensagens simulados: Grafana com dados em todos os painéis
make viral    # a estrela publica (o slide 07, pelo terminal)
```

## A arquitetura

```
FEED · ESCRITA   app ─► POST /posts ─► Post Store + outbox ─► publicador ─► stream "posts" ─► workers de fan-out ─► Feed Store
                                       (mesmo commit)                        (Kafka no quadro)   (lotes, idempotentes)  (referências)
FEED · LEITURA   app ─► GET /feed ─► Feed Service ─┬─ Feed Store (timeline pronta)
                                                   └─ Post Store (perfis gigantes, no V3) ─► merge + dedup + cursor

CHAT             app Rafa ⇄ gateway A ─► Messaging (grava antes do ACK) ─► relay ─► gateway B ⇄ app Lia
                                  └── diretório de sessões (TTL + heartbeat)        └─ offline ─► fila "push" ─► worker ─► APNs/FCM
MÍDIA            app ─► URL assinada ─► PUT direto no storage ─► valida ─► asset_id na mensagem ─► download assinado
```

| Peça | No laboratório | Em produção seria |
|---|---|---|
| Backend modular | `social api` (Go): Post, Follow, Feed, Messaging e Asset no mesmo processo | serviços separados quando o time e a carga pedirem |
| Post Store, Follow Store, histórico | PostgreSQL | PostgreSQL; histórico em Cassandra quando o volume justificar |
| Broker | Redis Streams (grupo de consumidores, ACK, pendentes) | Kafka |
| Feed Store | tabela `feed_items`, com capacidade simulada (`FEED_STORE_WPS`) | Redis/Cassandra por leitor |
| Gateway WebSocket | `social gateway` ×2 (A e B) | frota atrás de um balanceador L4 |
| Diretório de sessões e relay | Redis: sorted set com expiração e pub/sub | Redis, ou um serviço de presença |
| Push | `social push` + provedor simulado | APNs, FCM |
| Object storage e CDN privada | a própria API servindo `/media` com URLs assinadas | S3/GCS + CDN com URL assinada |

## Os laboratórios

| Lab | Slides | Tema | Problema que você vai ver |
|---|---|---|---|
| 1 | 03–05 | Feed V1 (pull) e cursor | OFFSET repete um post; cada abertura consulta 500 autores |
| 2 | 06, 06A | Outbox, fila e workers | O worker cai depois do lote; o lote é repetido sem duplicar |
| 3 | 07 | O post viral | 300 mil seguidores a 20 mil escritas/s levam 15 s, não 10 |
| 4 | 08, 09 | Feed V3 híbrido | Perfil gigante sem fan-out; merge, dedup e falha parcial |
| 5 | 11–13 | Chat ao vivo | ACK perdido, reenvio, gateway morto, presença velha |
| 6 | 15 | Reconexão | A 43 chega antes da 42 |
| 7 | 16–18 | Grupos, mídia e push | Provedor de push fora do ar; o chat continua |
| Casos A e B | 10, 09 | Investigue | Dois sintomas, sem a causa |

Cada `make labN` copia `labs/labN.env` para `.env` e recria os containers, mantendo dados e métricas. Para um experimento dentro do lab, edite o `.env` e rode `make apply`.

## Comandos

```bash
make lab1 … lab7        # troca de laboratório
make caso-a caso-b      # casos de investigação
make demo  demo-stop    # liga e desliga o tráfego simulado
make apply              # reaplica o .env
make viral              # o perfil gigante publica
make publisher-pause    # segura a outbox (publisher-resume solta)
make kill-worker        # mata um worker de fan-out
make kill-gateway-b     # derruba o gateway da Lia sem limpar as sessões
make push-down push-up  # provedor de push fora / dentro do ar, sem reiniciar
make fila               # progresso do fan-out e o grupo do stream
make outbox             # a outbox, direto do banco
make sessions           # o diretório de sessões
make load SCRIPT=feed VUS=50 DURATION=1m [READER=rafa] [MODE=pull|push|hybrid]
make load SCRIPT=publish VUS=10 DURATION=30s
make logs               # api, workers, gateways e push
make down               # para tudo, mantém os dados
make reset              # apaga tudo
```

## A API

O cabeçalho `X-User` diz quem é (`lia`, `rafa`, `bia`, `nina`, `estrela`, `autor0`…`autor499`, `fa0`…`fa299999`). É o atalho do laboratório no lugar de um token.

```bash
# feed: o contrato é o mesmo nos três modos
curl -s -H 'X-User: rafa' 'localhost:8080/api/feed?limit=20'
curl -s -H 'X-User: rafa' 'localhost:8080/api/feed?limit=20&cursor=<next_cursor>'
curl -s -H 'X-User: rafa' 'localhost:8080/api/feed?limit=2&paging=offset&offset=2'   # o jeito que quebra

# publicar e seguir
curl -s -XPOST -H 'X-User: lia' -d '{"caption":"Foto da trilha"}' localhost:8080/api/posts
curl -s -XPOST -H 'X-User: nina' localhost:8080/api/follows/estrela
curl -s localhost:8080/api/fanout                          # progresso do fan-out por post

# chat por HTTP (o gateway usa estas rotas por trás do WebSocket)
curl -s -XPOST -H 'X-User: rafa' -d '{"client_message_id":"m-1","text":"oi"}' localhost:8080/api/conversations/1/messages
curl -s -XPOST -H 'X-User: rafa' -d '{"client_message_id":"m-1","text":"oi"}' localhost:8080/api/conversations/1/messages  # duplicate: true
curl -s -H 'X-User: lia' 'localhost:8080/api/conversations/1/messages?after=0'
curl -s 'localhost:8080/api/presence?users=rafa,lia'

# WebSocket: ws://localhost:8090/ws/a?user=rafa&device=celular
#   → {"type":"send_message","conversation_id":1,"client_message_id":"…","text":"…"}
#   ← {"type":"ack","message_id":…,"seq":…,"duplicate":false}
#   ← {"type":"message_created","message":{…}}
#   → {"type":"delivered","conversation_id":1,"seq":…}  ·  {"type":"read",…}  ·  {"type":"ping"}
```

## Sem make

```bash
cp labs/lab1.env .env
docker compose --env-file .env down --remove-orphans
docker compose --env-file .env up -d --build --wait
docker compose --env-file .env run --rm -e VUS=20 k6 run /scripts/feed.js
```

Com portas trocadas, acrescente `--env-file local.env` depois de `--env-file .env`.

## Limites deste laboratório

- Tudo roda numa máquina só, num Postgres só. Os números absolutos não valem para produção; as razões (200 leituras por publicação, escritas ÷ capacidade, envios × destinatários) e as curvas, sim.
- A capacidade do Feed Store é simulada por um balde compartilhado no Redis. Sem ele, o limite vira o disco do seu notebook, que muda de máquina para máquina.
- Redis Streams faz o papel do Kafka: mesmo modelo de grupo de consumidores, ACK e reentrega, sem partições nem retenção longa.
- A "autenticação" é o nome do usuário no cabeçalho ou na URL do WebSocket. Em produção, um token de sessão validado pelo gateway.
- O feed é cronológico, sem ranking. Não há criptografia ponta a ponta, moderação, nem busca.
- O histórico do chat fica no PostgreSQL. Cassandra, CAP e PACELC (14–14D) são discussão de quadro, não lab.
