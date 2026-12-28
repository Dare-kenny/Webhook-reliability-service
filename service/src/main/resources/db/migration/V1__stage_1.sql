-- Where a developer wants their webhooks sent. ingest_key is the public part of the receiving URL.
CREATE TABLE endpoints (
    id          uuid        PRIMARY KEY,
    name        text        NOT NULL,
    ingest_key  varchar(64) NOT NULL UNIQUE,
    target_url  text        NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);

-- One received webhook, never changed after insert. The id is made by the Cloudflare Worker, so a
-- queue redelivery hits the primary key instead of creating a second event.
CREATE TABLE events (
    id          uuid        PRIMARY KEY,
    endpoint_id uuid        NOT NULL REFERENCES endpoints (id),
    headers     jsonb       NOT NULL,
    body        bytea       NOT NULL, -- exact bytes: provider signatures are computed over them
    received_at timestamptz NOT NULL,
    stored_at   timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX events_endpoint_received_idx ON events (endpoint_id, received_at);

-- One job to get an event to its endpoint. A replay is a new row, so old history is kept.

-- due_at has two meanings: for PENDING, when to try next; for DELIVERING, when the lease expires
-- and another worker may take over.
CREATE TABLE deliveries (
    id            uuid        PRIMARY KEY,
    event_id      uuid        NOT NULL REFERENCES events (id),
    status        text        NOT NULL DEFAULT 'PENDING',
    attempt_count integer     NOT NULL DEFAULT 0,
    due_at        timestamptz NOT NULL DEFAULT now(),
    created_at    timestamptz NOT NULL DEFAULT now(),
    finished_at   timestamptz,
    CONSTRAINT deliveries_status_check CHECK (status IN ('PENDING', 'DELIVERING', 'SUCCEEDED', 'DEAD'))
);

CREATE INDEX deliveries_event_idx ON deliveries (event_id);

-- [jooq ignore start]
-- Partial, so the queue scan stays small however much finished history builds up.
CREATE INDEX deliveries_due_idx ON deliveries (due_at) WHERE status IN ('PENDING', 'DELIVERING');
-- [jooq ignore stop]

-- One HTTP call. The row is written before the call, so an attempt cut off by a crash is still
-- visible: it has no finished_at.
CREATE TABLE delivery_attempts (
    delivery_id      uuid        NOT NULL REFERENCES deliveries (id),
    attempt_number   integer     NOT NULL,
    started_at       timestamptz NOT NULL DEFAULT now(),
    finished_at      timestamptz,
    status_code      integer,
    error            text,
    response_snippet text,
    PRIMARY KEY (delivery_id, attempt_number)
);
