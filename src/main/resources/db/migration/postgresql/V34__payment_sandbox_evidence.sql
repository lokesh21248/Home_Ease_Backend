-- Sandbox-only evidence; intentionally no FK or trigger to bookings/payments/ledger.
CREATE TABLE payment_sandbox_fixture (
    fixture_id uuid PRIMARY KEY,
    merchant_id varchar(128) NOT NULL,
    profile_id varchar(128) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (fixture_id, merchant_id, profile_id)
);

CREATE TABLE payment_sandbox_webhook_receipt (
    merchant_id varchar(128) NOT NULL,
    profile_id varchar(128) NOT NULL,
    event_id varchar(128) NOT NULL,
    fixture_id uuid NOT NULL,
    event_type varchar(64) NOT NULL,
    resource_type varchar(32) NOT NULL CHECK (resource_type IN ('payment_details','refund_details')),
    body_sha256 char(64) NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (merchant_id, profile_id, event_id),
    FOREIGN KEY (fixture_id, merchant_id, profile_id)
        REFERENCES payment_sandbox_fixture (fixture_id, merchant_id, profile_id)
);
CREATE INDEX idx_payment_sandbox_receipt_fixture
    ON payment_sandbox_webhook_receipt (fixture_id, received_at DESC);

CREATE TABLE payment_sandbox_observation (
    observation_id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    fixture_id uuid NOT NULL,
    merchant_id varchar(128) NOT NULL,
    profile_id varchar(128) NOT NULL,
    resource_type varchar(32) NOT NULL CHECK (resource_type IN ('payment_details','refund_details')),
    provider_status varchar(64) NOT NULL,
    verified_success boolean NOT NULL,
    observed_at timestamptz NOT NULL DEFAULT now(),
    FOREIGN KEY (fixture_id, merchant_id, profile_id)
        REFERENCES payment_sandbox_fixture (fixture_id, merchant_id, profile_id)
);
CREATE INDEX idx_payment_sandbox_observation_fixture
    ON payment_sandbox_observation (fixture_id, observation_id DESC);
