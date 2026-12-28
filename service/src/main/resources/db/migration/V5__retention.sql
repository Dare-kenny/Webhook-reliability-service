-- The cleanup looks for old events each time the service starts, across every endpoint.
CREATE INDEX events_stored_idx ON events (stored_at);
