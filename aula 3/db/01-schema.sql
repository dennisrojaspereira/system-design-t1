-- Aula 03 · Rede social com feed, chat e notificações.
-- Um PostgreSQL só, com papéis lógicos separados (slide 10): Post Store,
-- Follow Store, Feed Store, histórico do chat, outbox e assets.

-- ---------- Feed: slide 03 ----------
CREATE TABLE users (
    id              BIGINT PRIMARY KEY,
    username        TEXT UNIQUE NOT NULL,
    name            TEXT NOT NULL,
    followers_count INT NOT NULL DEFAULT 0,      -- mantido pelo Follow Service; decide o corte do V3
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE posts (
    id         BIGSERIAL PRIMARY KEY,
    author_id  BIGINT NOT NULL REFERENCES users(id),
    caption    TEXT NOT NULL,
    media_url  TEXT,                              -- a mídia mora no object storage, não aqui
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
-- "os posts recentes de um autor", na mesma ordem do cursor
CREATE INDEX posts_author_recent ON posts (author_id, created_at DESC, id DESC);

CREATE TABLE follows (
    follower_id BIGINT NOT NULL REFERENCES users(id),   -- quem segue (Rafa)
    followee_id BIGINT NOT NULL REFERENCES users(id),   -- quem é seguido (Lia)
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (follower_id, followee_id)              -- quem o Rafa segue?
);
CREATE INDEX follows_inverse ON follows (followee_id, follower_id);  -- quem segue a Lia?

-- ---------- Feed V2: slide 06 ----------
-- Feed Store: referências, não cópias do post.
CREATE TABLE feed_items (
    user_id    BIGINT NOT NULL,
    post_id    BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (user_id, post_id)                            -- retry sem duplicar
);
CREATE INDEX feed_items_timeline ON feed_items (user_id, created_at DESC, post_id DESC);

-- Outbox: gravada no mesmo commit do post (ou da mensagem). O publicador leva ao broker.
CREATE TABLE outbox (
    id         BIGSERIAL PRIMARY KEY,
    topic      TEXT NOT NULL,                            -- posts | messages
    payload    JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    sent_at    TIMESTAMPTZ
);
CREATE INDEX outbox_pending ON outbox (id) WHERE sent_at IS NULL;

-- Progresso do fan-out de cada post: o worker retoma do último seguidor gravado.
CREATE TABLE fanout_progress (
    post_id       BIGINT PRIMARY KEY,
    author_id     BIGINT NOT NULL,
    mode          TEXT NOT NULL,                         -- push | skip (autor gigante no V3)
    total         INT NOT NULL,
    done          INT NOT NULL DEFAULT 0,
    last_follower BIGINT NOT NULL DEFAULT 0,
    attempts      INT NOT NULL DEFAULT 0,
    started_at    TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    finished_at   TIMESTAMPTZ
);

-- ---------- Chat: slides 11 a 16 ----------
CREATE TABLE conversations (
    id       BIGINT PRIMARY KEY,
    kind     TEXT NOT NULL,                              -- direct | group
    title    TEXT NOT NULL,
    next_seq BIGINT NOT NULL DEFAULT 1                   -- o contador da conversa (14A)
);

CREATE TABLE members (
    conversation_id BIGINT NOT NULL REFERENCES conversations(id),
    user_id         BIGINT NOT NULL REFERENCES users(id),
    read_seq        BIGINT NOT NULL DEFAULT 0,           -- até onde leu: um número, não N recibos
    delivered_seq   BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (conversation_id, user_id)
);
CREATE INDEX members_by_user ON members (user_id);

CREATE TABLE messages (
    id                BIGSERIAL PRIMARY KEY,             -- message_id: dedup no replay
    conversation_id   BIGINT NOT NULL REFERENCES conversations(id),
    seq               BIGINT NOT NULL,
    sender_id         BIGINT NOT NULL REFERENCES users(id),
    client_message_id TEXT NOT NULL,
    body              TEXT NOT NULL DEFAULT '',
    asset_id          TEXT,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (conversation_id, seq),                               -- protege a ordem
    UNIQUE (conversation_id, sender_id, client_message_id)       -- retry do Rafa não duplica
);

-- ---------- Mídia: slide 17 ----------
CREATE TABLE assets (
    id         TEXT PRIMARY KEY,
    owner_id   BIGINT NOT NULL REFERENCES users(id),
    state      TEXT NOT NULL DEFAULT 'PENDING',          -- PENDING → PROCESSING → READY | REJECTED
    mime       TEXT,
    size_bytes BIGINT,
    error      TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ---------- Push: slide 18 ----------
-- O "celular" de cada pessoa: o que o provedor (APNs/FCM simulado) entregou.
CREATE TABLE notifications (
    id         BIGSERIAL PRIMARY KEY,
    user_id    BIGINT NOT NULL,
    dedup_key  TEXT NOT NULL,
    title      TEXT NOT NULL,
    body       TEXT NOT NULL,
    conversation_id BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX notifications_by_user ON notifications (user_id, id DESC);

-- ---------- Pessoas da história ----------
INSERT INTO users (id, username, name) VALUES
    (1, 'lia',     'Lia'),
    (2, 'rafa',    'Rafa'),
    (3, 'bia',     'Bia'),
    (4, 'nina',    'Nina'),
    (5, 'estrela', 'Estrela da Trilha');   -- o perfil gigante (slide 07)

INSERT INTO follows (follower_id, followee_id) VALUES
    (2, 1), (3, 1), (4, 1),   -- Rafa, Bia e Nina seguem a Lia
    (1, 2), (2, 3), (2, 5), (1, 5);

INSERT INTO conversations (id, kind, title, next_seq) VALUES
    (1, 'direct', 'Rafa e Lia', 1),
    (2, 'group',  'Trilhas',    1);
INSERT INTO members (conversation_id, user_id) VALUES
    (1, 1), (1, 2),
    (2, 1), (2, 2), (2, 3), (2, 4);
