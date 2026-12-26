-- One developer, identified by their GitHub account. github_id never changes; the login can.
CREATE TABLE users (
    id                uuid        PRIMARY KEY,
    github_id         bigint      NOT NULL UNIQUE,
    github_login      text        NOT NULL,
    -- Published by the user on their own server to prove that they control it.
    verification_code text        NOT NULL,
    created_at        timestamptz NOT NULL DEFAULT now()
);

-- Only the SHA-256 of a key is kept, so a copy of this table cannot be used to sign in.
CREATE TABLE api_keys (
    id         uuid        PRIMARY KEY,
    user_id    uuid        NOT NULL REFERENCES users (id),
    name       text        NOT NULL,
    hint       text        NOT NULL, -- the first few characters, so the user can tell keys apart
    key_hash   varchar(64) NOT NULL UNIQUE,
    created_at timestamptz NOT NULL DEFAULT now(),
    revoked_at timestamptz
);

CREATE INDEX api_keys_user_idx ON api_keys (user_id);

-- Every endpoint has an owner. Events and deliveries belong to a user through their endpoint.
-- Endpoints from stage 1 have no owner, so this fails on a database that still holds any.
ALTER TABLE endpoints ADD COLUMN user_id uuid NOT NULL REFERENCES users (id);

-- Set once the owner has proved control of the target. Nothing is sent there before that.
ALTER TABLE endpoints ADD COLUMN verified_at timestamptz;

CREATE INDEX endpoints_user_idx ON endpoints (user_id);
