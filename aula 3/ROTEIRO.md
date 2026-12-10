# Roteiro — Aula 03: Rede social com feed, chat e notificações

**Quando:** 19h–21h · **Setor:** redes sociais e mensageria
**Tópicos:** escala alvo × carga inicial · modelo de dados e índices · paginação por cursor · fan-out on read e on write · outbox e idempotência · post viral · feed híbrido e merge · WebSocket, sessão e presença · ACK, ordem e reconexão · PostgreSQL × Cassandra · CAP e PACELC · grupos · mídia por referência · push

O fio da aula é uma história só:

> **Lia publica a foto da trilha e Rafa abre o feed. Para testar o desenho, a turma imagina um perfil com 10 milhões de seguidores. Depois Rafa chama Lia no chat. Lia perde a conexão, recupera a mensagem que faltava e recebe uma foto enviada por Rafa.**

A pergunta que se repete: **o que pode atrasar, e o que não pode se perder?** O post pode chegar em 10 s; a mensagem aceita não pode sumir; o push pode falhar.

Material de apoio:

| O quê | Onde |
|---|---|
| Quadro da aula (slides 01–19 e aprofundamentos) | [Excalidraw · System Design - Aula 3](https://app.excalidraw.com/l/4asILku8pYe/3mfmetwT7pe) |
| Roteiro de apresentação (fala, pergunta, transição) | [Google Docs · Aula 03](https://docs.google.com/document/d/1jk4Yl1fFkmWnRd9dOmBxc-57Vh0pr9h08vCTvDsGLbY/edit) |
| Laboratório | http://localhost:8090 · [LABS.md](LABS.md) |
| Grafana | http://localhost:3000 (ou a porta de `GRAFANA_PORT` em `local.env`) · dashboard **Rede social — Aula 03** |

**Como andar no quadro.** Siga a coluna principal de cima para baixo. Depois do 01, passe pelo guia 01A–01C e volte ao 02. Nos slides **07** e **15**, ouça duas respostas antes de descer até a resolução. O 06A vem logo depois do 06. Os aprofundamentos 14A a 14D vêm em sequência depois do 14; depois do 14D, volte ao 15.

## Ordem da aula

| Horário | Bloco | Slides | Min | Mostrar no lab | No Grafana |
|---|---|---|---|---|---|
| 19:00 | Produto e guia técnico | 01, 01A–01C | 5 | — | — |
| 19:05 | Escala alvo | 02 | 6 | — | *Feed · p95 do GET* (a meta) |
| 19:11 | Modelo de dados | 03 | 8 | `make lab1` já no ar | — |
| 19:19 | API e cursor | 04 | 6 | aba **Feed** → *OFFSET × cursor* | — |
| 19:25 | Feed V1: pull | 05 | 5 | **Abrir o feed** como `rafa` (500 autores) | *Autores consultados por página* |
| 19:30 | Feed V2: fila e workers | 06 (06A opcional) | 6 | `make lab2`: o worker cai depois do lote | *Outbox e stream* · *Feed Store · escritas/s* |
| 19:36 | O post viral · **exercício** | 07 | 8 | `make lab3` · **⚡ Post viral** | *Post visível* · *Feed Store · escritas/s* |
| 19:44 | Feed V3: escrita híbrida | 08 | 6 | `make lab4` · **⚡ Post viral** (0 escritas) | *Posts processados* (skip) |
| 19:50 | Feed V3: merge | 09 | 5 | feed como `rafa`: selos `timeline`, `celeb`, `ambas` | *V3 · merge* |
| 19:55 | Arquitetura do feed | 10 | 5 | `make caso-a` (opcional) | as duas linhas: GET × visível |
| 20:00 | **Pausa** | | 5 | `make lab5` durante a pausa | |
| 20:05 | Chat: promessa e custo | 11 | 5 | — | *Envios e entregas* |
| 20:10 | HTTP, SSE, WebSocket | 12 | 5 | aba **Chat 1:1** · DevTools → WS | *Conexões WebSocket* |
| 20:15 | Sessão, presença, relay | 13 | 5 | aba **Painel** · `make kill-gateway-b` | *ACKs perdidos e recuperações* |
| 20:20 | PostgreSQL e Cassandra | 14 (14A–14D opcionais) | 7 | `db/01-schema.sql` (tabela `messages`) | *Chat · p95 até o ACK* |
| 20:27 | Reconexão: cadê a 42? · **exercício** | 15 | 9 | `make lab6` · **▶ cenário**, com e sem "ingênuo" | — |
| 20:36 | Grupos | 16 | 4 | `make lab7` · aba **Grupo e push** | *Envios e entregas* (live × offline) |
| 20:40 | Mídia | 17 | 4 | 📷 no Chat 1:1 | *Anexos* |
| 20:44 | Push | 18 | 3 | `make push-up` (o lab 7 começa com o provedor fora) | *Push por resultado* |
| 20:47 | Arquitetura final | 19 | 6 | — | a fileira *As três promessas* |
| 20:53 | Perguntas | | 7 | | |

São os blocos do documento de apresentação (19h–19h25 produto, escala, dados e API; 19h25–20h feed; pausa; 20h05–20h47 chat e notificações; 20h47–20h53 arquitetura final; 20h53–21h perguntas) com os labs encaixados. Os aprofundamentos 06A e 14A–14D não cabem no tempo base: entram no lugar das perguntas ou de um lab. **Se o tempo apertar**, preserve os exercícios do 07 e do 15; use 06A e 14A como aprofundamentos de ~3 min; reserve 8 a 10 min para 14B–14D só quando quiser aprofundar bancos, CAP e PACELC (na versão curta, 14B e as perguntas do 14D numa passagem rápida). Os labs ao vivo que mais rendem por minuto são o **lab 3** (a barra do fan-out andando) e o **lab 6** (a 42 que some).

## Objetivo

Ao final, o aluno consegue:

1. Estimar leituras/s, publicações/s e mensagens/s **mostrando a conta**, e separar requisições/s de itens/s e envios/s de entregas/s.
2. Modelar `follows` nos dois sentidos e paginar por cursor `(created_at, id)`, explicando por que OFFSET quebra.
3. Escolher entre fan-out on read, on write e híbrido pelo orçamento de escrita e pela meta de frescor, não por um número mágico de seguidores.
4. Garantir que retry não duplica: outbox no mesmo commit, `UNIQUE(user_id, post_id)`, `client_message_id`, `message_id`.
5. Desenhar o chat: gateway com sessões e TTL, ACK depois de gravar, sequência por conversa, recuperação de lacuna por HTTP.
6. Explicar por que push avisa e o histórico entrega.

## Antes da aula

- [ ] `make reset && make lab1` — a primeira subida cria 300 mil fãs da estrela e 10 mil posts (cerca de 30 s).
- [ ] `make demo` — tráfego simulado: o Grafana fica com dados em todos os painéis.
- [ ] Abas abertas: Excalidraw · laboratório (http://localhost:8090) · Grafana (últimos 15 min) · terminal na pasta `aula 3`.
- [ ] No laboratório, aba **Chat 1:1**: os dois celulares precisam estar verdes (Rafa no gateway A, Lia no B).

De outra máquina da rede, troque `localhost` pelo IP de quem roda o lab.

---

## 01 · Lia publicou. Rafa vai ver? (4 min)

- Abra com a Lia postando a foto da trilha e o Rafa abrindo o app no metrô.
- **Combine o escopo da V1:** publicar, seguir e deixar de seguir, ler o feed por recência, de quem o Rafa segue. **Sem ranking, sem recomendação.** Comece com um backend modular + PostgreSQL; mídia vai para object storage. Chat 1:1 e push entram depois.
- **Pergunte:** "Se a foto aparecer 10 segundos depois, o produto quebrou? E se for uma mensagem de chat?" A resposta da turma separa as duas promessas da noite.

## 01A–01C · Guia técnico (3 min no total)

Dê nome às peças antes de usá-las:

| Guia | Termos | Volta em |
|---|---|---|
| 01A · Feed | **fan-out** (o mesmo conteúdo para vários destinos), **ranking** (a ordem entre candidatos; a V1 é cronológica), **conteúdo viral** (amplifica escrita e concentra leitura) | 05–09 |
| 01B · Tempo real | **WebSocket** (mão dupla app ↔ gateway; HTTP para histórico), **presença** (estimativa: usuário + dispositivo → gateway, renovada por heartbeat), **entrega** (aceita · entregue · lida) | 12, 13, 15, 16 |
| 01C · Recuperação | **ordenação** (sequência por conversa: viu a 41, chegou a 43, segura a 43 e busca a 42), **push** (evento → fila → worker → APNs/FCM; o histórico entrega) | 14A, 15, 18 |

## 02 · Quanto tráfego o feed precisa aguentar? (7 min)

**Faça a conta no quadro, uma linha por vez:**

| Pergunta | Conta | Resultado |
|---|---|---|
| Leituras por dia | 1 bi DAU × 20 aberturas | **20 bi/dia** |
| Leituras por segundo | 20 bi ÷ 86.400 | **≈ 231 mil/s** em média |
| No pico (3×) | 231 mil × 3 | **≈ 694 mil req/s** |
| Publicações | 100 mi/dia ÷ 86.400 | **≈ 1.157 posts/s** (≈ 3.472 no pico) |
| Proporção | 20 bi ÷ 100 mi | **200 leituras : 1 publicação** |
| Itens entregues | 694 mil × 20 posts/página | **≈ 14 mi itens/s** — na resposta, **não** queries/s |

- Duas metas de projeto, como hipóteses: **p95 do GET ≤ 300 ms** e **post visível em ≤ 10 s**. Um GET rápido ainda pode devolver um feed desatualizado: são duas linhas diferentes no Grafana.
- **Pergunta:** "1 bi são ativos diários ou cadastrados?" A estimativa muda inteira.
- Um bilhão é premissa de escala, não o tamanho da V1. Num MVP real, meça antes de adotar a arquitetura final.

## 03 · O modelo de dados da V1 (8 min)

Mostre `db/01-schema.sql`: `users`, `posts`, `follows`.

- `follows(follower_id, followee_id)`: Rafa segue Lia ⇒ `(follower=Rafa, followee=Lia)`. Trocar a direção troca toda a lista de destinatários.
- **PK `(follower_id, followee_id)`**: quem o Rafa segue? (montar o feed). **Índice inverso `(followee_id, follower_id)`**: quem segue a Lia? (distribuir o post).
- Em `posts`, o índice `(author_id, created_at DESC, id DESC)` está na mesma ordem do cursor.
- **Pergunta:** "Para montar o feed do Rafa, qual direção vocês consultam? E para distribuir o post da Lia?"

## 04 · API e paginação por cursor (6 min) — lab: aba Feed

`GET /feed?limit=2&cursor=…` com `WHERE (created_at, id) < (:ts, :id) ORDER BY created_at DESC, id DESC`. Busque `limit + 1` para saber se há outra página. O cursor é opaco para o app.

**No lab**, card *OFFSET × cursor, lado a lado*: **1. Página 1** → **2. Lia publica** → **3. Página 2 dos dois jeitos**. O OFFSET devolve de novo o último item da página 1, em vermelho; o cursor continua abaixo dele. É exatamente o 105/104/106 do quadro, com os IDs do lab.

- **Pergunta:** "Se dois posts têm o mesmo timestamp, o que acontece se o cursor guardar só a data?" (O `id` desempata.)

## 05 · Feed V1: montar na leitura (5 min) — lab 1

A publicação grava um post e acabou. Cada `GET /feed` junta os posts de todos os autores seguidos (a consulta do quadro está em `app/feed.go`, `pullPage`).

- **No lab**, abra o feed como `rafa`: ele segue **500 autores**. Mostre `make load SCRIPT=feed VUS=20 DURATION=30s READER=rafa` e o painel *Autores consultados por página* (500 em toda abertura).
- **Pergunta:** "Se o Rafa abrir o feed cinco vezes sem post novo, o que fizemos cinco vezes?"
- Transição: "Lemos 200 vezes mais do que publicamos. Dá para mover trabalho para a escrita?"

## 06 · Feed V2: fila e workers (6 min) — lab 2

Post + outbox **no mesmo commit** → publicador → stream (Kafka no quadro; Redis Streams no lab) → workers → `feed_items` (referências, não cópias). O aceite da publicação não espera a distribuição.

- **No lab** (`make lab2`, `FAULT=crash_after_write`): **⚡ Post viral**. O worker grava o primeiro lote e cai antes do ACK. Cerca de 10 s depois, outro worker reivindica o evento e **repete o lote**: o painel *Feed Store · escritas/s* mostra 1.000 "já existiam" e nenhuma linha duplicada.
- **Pergunta:** "O worker gravou e caiu antes de confirmar. A mensagem reaparece. Como gravar de novo sem duplicar?" → `UNIQUE (user_id, post_id)`.

### 06A · Outbox e retries (opcional, ~3 min)

- `BEGIN; INSERT post; INSERT outbox; COMMIT;` — ou os dois existem, ou nenhum.
- Publicador cai depois de enviar e antes de marcar `sent_at` → o evento sai de novo. Worker cai antes de confirmar → repete o lote. Os dois casos pedem consumidor idempotente.
- **No lab:** `make publisher-pause`, publique como `lia`, veja *idade da outbox* subir; `make publisher-resume`. Observe idade da outbox, idade da fila e tempo até visível.

## 07 · Quando a V2 estoura: o post viral (8 min) — lab 3 · exercício

Mostre só as premissas: **10 milhões de seguidores · 100 mil escritas/s disponíveis · meta de 10 s.** Pergunte quantas escritas cabem no prazo e ouça **duas respostas** antes de descer à resolução.

**Resolução:** 100 mil/s × 10 s = **1 milhão** de escritas no prazo. 10 mi ÷ 100 mil/s = **≥ 100 s** para todos, sem contar outros eventos e retries. O limite está no Feed Store, e o tempo de fila entra na meta.

**No lab** (`make lab3`): a mesma razão, em escala de notebook — **300 mil seguidores, 20 mil escritas/s, meta de 10 s ⇒ ≥ 15 s.** Clique em **⚡ Post viral** e deixe a barra andar: o tempo fica vermelho ao passar de 10 s e termina perto de 15 s.

- "Se o Feed Store saturar, o que acontece ao adicionar workers?" Troque `WORKERS=4` no `.env`, `make apply`, e dispare **dois** virais: cada um fica com metade da vazão. A capacidade é do storage, não do worker.
- Diferencie o **evento** no stream (1) das **escritas potenciais** na timeline (300 mil).

## 08 · Feed V3: escrita híbrida (6 min) — lab 4

Autor comum → push (o worker distribui). Autor gigante → pull (entra no feed na leitura). O dado original é o mesmo; muda **quando** se paga a distribuição.

- **No lab** (`make lab4`): **⚡ Post viral** de novo. A linha do fan-out mostra *pull na leitura* e **0 escritas**. Publique como `lia`: push normal.
- O corte (`CELEB_THRESHOLD=10000`) é um número de laboratório. Na discussão, use **seguidores ativos, taxa de postagem, orçamento de escrita e meta de frescor**, não só fama.
- **Pergunta:** "Um perfil tem muitos seguidores, mas poucos abrem o app hoje. Vale escrever para todos?"

## 09 · Feed V3: leitura híbrida e merge (5 min) — lab 4

Timeline pronta + posts recentes dos perfis gigantes, intercalados pela mesma ordem `(created_at, post_id)`, **dedup por `post_id`**, cursor calculado sobre o que foi entregue.

- **No lab**, abra o feed como `rafa`: selos `timeline` e `celeb`. Posts da estrela publicados no lab 3 já estavam materializados: aparecem com o selo **`ambas`** (o 107 do quadro, que vem das duas fontes e é mostrado uma vez).
- **Falha parcial:** `POST_STORE_FAIL_RATE=0.5` no `.env`, `make apply`. Com `PARTIAL_POLICY=retry`, a API responde 503 e pede **retry com o mesmo cursor**. Com `advance`, devolve só a timeline e o cursor anda: o post do perfil gigante (o 110) fica para trás. É o **caso B**.
- **Pergunta:** "Se a consulta dos perfis grandes ficar lenta, o que podemos degradar? O que o cursor não pode fingir que entregou?"

## 10 · Arquitetura final do feed (5 min)

Percorra o diagrama duas vezes: a partir de `POST /posts` (Post Store + outbox → stream → fan-out → Feed Store) e a partir de `GET /feed` (timeline + perfis gigantes → merge + cursor). Post Store e Follow Store são papéis lógicos: no MVP dividem o mesmo banco (no lab, literalmente).

- **Pergunta:** "Se o GET continua rápido mas os posts demoram a aparecer, onde vocês investigam primeiro?" → atraso de materialização: idade da fila e *Post visível*.
- **Caso A (opcional):** `make caso-a` sobe com dois virais na frente da fila. Publique como `lia` e abra o feed do `rafa`: GET em milissegundos, post atrasado. A turma acha a causa pelo Grafana.

Transição para a pausa: "O post chegou ao Rafa. Agora ele quer responder à Lia em particular. No chat, a promessa muda."

---

## 11 · Chat: o que prometemos e quanto custa (5 min)

- **Promessa:** mensagem aceita está persistida. Presença e "digitando" podem expirar.
- **Conta:** 50 mi DAU × 30 mensagens = **1,5 bi/dia** ÷ 86.400 ≈ **17,4 mil envios/s**; pico 3× ≈ **52 mil/s**.
- **Mensagens/s ≠ sockets simultâneos ≠ entregas/s.** Sockets: usuários simultâneos × dispositivos. Grupos multiplicam entregas: 1 mensagem para 20 pessoas = 1 escrita de conteúdo, até 20 entregas.
- **Pergunta:** "O que você promete: persistir a mensagem ou garantir que a Lia já leu?"

## 12 · HTTP, SSE e WebSocket (5 min) — lab 5

Polling (pergunta de novo e de novo) · SSE (servidor → app numa stream; envio num POST separado) · WebSocket (mão dupla na mesma conexão). **WebSocket para a conversa ao vivo; HTTP para histórico e lacunas.**

- Contrato: `WS send_message {conversation_id, client_message_id, text | asset_id}` → `ack {message_id, seq}`; `message_created` para os outros; `GET /conversations/{id}/messages?after=41` recupera.
- **No lab**, DevTools → Rede → WS no gateway: veja `send_message`, `ack`, `message_created`, `delivered`, `read`, `ping`.
- **Pergunta:** "Se o socket desconectar, onde está o histórico? Trocar de transporte muda isso?"

## 13 · Sessão, presença e relay entre gateways (5 min) — lab 5

Rafa no gateway A, Lia no B. Gateway A valida a sessão → Messaging confere a participação e **grava antes do ACK** → relay consulta o diretório de sessões e entrega no B.

- **No lab** (`DROP_ACK_RATE=0.33`): um em cada três ACKs "se perde" depois da gravação. O app do Rafa reenvia em 3 s com o **mesmo** `client_message_id` e recebe *retry reconhecido: mesma mensagem*. Marque "reenvio com client_message_id novo (errado)" e mande de novo: aparecem duplicadas na Lia.
- **Tiques:** ✓ aceita (ACK) · ✓✓ entregue (o app da Lia confirmou) · ✓✓ lida. Três estados, três momentos.
- **Gateway morre:** `make kill-gateway-b`. Aba **Painel**: a sessão `lia|b` continua no diretório até o TTL (30 s) — presença é estimativa. O app da Lia reconecta pelo gateway A e recupera pelo histórico o que foi enviado nesse meio-tempo. `make apply` traz o B de volta.
- **Pergunta:** "Se o gateway B reiniciar logo depois do ACK, o que pode falhar e o que precisa continuar correto?"

## 14 · PostgreSQL no MVP, Cassandra como opção de escala (7 min)

Comece pela consulta: **as mensagens recentes de uma conversa, paginadas para trás.** PostgreSQL atende o MVP com `(conversation_id, seq DESC)`. Cassandra é opção para esse caminho quando volume e operação justificarem: `PRIMARY KEY ((conversation_id, bucket), seq)`, `CLUSTERING ORDER BY (seq DESC)`, cursor com bucket + seq, visita o bucket anterior ao esgotar. Conversas e membros continuam no relacional. **A sequência é contrato do serviço**, não propriedade do Cassandra.

- **Pergunta:** "Uma sala publica 100 mensagens/s. Passar de bucket diário para horário reduz o tamanho da partição. Reduz os 100 writes/s na partição ativa?" Não: sala quente pede outra decisão.

### 14A · Sequência e idempotência (opcional, ~3 min)

O lab implementa exatamente isso em `app/chat.go`, `persist`: `SELECT next_seq … FOR UPDATE` (trava o contador) → procura o `client_message_id` (reenvio devolve o resultado gravado) → só então atribui `seq` → mensagem + outbox no mesmo commit → ACK depois do commit. Invariantes: `UNIQUE(conversation_id, sender_id, client_message_id)` e `UNIQUE(conversation_id, seq)`. Custo: serializa a escrita por conversa; meça a contenção em salas grandes.

### 14B · PostgreSQL × Cassandra para o histórico

A mesma consulta nos dois: `ORDER BY seq DESC LIMIT 50` pelo índice × `WHERE conversation_id = ? AND bucket = ?` pela partição. JOINs, constraints e transações de um lado; tabela modelada pela consulta, partição e consistência por operação do outro. O que justificaria mudar: p95 do histórico, taxa de escrita, distribuição entre conversas, partições quentes. O 14A é um desenho do PostgreSQL e precisa ser refeito se o histórico migrar. Referências: [Modelagem no Cassandra](https://cassandra.apache.org/doc/stable/cassandra/developing/data-modeling/intro.html) · [Replicação no PostgreSQL](https://www.postgresql.org/docs/current/high-availability.html).

### 14C · CAP durante uma partição de rede

C = linearizabilidade; A = todo nó operante responde com sucesso; P = mensagens entre partes do sistema se perdem. O servidor confirmou a 42 ao Rafa; uma réplica isolada da Lia só tem até a 41. Para preservar C, o lado isolado recusa ou adia; para preservar A, responde com o estado antigo. A escolha pode variar por operação: histórico atrasado é tolerável? E alteração de membros? Referência: [Gilbert e Lynch](https://www.comp.nus.edu.sg/~gilbert/pubs/BrewersConjecture-SigAct.pdf).

### 14D · PACELC com e sem partição

Com partição: A ou C. Sem partição (*Else*): **latência ou consistência**. PostgreSQL com réplica assíncrona: o commit pode voltar antes do replay no standby; com standby síncrono e `remote_apply`, espera. Cassandra RF 3 em um DC: `LOCAL_ONE` espera uma réplica, `LOCAL_QUORUM` espera duas; quoruns locais de escrita e leitura se sobrepõem (propriedade da configuração, não linearizabilidade geral). **Feche:** "Se a Lia abrir o histórico logo após o ACK, de onde a API precisa ler?" Referências: [Abadi · PACELC](https://www.cs.umd.edu/~abadi/papers/abadi-pacelc.pdf) · [PostgreSQL · WAL e remote_apply](https://www.postgresql.org/docs/current/runtime-config-wal.html) · [Cassandra · níveis de consistência](https://cassandra.apache.org/doc/latest/cassandra/architecture/dynamo.html).

## 15 · Reconexão: a 43 chegou, cadê a 42? (9 min) — lab 6 · exercício

Mostre o problema antes da resposta: Lia aplicou a 41, caiu; a 42 foi persistida enquanto ela estava offline; ao voltar, a 43 chega ao vivo antes de terminar a recuperação. **"Se o app salvar 43 como cursor, o que acontece com a 42?"** Ouça duas respostas.

**Resolução:** cursor 41 → a 43 fica no buffer → `GET after=41` traz a 42 (e talvez a 43) → dedup por `message_id` → aplica 42 e 43 em ordem → só então o cursor avança para 43. Reenvio do Rafa usa `client_message_id`; replay da Lia usa `message_id`.

**No lab** (`make lab6`: o histórico por HTTP demora 2 s), aba **Chat 1:1**, botão **▶ Lia viu a N, cai, Rafa manda N+1 e N+2**:

1. Sem "ingênuo": o log da Lia mostra *N+2 no buffer: falta N+1*, *histórico trouxe N+1, N+2*, *N+2 repetida: descartada pelo message_id*. A tela fica em ordem.
2. Marque **app da Lia ingênuo** e rode de novo: o app usa a última recebida como cursor e pede o histórico depois. A N+1 nunca aparece (**LACUNA**) — e o Rafa ainda vê ✓✓ lida nela, porque a posição de leitura da Lia mentiu.

- **Pergunta:** "Se o servidor persistiu e o ACK se perdeu, como o Rafa tenta de novo sem criar outra mensagem?"

## 16 · Grupos: uma mensagem, muitos destinatários (4 min) — lab 7

Rafa escreve no grupo Trilhas: valida membro, **persiste uma vez**, o relay entrega a quem está online (Lia, Bia), a Nina offline recebe push e recupera pelo histórico. Cada membro tem **a própria posição de leitura** (`members.read_seq`), não um recibo por mensagem.

- **No lab**, aba **Grupo e push**: Rafa e Bia online; Nina com o app fechado. Painel *Envios e entregas*: 1 envio, entregas `live` e `offline`.
- **Pergunta:** "Recibo individual a cada mensagem, ou até onde a pessoa leu?" Compare com o Feed V2: qual trabalho cresce com o tamanho do grupo?

## 17 · Mídia: a mensagem carrega a referência (4 min) — lab 7

Duas trilhas: **controle** (pedir upload, enviar `asset_id`, pedir acesso) e **bytes** (PUT direto no storage, download pela CDN privada). A URL assinada autoriza uma operação num objeto por tempo limitado.

- **No lab**, 📷 no celular do Rafa (Chat 1:1): *pedindo upload* → *enviando bytes* → *anexando (processando)* por 4 s → mensagem com `asset_id`. A Lia pede acesso e baixa. Tente `curl -H 'X-User: bia' localhost:8080/api/assets/<id>/access`: 403, ela não está na conversa.
- **Pergunta:** "Enquanto a foto processa: 'enviado', 'anexando' ou pendente? Que estado o app consegue comprovar?" Mandar o `asset_id` antes de READY dá 409.

## 18 · Push avisa; o histórico entrega (3 min) — lab 7

Depois de persistir: evento → fila de push → worker (preferências, dedup, retry com backoff) → APNs/FCM. Fora da rota de envio.

- **No lab**, o lab 7 começa com o provedor **fora do ar**: mande mensagens no grupo; o chat aceita tudo, o celular da Nina fica vazio e *Push · fila* cresce. `make push-up`: a fila drena com backoff e os avisos chegam. **Abrir o app** da Nina lê o histórico.
- **Duplicado:** `PUSH_DUP_RATE=1` no `.env`, `make apply`. O celular mostra o aviso duas vezes; a conversa continua com uma mensagem.
- **Pergunta:** "Se a Nina receber duas notificações para o mesmo evento, quantas mensagens aparecem na conversa?"

## 19 · Arquitetura final: o dia da Lia de ponta a ponta (6 min)

Percorra o mapa: publicação e leitura do feed, gravação e entrega do chat, push assíncrono e mídia. Feche com as **três promessas** e onde cada uma é cumprida — a primeira fileira do Grafana:

| Promessa | Onde é cumprida | No Grafana |
|---|---|---|
| Feed responde rápido | Feed Service: timeline pronta + merge | *Feed · p95 do GET* |
| Post aparece em ≤ 10 s | outbox → fila → fan-out (ou leitura, no V3) | *Post visível · p95* |
| Mensagem aceita não se perde | Messaging grava antes do ACK; histórico recupera | *Chat · p95 até o ACK* |

- **Pergunta:** "Se o volume fosse 100 vezes menor, o que vocês tirariam do desenho sem quebrar as promessas?"
- **Fechamento:** "Um bom desenho não é o que tem mais caixas. É o que deixa claro o que pode atrasar, o que não pode se perder e qual dado vai nos dizer a hora de evoluir."

## Exercícios da turma (fim do quadro)

Quatro cartões, cada um com uma decisão a registrar:

1. **Requisitos** — um post viralizou: o que precisa chegar rápido, e para quem? Feed · Chat · Push.
2. **Feed e conteúdo viral** — 10 mi de seguidores: quem precisa ver em 10 s? Premissas → MVP → fan-out → ranking.
3. **Chat em tempo real** — viu a 41, caiu, recebeu a 43: o que mostrar? WebSocket → presença → ordem → entrega.
4. **Notificações no pico** — o mesmo post disparou milhares de avisos: enviar, agrupar ou adiar? Fila → regras → retry e dedup.
