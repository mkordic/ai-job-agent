-- Self-reported matching criteria. Criteria are a JSON list of {text, importance}.
CREATE TABLE matching_profile (
    user_id uuid PRIMARY KEY REFERENCES app_user(id) ON DELETE CASCADE,
    criteria jsonb NOT NULL DEFAULT '[]',
    salary_minimum numeric(14, 2),
    salary_currency text,
    salary_period text,
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT complete_expectation CHECK (
        (salary_minimum IS NULL) = (salary_currency IS NULL) AND (salary_currency IS NULL) = (salary_period IS NULL))
);

-- Provider, model and the explicit monthly spend limit. A null limit disables AI calls.
CREATE TABLE ai_settings (
    user_id uuid PRIMARY KEY REFERENCES app_user(id) ON DELETE CASCADE,
    provider text NOT NULL,
    model text NOT NULL,
    monthly_limit_micros bigint CHECK (monthly_limit_micros > 0),
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- BYOK provider keys encrypted with AES-256-GCM under a master key held outside the database (ADR-008).
-- The associated data binds each ciphertext to its user and provider.
CREATE TABLE api_credential (
    user_id uuid NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    provider text NOT NULL,
    ciphertext bytea NOT NULL,
    nonce bytea NOT NULL CHECK (octet_length(nonce) = 12),
    master_key_id text NOT NULL,
    hint text NOT NULL,
    status text NOT NULL DEFAULT 'active' CHECK (status IN ('active', 'rejected')),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, provider)
);

-- Spend ledger in micro-USD. Each call reserves its maximum cost first and settles from reported usage.
CREATE TABLE ai_spend (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id uuid NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    period_start date NOT NULL,
    provider text NOT NULL,
    model text NOT NULL,
    purpose text NOT NULL,
    job_id uuid REFERENCES job_posting(id) ON DELETE SET NULL,
    status text NOT NULL DEFAULT 'reserved' CHECK (status IN ('reserved', 'settled', 'released')),
    reserved_micros bigint NOT NULL CHECK (reserved_micros > 0),
    cost_micros bigint CHECK (cost_micros >= 0),
    outcome text,
    input_tokens bigint,
    output_tokens bigint,
    cache_read_tokens bigint,
    cache_write_tokens bigint,
    created_at timestamptz NOT NULL DEFAULT now(),
    settled_at timestamptz,
    CONSTRAINT cost_when_settled CHECK ((status = 'settled') = (cost_micros IS NOT NULL))
);
CREATE INDEX ai_spend_user_period ON ai_spend (user_id, period_start);
CREATE INDEX ai_spend_open ON ai_spend (created_at) WHERE status = 'reserved';
-- Keeps ON DELETE SET NULL cheap when the worker purges expired postings.
CREATE INDEX ai_spend_job ON ai_spend (job_id) WHERE job_id IS NOT NULL;

-- Per-user AI assessment of one posting. evaluation_hash covers the job content and the matching context,
-- so an assessment is current only while both are unchanged.
CREATE TABLE job_match (
    user_id uuid NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    job_id uuid NOT NULL REFERENCES job_posting(id) ON DELETE CASCADE,
    evaluation_hash bytea NOT NULL,
    status text NOT NULL CHECK (status IN ('assessed', 'not_assessable')),
    score smallint CHECK (score BETWEEN 0 AND 100),
    blocked boolean NOT NULL DEFAULT false,
    criteria jsonb NOT NULL DEFAULT '[]',
    salary jsonb,
    reasons jsonb NOT NULL DEFAULT '[]',
    input_truncated boolean NOT NULL DEFAULT false,
    model text NOT NULL,
    spend_id bigint REFERENCES ai_spend(id) ON DELETE SET NULL,
    assessed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, job_id),
    CONSTRAINT score_when_assessed CHECK ((status = 'assessed') = (score IS NOT NULL))
);
CREATE INDEX job_match_job ON job_match (job_id);
