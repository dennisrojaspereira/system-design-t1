# Roteiro — Aula 02: Plataforma de cursos e vídeo sob demanda

**Quando:** 02/12, 19h–21h · **Setor:** educação e mídia
**Tópicos:** requisitos · estimativas · APIs · síncrono × assíncrono · como o player escolhe a qualidade · como o ffmpeg gera o HLS · escalar workers pela fila · CDN · bucket S3 e MinIO

O fio da aula é uma pergunta que se repete: **quem fica esperando?** Primeiro o aluno (síncrono, segundos); depois a professora (assíncrono, minutos); por fim o mundo inteiro (CDN e bucket).

Para não gastar tempo de aula esperando, cada demonstração tem três formas, da mais rápida para a mais real:

| Forma | Onde | Quando usar |
|---|---|---|
| **Clipe** | nos slides (toca sozinho) e em `videos/` | padrão da aula: zero espera |
| **Simulador** | `http://localhost:8090/simulador.html` ou o link publicado | a turma mexe, com o tempo acelerado |
| **Lab de verdade** | `http://localhost:8090` | quando o efeito é rápido (ABR) ou para casa |

## Ordem da aula

| # | Bloco | Slides | Min | Pergunta que o bloco responde |
|---|---|---|---|---|
| 1 | Requisitos | 1 | 4 | O que vamos construir, o que a plataforma precisa garantir e o que fica de fora? |
| 2 | Estimativas | 2–5 | 12 | Quanta banda, quantos pedidos, quantos workers, quanto disco, quantas escritas? |
| 3 | APIs previstas | 6–7 | 6 | Que chamadas a plataforma expõe? |
| 4 | Síncrono × assíncrono | 8–9 | 6 | Em que chamadas alguém espera, e em quais não? |
| 5 | Síncrono: assistir | 10–14 | 14 | Como o player escolhe a qualidade pela rede do aluno? |
| 6 | Assíncrono: publicar | 15–21 | 19 | Como o ffmpeg gera os arquivos HLS e o manifest, e como isso atende os requisitos? |
| — | **Pausa** | | 7 | |
| 7 | Fila e lease | 22–24 | 8 | Como o processamento tolera falhas e repetição? |
| 8 | Escalar pela fila | 25–26 | 8 | Quantos workers para esta fila? |
| 9 | Visão global | 27–33 | 21 | CDN, origin shield e o bucket (S3 e MinIO) |
| 10 | Progresso entre dispositivos | 35–36 | 5 | Qual checkpoint vence? |
| 11 | Incidente final | 38–39 | 6 | Onde olhar e como investigar? |
| 12 | Fechamento | 40 | 4 | O que levamos? |

Total: 120 min. Slides 34, 37 e 41–42 (catálogo, os três jeitos de ver o lab, custo por hora assistida e do MP4 ao streaming) ficam como apoio e perguntas.

## Objetivo

Ao final, o aluno consegue:

1. Estimar entrega, ingestão, armazenamento e escrita, **mostrando a conta**, e dizer que decisão cada número pede.
2. Classificar uma chamada como síncrona ou assíncrona e justificar pelo tempo que alguém espera.
3. Explicar que **quem escolhe a qualidade é o player**, e como o ffmpeg prepara as variantes, os segmentos e o manifest.
4. Escalar workers pelo trabalho que há na fila, e não pela intuição.
5. Desenhar a visão global: CDN, origin shield e bucket de objetos (S3, ou MinIO se for a sua infraestrutura).

## Antes da aula

- [ ] `make reset && make lab1` — a aula 1 fica `READY` em cerca de um minuto.
- [ ] `make demo` — espectadores simulados: o Grafana fica com dados em todos os painéis.
- [ ] Abas abertas: slides · laboratório (http://localhost:8090) · simulador · Grafana (http://localhost:3000, ou a porta de `GRAFANA_PORT` no `.env`; últimos 15 min) · terminal.
- [ ] Enviar aos alunos o link do simulador. Quem quiser roda `make lab1` em casa.

De outra máquina da rede, troque `localhost` pelo IP da máquina que roda o lab (`make urls` mostra).

## Linha do tempo

| Horário | Bloco | Min | Slides | Mostrar | No Grafana |
|---|---|---|---|---|---|
| 19:00 | Requisitos | 4 | 1 | — | — |
| 19:04 | Estimativas | 12 | 2, 3, 4, 5 | — | Visão geral (SLOs) |
| 19:16 | APIs previstas | 6 | 6, 7 | `curl` no playback (opcional) | API por rota |
| 19:22 | Síncrono × assíncrono | 6 | 8, 9 | — | — |
| 19:28 | Síncrono: assistir | 14 | 10, 11, 12, 13, 14 | DevTools no player · **clipe duplo** | Bitrate · Travamentos |
| 19:42 | Assíncrono: upload | 5 | 15, 16 | **clipe** · simulador *Upload* | Uploads |
| 19:47 | Assíncrono: ffmpeg e arquivos HLS | 14 | 17, 18, 19, 20, 21 | comando real num terminal | — |
| 20:01 | **Pausa** | 7 | | | |
| 20:08 | Fila e lease | 8 | 22, 23, 24 | simulador *Fila*: matar e pausar worker | Fila por estado · Tentativas |
| 20:16 | Escalar pela fila | 8 | 25, 26 | `make burst N=18` | Idade do mais antigo |
| 20:24 | Visão global: caminhos e CDN | 16 | 27, 28, 29, 30, 31, 32 | simulador *CDN* | Hit ratio · Borda × origem |
| 20:40 | Visão global: bucket S3 e MinIO | 5 | 33 | — | — |
| 20:45 | Progresso entre dispositivos | 5 | 35, 36 | simulador *Dois dispositivos* | Checkpoints (stale) |
| 20:50 | Incidente final | 6 | 38, 39 | `make caso-a` ou `caso-b` | o painel que o grupo escolher |
| 20:56 | Fechamento | 4 | 40 | — | — |

Se o tempo apertar: pule o clipe de demonstração do bloco 7 (o simulador cobre), o slide 18 (pipeline) e o caso A do incidente.

---

## 1 · Requisitos (4 min) — slide 1

A capa é o contrato da noite, em três colunas. Leia em voz alta, sem explicar: cada item volta depois com uma conta, um lab e um gráfico.

| Coluna | Itens | Onde é verificado |
|---|---|---|
| **Requisitos funcionais** | Professora envia vídeo de até 2 GB e publica | Upload (bloco 6), fila (bloco 7) |
| | Aluno busca cursos e aulas | Catálogo (slide 34) |
| | Aluno assiste, com qualidade adaptativa | Bloco 5 |
| | Retoma de onde parou, em outro aparelho | Bloco 10 |
| | Só assiste quem tem matrícula | Playback (slide 7) |
| **Requisitos não funcionais** | Primeiro quadro p95 < 2,5 s por região | Bloco 5 e CDN · Grafana: *Primeiro quadro p95* |
| | Publicação p95 < 15 min (vídeo de até 30 min) | Blocos 6 a 8 · Grafana: *Publicação p95* |
| | 10 mil alunos simultâneos (≈ 30 Gb/s) | Estimativa 1 (slide 2) |
| | Upload retomável; nada publicado pela metade | Blocos 6 e 7 |
| | Acesso ao vídeo assinado e de curta duração | CDN (bloco 9) |
| **O que não atenderemos** | Transmissão ao vivo · DRM · legendas, dublagem e transcrição · recomendação, pagamento e certificado · failover entre regiões | Ficam de fora de propósito |

- **Diga o porquê de cada limite** em uma frase: ao vivo muda a arquitetura (a lista de segmentos cresce no tempo); DRM exige licenças e players específicos; legendas e recomendação são serviços ao lado; pagamento é outro domínio; failover entre regiões entra só como aprofundamento.
- **Pergunta para a turma:** "Algum requisito aqui é, na verdade, dois?" Resposta esperada: *primeiro quadro* depende de região e de rede.
- Não há meta de disponibilidade (como 99,9%) porque o material não define nenhuma. Se perguntarem, é o próximo requisito a negociar, e ele decide se vale uma segunda origem.

## 2 · Estimativas (12 min) — slides 2 a 5

Regra do bloco: **uma linha por clique, lendo a conta em voz alta**. Cada linha usa o resultado da anterior. Não pule linhas.

**Slide 2 · Entrega (3 min)**

| Pergunta | Conta | Resultado |
|---|---|---|
| Quanta banda sai da borda? | 10.000 alunos × 3 Mb/s = 30.000 Mb/s | **30 Gb/s** |
| Quanto pesa um segmento? | 6 s × 3 Mb/s = 18 Mb ÷ 8 | **2,25 MB** |
| Quantos pedidos por segundo? | 10.000 alunos ÷ 6 s por segmento | **1.667 GET/s** |
| Quantos chegam à origem? | 1.667 × 5% de MISS (95% de hit) | **83 GET/s** |

Leitura: 30 Gb/s não sai de um servidor, pede CDN; 1.667 pedidos por segundo pedem cache. Áudio em faixa separada dobraria os pedidos.

**Slide 3 · Ingestão (4 min)**

| Pergunta | Conta | Resultado |
|---|---|---|
| Quanto entra por dia? | 100 uploads × 2 GB | **200 GB/dia** |
| Saída de uma aula de 30 min? | (1 + 2,5 + 5 Mb/s) × 1.800 s ÷ 8 | **1,9 GB** |
| Quanto as variantes somam por dia? | 100 aulas × 1,9 GB | **190 GB/dia** |
| Trabalho de encode no pico? | 60 jobs/h × 8 min por job | **480 min/h** |
| Quantos workers ocupados? | 480 min ÷ 60 min de uma hora | **8 slots** |
| Com folga? | 8 ÷ 70% de utilização | **12 slots** |

Leitura: 390 GB por dia (≈ 11,7 TB por mês) pedem bucket com ciclo de vida; o encode pede 12 workers. Medimos o encode real: 30 s de 1080p em 9,3 s (0,31× o tempo real, preset `ultrafast`, 4 CPUs); uma aula de 30 min ficaria em ~9 min, e a aula adota 8 min por job.

**Slide 4 · Progresso (2 min)**

- 10.000 alunos ÷ 30 s = **333 escritas/s**. Sem jitter, 10.000 no mesmo instante (30× a média); com jitter, 333/s planos. Com 1 milhão de alunos, 33.333/s — outro desenho.
- Medido no lab: 600 players, mediana do checkpoint 44 ms sem jitter, 1 ms com jitter.

**Slide 5 · Resumo (3 min)** — cinco números, cinco gargalos, cinco decisões:

| Número | Gargalo | Decisão |
|---|---|---|
| 30 Gb/s | banda | CDN |
| 83 GET/s | origem | cache com a chave certa |
| 12 workers | CPU de encode | fila e workers que escalam |
| 390 GB/dia | armazenamento | bucket S3 com ciclo de vida |
| 333/s | escrita no banco | jitter e escrita condicional |

Pergunta: "Se o pico de uploads vier todo em cinco minutos, qual número muda primeiro?" Os 12 workers.

## 3 · APIs previstas (6 min) — slides 6 e 7

- **Publicar (slide 6):** `POST /uploads`, `POST /uploads/{id}/parts`, `PUT <URL assinada>` direto no bucket, `POST /uploads/{id}/complete`, `GET /courses/{id}` para o status. O PUT não passa pela API.
- **Assistir (slide 7):** `GET /courses?q=`, `POST /lessons/{id}/playback` (devolve o manifest e um cookie de acesso assinado), `GET` de playlists e segmentos na CDN, `PUT /lessons/{id}/progress`.
- Ponto central: o `POST /complete` é síncrono, **mas deixa um job na fila**. É a fronteira entre os dois mundos, e é a deixa para o bloco 4.
- No laboratório as rotas ficam sob `/api`.

## 4 · Síncrono × assíncrono (6 min) — slides 8 e 9

- **Slide 8 (a conta do filme):** em vez de uma aula, chega um filme de 4 horas. Síncrono: a conexão fica aberta por 64 min (240 × 8 ÷ 30); uma queda no minuto 63 recomeça do zero. Assíncrono: `202` em menos de 1 s e um job na fila. Máquina ligada: síncrono dimensiona pelo pico (3,6 jobs/min × 8 min = 29 slots); com fila basta a média (12). Pergunta do slide: onde o produto aceita "recebi, aviso quando ficar pronto"?
- **Slide 9 (as nossas APIs):** dois relógios na mesma plataforma. *Assistir* tem orçamento de **2,5 s** (playback + manifest + primeiro segmento). *Publicar* tem **15 min**: 6 de fila + 8 de encode + 1 de validação. Regra prática: se a conta passa de ~1 s, não segure a conexão.

## 5 · Síncrono: como o player escolhe a qualidade (14 min) — slides 10 a 14

**Slide 10 · HLS (3 min).** Master, media playlist, init e segmentos de 6 s; ladder de 480p / 720p / 1080p. "No primeiro GET o aluno recebe texto, não vídeo."

**Slide 11 · Stream é só uma sequência de GETs (3 min).** Não existe servidor de streaming: `master.m3u8` → `index.m3u8` → `init` → `seg_000`. O player puxa; com ~12 s de buffer à frente ele espera. Cada segmento é um arquivo imutável, igual para todos: por isso o cache serve. **Mostrar:** DevTools, filtro `.m3u8` e `.m4s`.

**Slide 12 · O downscale não acontece na hora (4 min).** É a confusão mais comum: ninguém reduz o vídeo enquanto o aluno assiste. As três versões já existem; o servidor não faz nada. O player (1) mede bits ÷ tempo de cada segmento, (2) escolhe a maior variante com bitrate até 80% da banda estimada, (3) abandona um segmento que demora e pede o mesmo trecho mais leve. O gráfico é do modelo do simulador: a rede cai de 8 para 2 Mb/s aos 30 s, o segmento de 30 Mb é abandonado e o player passa a pedir 480p, com buffer mínimo de 2,9 s e sem travar. A regra de 80% é a do simulador; o hls.js usa a sua, parecida.

**Slide 13 · A conta (2 min).** Preso em 1080p: 30 Mb ÷ 2 Mb/s = **15 s** para 6 s de vídeo. Com ABR em 480p: 6 Mb ÷ 2 Mb/s = **3 s**. Com 8 s de buffer, faltam ≈ 7 s antes de o segmento chegar. Jogo das oito fichas (quadro 10): entregue oito fichas de buffer e faça a turma "travar".

**Slide 14 · Clipe (2 min).** Os dois players lado a lado, acelerados 2×. Ao vivo, é rápido: play, **2 Mb/s**, depois **travar em 1080p**. No Grafana: *Bitrate em reprodução*, *Travamentos*.

## 6 · Assíncrono: como o ffmpeg gera os arquivos (19 min) — slides 15 a 21

**Slides 15 e 16 · Upload (5 min).** Contrato em três chamadas; 2 GiB ÷ 16 MiB = 128 PUTs. Clipe: cai em 60%, retoma, repete o complete. Aparecem 9 partes gravadas, não 8: o storage é a fonte da verdade. Simulador → *Upload*.

**Slide 17 · O comando (4 min).** Um comando lê o original uma vez e escreve as três variantes já cortadas: `split` + `scale`, `libx264` com `-g 60 -sc_threshold 0`, bitrate fixo por variante (900 k, 2,4 M, 4,9 M), `-f hls -hls_time 6`. Medido com este comando: 30 s de 1080p (19,8 MB) viram 5 segmentos × 3 variantes, 32,7 MB, em 9,3 s.

**Slide 18 · Do original aos segmentos (2 min).** O mesmo quadro em escala real nas três resoluções: 720p tem 44% dos pixels do 1080p; 480p, 20%.

**Slide 19 · Por que todo corte cai no mesmo segundo (3 min).** O player só troca na emenda de um segmento. GOP de 60 a 30 fps = quadro-chave a cada 2 s; 6 s = 3 GOPs. Sem `-sc_threshold 0`, um corte de cena desalinharia as variantes (responde o quadro 09).

**Slide 20 · Os arquivos HLS e o manifest (3 min).** Saída real: a árvore `a42/t1/…`, o `master.m3u8` com `BANDWIDTH` e `RESOLUTION` por variante e a media playlist (`EXT-X-MAP`, `EXTINF`, `ENDLIST`). Os cabeçalhos se chamam `init_0.mp4`, `init_1.mp4` e `init_2.mp4`.

**Slide 21 · Os requisitos no pipeline (2 min).** Cada requisito da capa vira uma decisão: qualidade adaptativa → três variantes; primeiro quadro < 2,5 s → segmentos de 6 s e início na variante leve (0,8 MB); troca sem salto → GOP de 60; publicação < 15 min → encode rápido em workers que escalam; nada pela metade → prefixo da tentativa, validação e `READY` numa transação; 2 GB retomável → o worker lê do bucket.

**Ao vivo, se a turma pedir:** rode o comando do slide numa pasta qualquer e abra `master.m3u8`.

## Pausa (7 min)

## 7 · Fila e lease (8 min) — slides 22 a 24

- **Slide 22:** três mecanismos, um por clique: chave idempotente `(assetId, sourceVersion, profileVersion)`, lease, publicação condicional (`UPDATE … WHERE attempt_id = $2`). Estados: `UPLOADING → QUEUED → PROCESSING → READY`, ou `FAILED` depois de N tentativas.
- **Slide 23 (backpressure):** 1,5 job/min de capacidade contra 3,6 na rajada; orçamento de fila de 6 min.
- **Mostrar:** simulador → *Fila* → Rajada → **Matar worker** → **Pausar worker (zumbi)**. Em dez segundos: a lease vence, a tentativa 2 assume, e o zumbi é "recusado, attempt_id não confere". No lab (para casa): `make kill-worker` e `make pause-worker`.

## 8 · Escalar pela fila (8 min) — slides 25 e 26

Três contas, uma por clique (slide 25):

1. **Quantos slots:** pendentes × 9 min ÷ 15 min. Rajada de 18: 18 × 9 ÷ 15 = 10,8; com 10% de folga, **12**. (9 min = 8 de encode + 1 de validação.)
2. **Quanto vai esperar:** jobs na fila × 9 ÷ slots. Com 6 na fila e 12 slots: 4,5 min, dentro do orçamento de 6 min.
3. **A política:** espera até 2 min, manter; de 2 a 6, somar o que a conta pede; acima de 6, ir ao teto e alertar; fila vazia há 10 min, reduzir devagar (para não oscilar).

Conte **trabalho**, não itens: 100 jobs de 1 min não são 3 jobs de 60 min. Proteções: teto de workers por conta, retry com backoff, DLQ.

**Slide 26 (simulação):** a mesma rajada de 18 jobs com 6 e com 12 workers. Com 6, o pior job leva 23,5 min (estoura o SLO); com 12, 14,5 min. Com 11, 14,8 min: a fórmula (10,8) é o mínimo e os 12 dão uma folga de 10%. É simulação, não medição. No lab: `make burst N=18` levou 62 s com 2 workers e 39 s com 4 (o ganho é menor que o dobro porque tudo disputa as mesmas CPUs).

## 9 · Visão global (21 min) — slides 27 a 33

**Slides 27 e 28 · Caminhos (4 min).** Três faixas: aplicação (chamadas pequenas), ingestão e reprodução (bytes de vídeo, em azul). Pergunta: "Qual dos dois arquivos pesados precisa passar pela API?" Nenhum. **Mostrar:** aba **Arquitetura** → C2 → **▶ ver evoluir**.

**Slide 29 · Visão global (4 min).** Alunos de cada continente falam com o ponto de presença mais próximo (cache + cookie assinado). Num MISS, a borda pergunta ao **origin shield**, que junta os pedidos de vários pontos de presença; só ele chega ao bucket. A réplica do bucket é opcional e assíncrona: pode ter o master e ainda não ter um segmento, então verifique o pacote inteiro antes de prometer failover. API e Postgres ficam numa região: o aluno os chama uma vez por play.

**Slides 30 a 32 · CDN (8 min).** "Autorize pelo cookie, identifique pelo caminho." A versão está no caminho; o token fica fora da chave. Medida (slide 31): chave = caminho → 17 idas à origem para 900 segmentos; chave = caminho + cookie → 0% de hit. Clipe (slide 32): frio ~5 s, quente ~0,2 s. Simulador → *CDN*: iniciar a carga, trocar a chave e ver o hit ratio despencar. Se der tempo: **Derrubar a origem** com cache quente e depois frio.

**Slide 33 · O bucket: S3 e MinIO (5 min).**

- Dois buckets: `raw` (privado, originais, ciclo de vida apaga uploads abandonados) e `vod` (pacotes HLS versionados, origem da CDN).
- **S3:** serviço gerenciado, durabilidade de 11 noves, replicação e versionamento prontos, cobrança por GB, pedido e saída.
- **MinIO:** software aberto com API compatível com S3, que você roda e opera; útil em ambiente local, on-premises e quando os dados não podem sair. A durabilidade depende do seu hardware e do erasure coding.
- O código do worker e da API fala S3: trocar de um para o outro é configuração (`S3_ENDPOINT`). **No laboratório** o storage é um gateway S3 (Versity) sobre um diretório, com a mesma API; o lab **não foi testado com MinIO** (a imagem não estava acessível no ambiente de construção).

## 10 · Progresso entre dispositivos (5 min) — slides 35 e 36

- Contrato e SQL condicional (`generation` + `seq`). A regra compara sequência, não posição: por isso o seek para trás funciona.
- Clipe, ou simulador → *Dois dispositivos*: alterne "última escrita vence" e "escrita condicional" e repita os mesmos três cliques (celular 11:00, notebook volta para 4:20, celular reenvia o antigo).

## 11 · Incidente final (6 min) — slides 38 e 39

- Slide 38: onde olhar no Grafana. Slide 39: o roteiro de investigação (sintoma → hipótese → experimento → decisão).
- Grupos: `make caso-a` ("demora a começar") e `make caso-b` ("começa rápido e depois trava": dê play e, dez segundos depois, baixe a rede para 2 Mb/s). Gabarito no fim do [LABS.md](LABS.md).

## 12 · Fechamento (4 min) — slide 40

- Uma frase por grupo: "mudamos X por causa de Y e verificamos medindo Z."
- Os três aprendizados: separe controle de dados; assíncrono exige idempotência; cache é identidade.

---

## Apoio e perguntas

| Tema | Slide | Apoio |
|---|---|---|
| Catálogo, busca e publicação atômica | 34 | lab: buscar `índices` |
| Os três jeitos de ver o lab | 37 | — |
| Quanto custa uma hora assistida | 41 | 1,35 GB/h; 135 TB por 100 mil horas; painel *Tráfego: borda × origem* |
| Do MP4 ao streaming adaptativo | 42 | aba Arquitetura, estágios 1 a 5 |
| Versionamento e rollback | — | Lab 6: `make lab6` |

## O que não está nesta versão

Autenticação (IdP, login) e autorização como policy (OPA) saíram dos slides e do roteiro. O laboratório ainda tem os dois, **opcionais e fora da aula**: `make idp` sobe um Keycloak, e a regra do play está em `policy/playback.rego`. Atenção: o laboratório continua abrindo numa tela de login simulada. Para a aula, clique em **ana** e siga; não explique a tela.

## Referências

- RFC 8216 — HTTP Live Streaming.
- Documentação do ffmpeg — formato `hls` e o filtro `scale`; x264, `-g` e `-sc_threshold`.
- Amazon S3 — multipart upload, URLs pré-assinadas, ciclo de vida. MinIO — compatibilidade com a API S3.
- Amazon CloudFront — cookies assinados e origin shield.
- PostgreSQL — full text search; `SELECT … FOR UPDATE SKIP LOCKED`.
