-- The jOOQ generator replays these scripts in a database that names constraints differently, and it
-- needs nothing from this one.

-- [jooq ignore start]

-- Deleting an endpoint removes everything that belongs to it.
ALTER TABLE events
    DROP CONSTRAINT events_endpoint_id_fkey,
    ADD CONSTRAINT events_endpoint_id_fkey FOREIGN KEY (endpoint_id) REFERENCES endpoints (id) ON DELETE CASCADE;
ALTER TABLE deliveries
    DROP CONSTRAINT deliveries_event_id_fkey,
    ADD CONSTRAINT deliveries_event_id_fkey FOREIGN KEY (event_id) REFERENCES events (id) ON DELETE CASCADE;
ALTER TABLE delivery_attempts
    DROP CONSTRAINT delivery_attempts_delivery_id_fkey,
    ADD CONSTRAINT delivery_attempts_delivery_id_fkey FOREIGN KEY (delivery_id) REFERENCES deliveries (id) ON DELETE CASCADE;
ALTER TABLE signature_settings
    DROP CONSTRAINT signature_settings_endpoint_id_fkey,
    ADD CONSTRAINT signature_settings_endpoint_id_fkey FOREIGN KEY (endpoint_id) REFERENCES endpoints (id) ON DELETE CASCADE;
ALTER TABLE check_settings
    DROP CONSTRAINT check_settings_endpoint_id_fkey,
    ADD CONSTRAINT check_settings_endpoint_id_fkey FOREIGN KEY (endpoint_id) REFERENCES endpoints (id) ON DELETE CASCADE;
ALTER TABLE attack_runs
    DROP CONSTRAINT attack_runs_endpoint_id_fkey,
    ADD CONSTRAINT attack_runs_endpoint_id_fkey FOREIGN KEY (endpoint_id) REFERENCES endpoints (id) ON DELETE CASCADE;
ALTER TABLE attack_results
    DROP CONSTRAINT attack_results_run_id_fkey,
    ADD CONSTRAINT attack_results_run_id_fkey FOREIGN KEY (run_id) REFERENCES attack_runs (id) ON DELETE CASCADE;
ALTER TABLE attack_requests
    DROP CONSTRAINT attack_requests_run_id_test_order_fkey,
    ADD CONSTRAINT attack_requests_run_id_test_order_fkey FOREIGN KEY (run_id, test_order)
        REFERENCES attack_results (run_id, test_order) ON DELETE CASCADE;

-- For the list of runs on one endpoint, and so that deleting an endpoint finds its runs quickly.
CREATE INDEX attack_runs_endpoint_idx ON attack_runs (endpoint_id, started_at);

-- Browser sign-ins. The table and column names are the ones Spring Session expects.
CREATE TABLE spring_session (
    primary_id            char(36)     PRIMARY KEY,
    session_id            char(36)     NOT NULL UNIQUE,
    creation_time         bigint       NOT NULL,
    last_access_time      bigint       NOT NULL,
    max_inactive_interval integer      NOT NULL,
    expiry_time           bigint       NOT NULL,
    principal_name        varchar(100)
);

CREATE INDEX spring_session_expiry_idx ON spring_session (expiry_time);

CREATE TABLE spring_session_attributes (
    session_primary_id char(36)     NOT NULL REFERENCES spring_session (primary_id) ON DELETE CASCADE,
    attribute_name     varchar(200) NOT NULL,
    attribute_bytes    bytea        NOT NULL,
    PRIMARY KEY (session_primary_id, attribute_name)
);

-- [jooq ignore stop]
