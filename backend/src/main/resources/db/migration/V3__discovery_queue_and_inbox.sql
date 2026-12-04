-- Durable task queue (ADR-005). User-owned tasks carry their owner.
CREATE TABLE task (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    kind text NOT NULL,
    user_id uuid REFERENCES app_user(id) ON DELETE CASCADE,
    payload jsonb NOT NULL DEFAULT '{}',
    priority smallint NOT NULL DEFAULT 0,
    status text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'running', 'succeeded', 'failed')),
    run_at timestamptz NOT NULL DEFAULT now(),
    attempts integer NOT NULL DEFAULT 0,
    max_attempts integer NOT NULL DEFAULT 5 CHECK (max_attempts > 0),
    lease_owner text,
    lease_expires_at timestamptz,
    heartbeat_at timestamptz,
    idempotency_key text,
    result jsonb,
    last_error text,
    created_at timestamptz NOT NULL DEFAULT now(),
    started_at timestamptz,
    finished_at timestamptz,
    CONSTRAINT lease_matches_status CHECK ((status = 'running') = (lease_owner IS NOT NULL AND lease_expires_at IS NOT NULL))
);
CREATE INDEX task_ready ON task (priority DESC, run_at, id) WHERE status = 'pending';
CREATE INDEX task_leased ON task (lease_expires_at) WHERE status = 'running';
CREATE UNIQUE INDEX task_active_idempotency ON task (idempotency_key) WHERE status IN ('pending', 'running');
CREATE INDEX task_owner_history ON task (user_id, kind, created_at DESC);

-- Discovery queries and exclusions owned by one user.
CREATE TABLE search_preferences (
    user_id uuid PRIMARY KEY REFERENCES app_user(id) ON DELETE CASCADE,
    search_terms text[] NOT NULL DEFAULT '{}',
    excluded_terms text[] NOT NULL DEFAULT '{}',
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- Canonical public job postings shared by all users (ADR-007). Removed after source expiry.
CREATE TABLE job_posting (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    source text NOT NULL,
    source_job_id text NOT NULL,
    source_url text NOT NULL,
    application_url text NOT NULL,
    title text NOT NULL,
    company_name text NOT NULL,
    excerpt text NOT NULL,
    description text NOT NULL,
    employment_type text,
    seniority text[] NOT NULL,
    categories text[] NOT NULL,
    location_restrictions text[] NOT NULL,
    timezone_restrictions double precision[] NOT NULL,
    salary_min numeric,
    salary_max numeric,
    salary_currency text,
    salary_period text,
    salary_provenance text,
    published_at timestamptz NOT NULL,
    expires_at timestamptz,
    content_hash bytea NOT NULL,
    dedup_key text NOT NULL,
    duplicate_of uuid REFERENCES job_posting(id) ON DELETE SET NULL,
    first_seen_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    last_seen_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT unique_source_job UNIQUE (source, source_job_id),
    CONSTRAINT complete_salary CHECK ((salary_currency IS NULL) = (salary_period IS NULL) AND (salary_currency IS NULL) = (salary_provenance IS NULL))
);
CREATE INDEX job_posting_dedup ON job_posting (dedup_key, first_seen_at, id);
CREATE INDEX job_posting_expiry ON job_posting (expires_at);

-- A job found by one user's queries and its deterministic classification for that user.
CREATE TABLE inbox_entry (
    user_id uuid NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    job_id uuid NOT NULL REFERENCES job_posting(id) ON DELETE CASCADE,
    blocked boolean NOT NULL,
    reasons jsonb NOT NULL,
    evaluation_hash bytea NOT NULL,
    discovered_at timestamptz NOT NULL DEFAULT now(),
    evaluated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, job_id)
);
CREATE INDEX inbox_entry_job ON inbox_entry (job_id);

-- Incremental discovery position for one user's query against one source.
CREATE TABLE discovery_cursor (
    user_id uuid NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    source text NOT NULL,
    query_key text NOT NULL,
    newest_published_at timestamptz,
    last_fetched_at timestamptz NOT NULL,
    PRIMARY KEY (user_id, source, query_key)
);
