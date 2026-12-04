ALTER TABLE app_user
    ADD COLUMN identity_issuer text,
    ADD COLUMN identity_subject text,
    ADD COLUMN display_name varchar(80),
    ADD COLUMN target_role varchar(120),
    ADD COLUMN country_code varchar(2),
    ADD CONSTRAINT complete_identity CHECK ((identity_issuer IS NULL) = (identity_subject IS NULL)),
    ADD CONSTRAINT unique_identity UNIQUE (identity_issuer, identity_subject);

CREATE TABLE app_session (
    token_digest bytea PRIMARY KEY CHECK (octet_length(token_digest) = 32),
    user_id uuid NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    expires_at timestamptz NOT NULL
);
CREATE INDEX app_session_expiry ON app_session(expires_at);
