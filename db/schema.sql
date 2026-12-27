-- YouTube learning project: resumable video uploads.
-- PostgreSQL runs this file once, the first time the database volume is created.

-- A channel is "who owns the video". The project has no login, so two demo channels are
-- seeded here and callers name theirs in the X-Channel header.
CREATE TABLE channels (
    id         bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    handle     text NOT NULL UNIQUE CHECK (handle ~ '^[a-z0-9_]{3,30}$'),
    created_at timestamptz NOT NULL DEFAULT now()
);

INSERT INTO channels (handle) VALUES ('cooking_with_asha'), ('travel_ravi');

-- One row per upload attempt. It records the promise the client made up front
-- (size, whole-file checksum) and the chunk size the server chose, so every later
-- chunk can be checked against that promise.
CREATE TABLE upload_sessions (
    id             uuid PRIMARY KEY,
    channel_id     bigint NOT NULL REFERENCES channels (id),
    title          text NOT NULL CHECK (length(title) BETWEEN 1 AND 100),
    content_type   text NOT NULL CHECK (content_type LIKE 'video/%'),
    total_bytes    bigint NOT NULL CHECK (total_bytes > 0),
    -- Stored per session on purpose: if the server's default chunk size changes
    -- tomorrow, sessions already in progress keep the size they started with.
    chunk_size     integer NOT NULL CHECK (chunk_size > 0),
    total_chunks   integer NOT NULL CHECK (total_chunks > 0),
    file_sha256    text NOT NULL CHECK (file_sha256 ~ '^[0-9a-f]{64}$'),
    status         text NOT NULL DEFAULT 'UPLOADING'
                   CHECK (status IN ('UPLOADING', 'COMPLETED', 'FAILED')),
    failure_reason text,
    created_at     timestamptz NOT NULL DEFAULT now(),
    expires_at     timestamptz NOT NULL,
    completed_at   timestamptz,
    -- The chunk count must agree with the size. Integer division rounds up here.
    CHECK (total_chunks = (total_bytes + chunk_size - 1) / chunk_size),
    CHECK ((status = 'COMPLETED') = (completed_at IS NOT NULL)),
    CHECK ((status = 'FAILED') = (failure_reason IS NOT NULL)),
    CHECK (expires_at > created_at)
);

-- One row per received chunk. The primary key (upload_id, chunk_index) is the heart of
-- the feature: a chunk index can be stored at most once, which makes retries safe, and
-- the same index answers "which chunks do you already have?" and "give me chunks 3..5".
CREATE TABLE upload_chunks (
    upload_id   uuid NOT NULL REFERENCES upload_sessions (id) ON DELETE CASCADE,
    chunk_index integer NOT NULL CHECK (chunk_index >= 0),
    size_bytes  integer NOT NULL CHECK (size_bytes > 0),
    sha256      text NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    data        bytea NOT NULL CHECK (octet_length(data) = size_bytes),
    received_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (upload_id, chunk_index)
);

-- A published video. Its bytes are the chunks of the upload that produced it, so
-- completing an upload does not copy the file a second time.
CREATE TABLE videos (
    id           uuid PRIMARY KEY,
    channel_id   bigint NOT NULL REFERENCES channels (id),
    -- UNIQUE is the last line of defence: even if two "complete" calls slipped past the
    -- row lock, the database would refuse a second video for the same upload.
    -- No ON DELETE CASCADE: you cannot delete an upload session whose chunks are a live video.
    upload_id    uuid NOT NULL UNIQUE REFERENCES upload_sessions (id),
    title        text NOT NULL,
    content_type text NOT NULL,
    size_bytes   bigint NOT NULL CHECK (size_bytes > 0),
    chunk_size   integer NOT NULL CHECK (chunk_size > 0),
    sha256       text NOT NULL CHECK (sha256 ~ '^[0-9a-f]{64}$'),
    published_at timestamptz NOT NULL DEFAULT now()
);
