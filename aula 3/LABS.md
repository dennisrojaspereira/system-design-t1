# Laboratórios — Aula 03: Rede social com feed, chat e notificações

Sete laboratórios e dois casos de investigação. O ciclo é o das aulas anteriores:

1. **Suba o estágio** (`make labN`).
2. **Provoque**: publique um post viral, derrube um worker, perca um ACK, derrube um gateway.
3. **Olhe** o laboratório (http://localhost:8090) e o Grafana (http://localhost:3000, ou a porta de `GRAFANA_PORT` em `local.env`).
4. **Mude uma coisa** no `.env`, rode `make apply` e veja o que muda.

Dados e métricas são mantidos entre os labs. `make reset` apaga tudo.

> **Sobre os números.** Os valores de referência foram medidos num notebook com o lab inteiro na mesma máquina. A capacidade do Feed Store é um limite **simulado** (`FEED_STORE_WPS`), compartilhado por todos os workers num balde no Redis: é ele que transforma o slide 07 numa conta de verdade. O Kafka do quadro é o Redis Streams no lab (grupo de consumidores, ACK, pendentes, reentrega).

| Lab | Slides | Tema | Problema que você vai ver | Ao vivo? |
|---|---|---|---|---|
| 1 | 03–05 | Feed V1 (pull) e cursor | OFFSET repete um post; cada abertura consulta 500 autores | sim |
| 2 | 06, 06A | Feed V2: outbox, fila e workers | O worker cai depois do lote; o lote é repetido sem duplicar | sim |
| 3 | 07 | O post viral | 300 mil seguidores a 20 mil escritas/s não cabem em 10 s | sim |
| 4 | 08, 09 | Feed V3 híbrido | 0 escritas para o perfil gigante; merge, dedup e falha parcial | sim |
| 5 | 11–13 | Chat: WebSocket, ACK, relay | ACK perdido, reenvio, gateway morto, presença velha | sim |
| 6 | 15 | Reconexão | A 43 chega antes da 42 | sim |
| 7 | 16–18 | Grupos, mídia e push | Provedor de push fora do ar; o chat continua | sim |
| A, B | 10, 09 | Investigue | Sintoma sem causa | fechamento ou casa |

---

## Lab 1 — Feed V1: montar na leitura e paginar por cursor

**Arquitetura:** app → API de feed → `follows` ⋈ `posts` (a consulta do slide 05). Sem workers (`WORKERS=0`).

```bash
make lab1
```

A primeira subida cria a história (Lia, Rafa, Bia, Nina e a estrela) e a multidão: **500 autores** que o Rafa segue, 20 posts cada, e **300 mil fãs** da estrela. Leva cerca de 30 s.

### 1a. OFFSET × cursor (slide 04)

Aba **Feed**, card *OFFSET × cursor*: **1. Página 1** → **2. Lia publica um post novo** → **3. Página 2 dos dois jeitos**.

**O que observar**

- Com `OFFSET 2`, o último item da página 1 aparece de novo (em vermelho). O offset conta posições, e a lista andou.
- Com o cursor, a página continua abaixo do último item visto.
- O mesmo por `curl`:

```bash
curl -s -H 'X-User: rafa' 'localhost:8080/api/feed?limit=2'                       # anote next_cursor
curl -s -XPOST -H 'X-User: lia' -d '{"caption":"novo"}' localhost:8080/api/posts
curl -s -H 'X-User: rafa' 'localhost:8080/api/feed?limit=2&paging=offset&offset=2'
curl -s -H 'X-User: rafa' 'localhost:8080/api/feed?limit=2&cursor=<next_cursor>'
```

### 1b. O custo do pull (slide 05)

```bash
make load SCRIPT=feed VUS=20 DURATION=30s READER=rafa
```

**Painéis:** *GET /feed · latência* e *V1 · autores consultados por página* (500 em toda abertura). Referência: p95 da primeira página ≈ 110 ms com 20 leitores.

**Experimentos**

1. Faça o Rafa deixar de seguir e voltar a seguir alguém: `curl -XDELETE -H 'X-User: rafa' localhost:8080/api/follows/autor1`. Publicar continua custando um INSERT; ler continua custando 500 autores.
2. Compare os modos sem trocar de lab: `make load SCRIPT=feed VUS=20 DURATION=30s READER=rafa MODE=push`. A timeline já estava pronta (o seed materializou os posts antigos).

**Perguntas**

- O Rafa abriu o feed cinco vezes sem post novo. O que fizemos cinco vezes?
- Por que o cursor carrega `created_at` **e** `id`?
- Se o Rafa seguisse 5.000 perfis, qual linha do Grafana mudaria primeiro?

---

## Lab 2 — Feed V2: outbox, fila e workers

**Arquitetura:** `POST /posts` → post + outbox no mesmo commit → publicador → stream `posts` → 2 workers → `feed_items`.

```bash
make lab2      # FEED_MODE=push · WORKERS=2 · FAULT=crash_after_write
```

### 2a. O worker cai depois de gravar

Aba **Feed** → **⚡ Post viral**.

**O que observar**

- `make logs`: *FAULT=crash_after_write: gravei 1000 referências do post N e vou cair antes do ACK*.
- O evento fica pendente no stream (*posts · com worker, sem ACK*). Cerca de 10 s depois (`RECLAIM_S`), outro worker o **reivindica** e retoma do último progresso registrado: o lote que caiu é gravado de novo.
- Painel *Feed Store · escritas/s*: 1.000 escritas "já existiam". `UNIQUE (user_id, post_id)` segurou.
- Prova no banco:

```bash
docker compose exec pg psql -U social -c \
  "SELECT count(*), count(DISTINCT user_id) FROM feed_items WHERE post_id = (SELECT max(post_id) FROM fanout_progress)"
```

### 2b. A outbox segura o evento (06A)

```bash
make publisher-pause
```

Publique como `lia`. O post é aceito (201), mas *outbox pendente* sobe e a idade da outbox cresce. O feed do Rafa não mostra o post. `make publisher-resume` e ele aparece.

**Perguntas**

- Por que não publicar no Kafka **dentro** da transação do post?
- O publicador enviou o evento e caiu antes de marcar `sent_at`. O que acontece? Quem precisa estar preparado?
- O que mede melhor o atraso do usuário: idade da outbox, idade da fila ou *post visível*?

---

## Lab 3 — Quando a V2 estoura: o post viral

**Arquitetura:** a do lab 2, com o Feed Store limitado a **20 mil escritas/s** (`FEED_STORE_WPS`), compartilhadas por todos os workers.

```bash
make lab3
```

**A conta antes do clique** (a mesma razão do slide 07, em escala de notebook):

| | Slide 07 | Lab 3 |
|---|---|---|
| Seguidores | 10 milhões | 300 mil |
| Escritas disponíveis | 100 mil/s | 20 mil/s |
| Cabem em 10 s | 1 milhão | 200 mil |
| Tempo para todos | ≥ 100 s | **≥ 15 s** |

Clique em **⚡ Post viral** e acompanhe a barra.

**O que observar**

- A barra anda a ~20 mil por segundo; o tempo fica vermelho depois de 10 s e termina perto de **15 s**.
- Publique como `lia` durante o viral: com um worker só, o post dela **espera na fila** atrás do viral.
- *Post visível* inclui o tempo de fila.

**Experimentos**

1. `WORKERS=4` no `.env`, `make apply`, e dispare **dois** virais seguidos. Cada um leva ~30 s: mais workers disputam a mesma capacidade.
2. Com 4 workers, publique como `lia` durante os virais: agora há worker livre e o post dela sai em milissegundos. Workers isolam a fila; não aumentam o storage.
3. `FEED_STORE_WPS=0` (sem limite) e repita: quem é o gargalo agora? (O Postgres do seu notebook.)

**Perguntas**

- Quantas escritas cabem na meta? E quanto tempo levaria para todos?
- O evento no stream é um só. De onde vêm as 300 mil escritas?
- Que número você levaria para a reunião para justificar o modelo híbrido?

---

## Lab 4 — Feed V3: escrita e leitura híbridas

**Arquitetura:** autor com ≥ 10 mil seguidores (`CELEB_THRESHOLD`) não é materializado; o Feed Service junta a timeline com os posts recentes dos perfis gigantes seguidos.

```bash
make lab4
```

### 4a. Escrita híbrida (slide 08)

**⚡ Post viral**: a linha do fan-out mostra *pull na leitura* e 0 escritas, em milissegundos. Publique como `lia`: push normal.

### 4b. Merge e dedup (slide 09)

Abra o feed como `rafa`: selos `timeline` e `celeb`. Se você fez o lab 3 antes, os virais de lá estão no Feed Store **e** no ramo dos perfis gigantes: aparecem uma vez, com o selo **`ambas`**. Painel *V3 · merge*.

Como `fa42` (só segue a estrela), o feed vem inteiro do ramo `celeb`.

### 4c. Falha parcial

```bash
# no .env
POST_STORE_FAIL_RATE=0.5
make apply
```

Abra o feed do `rafa` várias vezes: metade das vezes vem **503** com *tente de novo com o mesmo cursor*. Troque para `PARTIAL_POLICY=advance`, `make apply`: a página vem só com a timeline, marcada **PARCIAL**, e o cursor anda — o post da estrela daquela faixa nunca mais aparece nas páginas seguintes.

**Perguntas**

- Se um perfil tem muitos seguidores mas poucos ativos hoje, vale escrever para todos?
- Por que o cursor nasce da página entregue, e não da primeira fonte que respondeu?
- O que dá para degradar quando a fonte dos perfis gigantes fica lenta?

---

## Lab 5 — Chat: WebSocket, ACK depois de gravar, relay entre gateways

**Arquitetura:** app do Rafa ⇄ **gateway A** ⇄ Messaging (Postgres) → relay (Redis pub/sub) → **gateway B** ⇄ app da Lia. Diretório de sessões: `sessions:{user}` com expiração de 30 s, renovada pelo heartbeat a cada 10 s.

```bash
make lab5      # DROP_ACK_RATE=0.33
```

Aba **Chat 1:1**. Os dois celulares ficam verdes. Abra o DevTools → Rede → WS.

### 5a. O ACK se perde

Mande várias mensagens do Rafa. Um em cada três ACKs é descartado **depois** da gravação.

- O app reenvia em 3 s com o **mesmo** `client_message_id`; o log mostra *retry reconhecido: mesma mensagem*. A Lia vê uma mensagem só.
- Marque **reenvio do Rafa com client_message_id novo (errado)** e mande de novo: duplicadas na Lia, com `seq` diferentes.
- Tiques no Rafa: ✓ aceita → ✓✓ entregue → ✓✓ lida (azul). Três eventos diferentes.

### 5b. O gateway morre

```bash
make kill-gateway-b
make sessions        # a sessão da Lia no gateway b continua lá até o TTL
```

Mande uma mensagem do Rafa. O app da Lia tenta o B duas vezes, vai para o A (o "balanceador") e recupera pelo histórico o que perdeu. Aba **Painel**: a sessão velha `lia|b` some quando o TTL vence. `make apply` traz o B de volta.

**Painéis:** *Conexões WebSocket por gateway* · *ACKs perdidos e recuperações* · *Envios e entregas*.

**Perguntas**

- Enquanto a sessão velha existia, o relay mandou a mensagem para um gateway morto. Por que nada se perdeu?
- O que o ACK promete? E o ✓✓ entregue?
- Por que o remetente vem da sessão e não do corpo da mensagem?

---

## Lab 6 — Reconexão: a 43 chegou, cadê a 42?

**Arquitetura:** a do lab 5, com a recuperação por HTTP demorando 2 s (`REPLAY_DELAY_MS`): a entrega ao vivo ganha a corrida.

```bash
make lab6
```

Aba **Chat 1:1** → **▶ Lia viu a N, cai, Rafa manda N+1 e N+2**. O script derruba a Lia, o Rafa manda N+1 (fica só no histórico), a Lia reconecta e o Rafa manda N+2 assim que ela volta.

**O que observar (app correto)**

- Faixa amarela da Lia: *aplicada até N · buffer [N+2] · buscando histórico…*
- Log: *seq N+2 no buffer: falta N+1* → *histórico trouxe N+1, N+2* → *seq N+2 repetida: descartada pelo message_id*.
- A tela fica em ordem e o cursor só avança depois.

**Agora o app ingênuo:** marque **app da Lia ingênuo** e rode de novo. Ele usa a última recebida como cursor e pede o histórico depois que a tela carrega. Resultado: **LACUNA: faltou N+1**, para sempre. E o Rafa vê ✓✓ lida numa mensagem que a Lia nunca recebeu: a posição de leitura dela "mentiu".

**Perguntas**

- Qual posição o app envia na próxima chamada HTTP? O que ele faz com a 43 enquanto espera?
- Reenvio do Rafa: qual identificador? Replay da Lia: qual identificador? Por que são dois?
- Com `REPLAY_DELAY_MS=0`, o bug do ingênuo ainda acontece? (Às vezes. Por isso é bug.)

---

## Lab 7 — Grupos, mídia e push

**Arquitetura:** grupo Trilhas (Rafa, Lia, Bia, Nina). Relay para quem está online; fila `push` → worker → provedor simulado (APNs/FCM) para quem não está. Mídia: URL assinada → PUT direto → validação → `asset_id` na mensagem.

```bash
make lab7      # provedor de push FORA DO AR
```

### 7a. Push fora do ar (slide 18)

Aba **Grupo e push**. Mande mensagens do Rafa e da Bia no grupo.

- O chat aceita tudo (ACKs normais). O celular da Nina continua vazio. *Push · fila* cresce; *Push por resultado* mostra `retry`.
- `make push-up`: a fila drena com backoff e os avisos chegam.
- **Abrir o app** da Nina: o conteúdo vem do histórico, e a posição de leitura dela avança.

### 7b. Aviso duplicado

`PUSH_DUP_RATE=1` no `.env`, `make apply`, mande uma mensagem. O celular da Nina mostra o mesmo aviso duas vezes (*aviso duplicado*); a conversa tem uma mensagem.

### 7c. Mídia por referência (slide 17)

Aba **Chat 1:1**, 📷 no celular do Rafa. Estados: *pedindo upload* → *enviando bytes* → *anexando (processando)* → mensagem com `asset_id`. A foto aparece na Lia depois de ela pedir acesso.

```bash
# quem não está na conversa não recebe a URL
curl -s -H 'X-User: bia' localhost:8080/api/assets/<asset_id>/access     # 403
# mandar o asset antes de ficar pronto
curl -s -XPOST -H 'X-User: rafa' -d '{"client_message_id":"x1","asset_id":"<id>"}' localhost:8080/api/conversations/1/messages   # 409
```

Envie um arquivo que não é imagem renomeado para `.png`: o serviço olha os bytes e rejeita.

**Perguntas**

- Grupo de 20 pessoas: quantas escritas de conteúdo, quantas entregas, quantos avisos?
- Recibo por mensagem e por membro, ou uma posição de leitura por membro?
- Enquanto a foto processa, o que o app pode mostrar que ele consegue comprovar?

---

## Caso A — "O feed abre rápido, mas o post da Lia demora a aparecer"

```bash
make caso-a
```

Publique como `lia` e abra o feed do `rafa` algumas vezes. Não leia `labs/caso-a.env` ainda.

1. **Hipótese:** onde está o atraso — no GET ou na materialização?
2. **Experimento:** que painel separa as duas coisas?
3. **Evidência:** o número que confirma.
4. **Correção:** o que você mudaria, e o que isso custa?

## Caso B — "Às vezes o feed pula um post de perfil grande"

```bash
make caso-b
```

Role o feed do `rafa` por várias páginas, algumas vezes. Compare com o feed do `fa42`. Mesmas quatro etapas. A pista está no slide 09.
