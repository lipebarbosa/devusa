-- V5: Create payments and idempotency_keys tables
CREATE TABLE payments (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    idempotency_key VARCHAR(100) NOT NULL,
    amount NUMERIC(12, 2) NOT NULL CHECK (amount >= 0),
    status VARCHAR(40) NOT NULL
        CHECK (status IN ('PENDENTE', 'APROVADO', 'RECUSADO', 'FALHA_COMUNICACAO', 'TIMEOUT_AMBIGUO')),
    gateway_transaction_id VARCHAR(120),
    failure_reason VARCHAR(255),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_payments_order_idempotency UNIQUE (order_id, idempotency_key)
);

CREATE INDEX idx_payments_order_id ON payments(order_id);
CREATE INDEX idx_payments_status ON payments(status);

CREATE TABLE idempotency_keys (
    id UUID PRIMARY KEY,
    user_scope VARCHAR(120) NOT NULL,
    operation VARCHAR(50) NOT NULL,
    idempotency_key VARCHAR(100) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    status VARCHAR(30) NOT NULL
        CHECK (status IN ('IN_PROGRESS', 'COMPLETED')),
    resource_id UUID,
    http_status INT,
    response_body TEXT,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uq_idempotency_user_operation_key UNIQUE (user_scope, operation, idempotency_key)
);

CREATE INDEX idx_idempotency_resource_id ON idempotency_keys(resource_id);
