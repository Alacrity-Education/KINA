-- The audit log (DESIGN.md 3.9 "Audit log", 8; v0.17): who asked what, for which project, through which channel. The
-- migration only adds two tables and their indexes; cached_parts and cached_searches are not touched.

-- One row per audited request (a batch writes one row per query, sharing batch_id). user_id and token_id have no
-- foreign key, so a row outlives a deleted user or token. Never holds parts, prices, e-mails or secrets.
CREATE TABLE query_audit (
  id           BIGSERIAL   PRIMARY KEY,
  occurred_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  user_id      UUID,                          -- users.id; null when no user was resolved
  token_id     UUID,                          -- access_tokens.id; null for web sessions and the dev admin
  client_id    TEXT,                          -- OAuth client of the token; null for static tokens and the web
  channel      TEXT        NOT NULL,          -- mcp | rest | web
  operation    TEXT        NOT NULL,          -- search | batch | lookup
  batch_id     UUID,                          -- groups the rows of one batch call
  project      TEXT,                          -- normalised spelling (domain.ProjectName)
  project_key  TEXT,                          -- its lower case, for grouping
  query        TEXT        NOT NULL,          -- the search text, or the part number of a lookup
  distributor  TEXT,                          -- lookup only
  distributors TEXT[]      NOT NULL DEFAULT '{}',  -- requested; empty = every configured distributor
  quantity     INTEGER,
  max_results  INTEGER,
  detail       TEXT,
  bypass_cache BOOLEAN     NOT NULL DEFAULT false,
  outcome      TEXT        NOT NULL,          -- ok | error | rejected
  error        TEXT,                          -- short code or exception class, never a message with secrets
  duration_ms  INTEGER,
  results      JSONB       NOT NULL DEFAULT '{}'::jsonb  -- per distributor {returned, cache, live_calls, error, reason}
);
CREATE INDEX query_audit_user_time_idx    ON query_audit (user_id, occurred_at DESC);
CREATE INDEX query_audit_project_time_idx ON query_audit (project_key, occurred_at DESC);
CREATE INDEX query_audit_time_idx         ON query_audit (occurred_at);

-- The user+project register: one row per user and project, kept forever (the audit purge never touches it).
CREATE TABLE user_projects (
  user_id       UUID        NOT NULL,
  project_key   TEXT        NOT NULL,
  project       TEXT        NOT NULL,         -- the last spelling seen
  first_seen_at TIMESTAMPTZ NOT NULL,
  last_seen_at  TIMESTAMPTZ NOT NULL,
  requests      BIGINT      NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id, project_key)
);
CREATE INDEX user_projects_project_idx ON user_projects (project_key);
