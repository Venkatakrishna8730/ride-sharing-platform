CREATE TABLE IF NOT EXISTS trip_outbox (
    id UUID PRIMARY KEY,
    aggregate_type VARCHAR(50) NOT NULL,
    aggregate_id UUID NOT NULL,
    event_type VARCHAR(100) NOT NULL,
    payload TEXT NOT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    idempotency_key VARCHAR(255),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    published_at TIMESTAMP WITH TIME ZONE
);

CREATE INDEX IF NOT EXISTS idx_trip_outbox_pending ON trip_outbox (status, created_at);
CREATE UNIQUE INDEX IF NOT EXISTS idx_trip_outbox_idempotency ON trip_outbox (idempotency_key) WHERE idempotency_key IS NOT NULL;
