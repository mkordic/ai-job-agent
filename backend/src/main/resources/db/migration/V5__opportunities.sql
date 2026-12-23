-- One user's own record of a job they decided on or applied to. It outlives the source posting, so it holds a minimal
-- snapshot and no link to job_posting. (source, source_job_id) finds the posting while the catalog still has it.
CREATE TABLE opportunity (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id uuid NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    source text NOT NULL,
    source_job_id text NOT NULL,
    source_url text NOT NULL,
    title text NOT NULL,
    company_name text NOT NULL,
    published_at timestamptz NOT NULL,
    decision text NOT NULL DEFAULT 'none' CHECK (decision IN ('none', 'saved', 'shortlisted', 'dismissed')),
    application_status text NOT NULL DEFAULT 'none'
        CHECK (application_status IN ('none', 'applied', 'interview', 'offer', 'rejected', 'withdrawn')),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT unique_user_opportunity UNIQUE (user_id, source, source_job_id),
    -- A record without a decision or a status is deleted, so no posting data is kept that the user did not ask for.
    CONSTRAINT opportunity_in_use CHECK (decision <> 'none' OR application_status <> 'none')
);
CREATE INDEX opportunity_recent ON opportunity (user_id, updated_at DESC, id DESC);

-- Dated history of the values the user set by hand. The value none records an undo.
CREATE TABLE opportunity_event (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    opportunity_id uuid NOT NULL REFERENCES opportunity(id) ON DELETE CASCADE,
    kind text NOT NULL,
    value text NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT known_event CHECK (
        (kind = 'decision' AND value IN ('none', 'saved', 'shortlisted', 'dismissed')) OR
        (kind = 'application_status' AND value IN ('none', 'applied', 'interview', 'offer', 'rejected', 'withdrawn')))
);
CREATE INDEX opportunity_event_history ON opportunity_event (opportunity_id, id DESC);
