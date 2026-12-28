-- How an endpoint's provider signs webhooks. Settings rather than code, so any provider can be described.
CREATE TABLE signature_settings (
    endpoint_id      uuid        PRIMARY KEY REFERENCES endpoints (id),
    method           text        NOT NULL,
    header           text,
    timestamp_header text,
    algorithm        text,
    encoding         text,
    signed_text      text,
    header_value     text,
    secret           bytea,      -- encrypted, and empty when the method is NONE
    updated_at       timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT signature_settings_method_check CHECK (method IN ('HMAC', 'TOKEN', 'NONE'))
);

-- Where to ask the developer's server how many times a payment was credited.
CREATE TABLE check_settings (
    endpoint_id uuid        PRIMARY KEY REFERENCES endpoints (id),
    url         text        NOT NULL,
    secret      bytea       NOT NULL, -- encrypted
    updated_at  timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE attack_runs (
    id          uuid        PRIMARY KEY,
    user_id     uuid        NOT NULL REFERENCES users (id),
    endpoint_id uuid        NOT NULL REFERENCES endpoints (id),
    request     jsonb       NOT NULL, -- what the developer asked for, so a report can be explained later
    status      text        NOT NULL DEFAULT 'RUNNING',
    problem     text,                 -- why it did not finish
    started_at  timestamptz NOT NULL DEFAULT now(),
    finished_at timestamptz,
    CONSTRAINT attack_runs_status_check CHECK (status IN ('RUNNING', 'FINISHED', 'STOPPED', 'INTERRUPTED'))
);

CREATE INDEX attack_runs_user_idx ON attack_runs (user_id, started_at);

-- [jooq ignore start]
-- One run at a time per user. The database enforces it, so two requests at once cannot both start.
CREATE UNIQUE INDEX attack_runs_one_running_idx ON attack_runs (user_id) WHERE status = 'RUNNING';
-- [jooq ignore stop]

CREATE TABLE attack_results (
    run_id           uuid    NOT NULL REFERENCES attack_runs (id),
    test_order       integer NOT NULL,
    test_name        text    NOT NULL,
    outcome          text    NOT NULL,
    reason           text    NOT NULL,
    credits_expected integer,
    credits_found    integer,
    PRIMARY KEY (run_id, test_order),
    CONSTRAINT attack_results_outcome_check CHECK (outcome IN ('PASSED', 'FAILED', 'CHECK_YOURSELF', 'SKIPPED'))
);

-- One webhook sent during a test.
CREATE TABLE attack_requests (
    run_id           uuid        NOT NULL,
    test_order       integer     NOT NULL,
    request_number   integer     NOT NULL,
    reference        text        NOT NULL,
    sent_at          timestamptz NOT NULL,
    duration_ms      integer     NOT NULL,
    status_code      integer,
    error            text,
    response_snippet text,
    PRIMARY KEY (run_id, test_order, request_number),
    FOREIGN KEY (run_id, test_order) REFERENCES attack_results (run_id, test_order)
);
