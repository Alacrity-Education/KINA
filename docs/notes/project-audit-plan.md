# Plan: project name on queries and a user+project audit trail

Status: Phase 1 implemented in v0.17.0; per user and project statistics shipped as Prometheus gauges and on the Status tab instead of an auditor role. The text below is the original plan; where it differs, DESIGN.md 3.9 is binding.
Written 2026-12-28 against `main` at `82c8c09` (v0.16.1).
Audience: the agent that implements it. Read `CLAUDE.md` first; every rule there applies.

## 1. Goal

1. Every search and part lookup can carry the name of the project the parts are for (`project`), on all three
   channels: MCP tools, REST API and the web Search tab.
2. KINA records each request in an audit log: who (user), for which project, what was asked, through which channel,
   and what came back (counts, not parts). The log answers two questions:
   - "What did user U search for project P, and when?"
   - "Which users worked on project P?" / "Which projects did user U work on?"
3. Auditors can read the log without database access (phase 2). Operators can always read it with SQL (phase 1).

Non-goals: per-project quotas, per-project caches, project-based access control, sending anything to an external
service.

## 2. Decisions (defaults the agent uses unless the user says otherwise)

| # | Question | Default |
|---|---|---|
| D1 | Is `project` required? | Optional on the wire. The MCP descriptions tell Claude to always pass it when known. A config switch `kina.audit.require-project` (default `false`) makes MCP and REST refuse a missing project with a validation error. |
| D2 | One project per batch or per query? | One per call: a top-level `project` on `search_parts_batch` and on `POST /search/batch`. No per-query override. |
| D3 | What does the log store about the user? | `user_id` and `token_id` only (and the OAuth `client_id` when the token has one). Names and e-mails come from `users` by join at read time. No e-mail is copied into the audit table. |
| D4 | What does it store about the response? | Counts and status per distributor (`returned`, `cache`, `error`, `live_calls`), duration and outcome. Never the parts or prices. |
| D5 | Retention | Forever by default (`kina.audit.retention`, a Duration or `forever`, like `kina.cache.metadata-retention`). The user+project summary table is never purged. |
| D6 | Who may read it (phase 2) | Members of the OIDC groups in `kina.audit.reader-groups` (empty by default: nobody, SQL only). The dev admin in `dev` mode. |
| D7 | Does `project` change search behaviour? | No. It never enters a cache key, the parser, the ranker, the field index or the phrase journal. |
| D8 | Is `project` echoed in responses? | Yes, as a response-level `project` field, omitted when null. Not in `PartResponse` (REST lookup body). |
| D9 | Metrics | No `project` tag on any meter (unbounded cardinality). Only two new counters (section 6). |

Stop and ask the user before deviating from D1, D3 or D6: they decide what is mandatory and who sees what.

## 3. The value: `project`

- Free text, trimmed, inner whitespace collapsed to one space, 1 to 100 characters after trimming. Control characters
  refused. Blank becomes null.
- Stored twice: `project` as given (display) and `project_key` = lower case of the normalised value (grouping,
  filtering). Put the rule in one place: a record `domain.ProjectName(String display, String key)` with
  `static ProjectName parse(String raw)` (returns null for blank, throws `IllegalArgumentException` for invalid).
- Invalid on MCP: tool error with a clear message. On REST: 400 problem+json `validation`, `errors[{field: "project"}]`.
  On the web: a form error message, the search still runs without a project.

## 4. Interfaces

### 4.1 MCP (`mcp/KinaMcpTools`)

- Add `@McpToolParam(required = false) String project` to `search_parts`, `search_parts_batch` and `get_part`.
  `list_distributors` and `ping` stay as they are and are not audited.
- Parameter description, short: "Name of the project the parts are for (e.g. the KiCad project or repository name).
  Pass it on every call when known; it is recorded for auditing and does not change the results."
- Add one sentence to the `search_parts` description only if it fits: it must stay under 2,700 characters
  (`McpToolsIntegrationTest`). The parameter description is the primary place. Do not touch other wording.

### 4.2 REST (`api/PartsController`)

- `GET /api/v1/parts/search?...&project=`
- `POST /api/v1/parts/search/batch` body: top-level `"project"`
- The three lookup forms: `?project=`

### 4.3 Web (`web/SearchPageController`, `templates/search.html`)

- A "Project" text input on the Search tab, kept in the URL (`project=`) like the other fields, so a reload or a shared
  link keeps it. Optionally remember the last value in `localStorage` (try/catch, convenience only).

### 4.4 Domain types

- `SearchRequest` and `BatchSearchRequest`: do not add `project` there. They feed cache keys and the search pipeline,
  and D7 says project must not reach them. Carry it beside them instead, in a small `RequestContext` record (see 5.2).
- `SearchResponse`, `BatchSearchResponse`, `PartLookupResponse`: add `@JsonProperty("project") String project`,
  `@JsonInclude(NON_NULL)`. Set by the caller after the search (`withProject`), not inside `PartSearchService`.
  Update `docs/DESIGN.md` 4 (JSON example and response-level fields) in the same commit.

## 5. Recording

### 5.1 Schema: `V17__query_audit.sql`

Only adds tables; it must not touch `cached_parts` or `cached_searches` (`CachePreservationMigrationTest`).

```sql
CREATE TABLE query_audit (
  id            BIGSERIAL PRIMARY KEY,
  occurred_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  user_id       UUID,            -- users.id; no FK so the row outlives a deleted user
  token_id      UUID,            -- access_tokens.id; null for web sessions
  client_id     TEXT,            -- OAuth client of the token; null for static tokens and web
  channel       TEXT NOT NULL,   -- mcp | rest | web
  operation     TEXT NOT NULL,   -- search | batch | lookup
  batch_id      UUID,            -- groups the rows of one batch call (one row per query)
  project       TEXT,            -- as given, normalised
  project_key   TEXT,            -- lower case, for grouping
  query         TEXT NOT NULL,   -- the search text, or the part number of a lookup
  distributor   TEXT,            -- lookup only
  distributors  TEXT[] NOT NULL DEFAULT '{}', -- requested; empty = all configured
  quantity      INTEGER,
  max_results   INTEGER,
  detail        TEXT,
  bypass_cache  BOOLEAN NOT NULL DEFAULT false,
  outcome       TEXT NOT NULL,   -- ok | error | rejected
  error         TEXT,            -- short error code, never a stack trace or a secret
  duration_ms   INTEGER,
  results       JSONB NOT NULL DEFAULT '{}'  -- {"MOUSER": {"returned": 10, "cache": "hit", "live_calls": 0, "error": null}, ...}
);
CREATE INDEX query_audit_user_time_idx    ON query_audit (user_id, occurred_at DESC);
CREATE INDEX query_audit_project_time_idx ON query_audit (project_key, occurred_at DESC);
CREATE INDEX query_audit_time_idx         ON query_audit (occurred_at);

-- the user+project register: one row per (user, project), kept forever
CREATE TABLE user_projects (
  user_id       UUID NOT NULL,
  project_key   TEXT NOT NULL,
  project       TEXT NOT NULL,   -- last spelling seen
  first_seen_at TIMESTAMPTZ NOT NULL,
  last_seen_at  TIMESTAMPTZ NOT NULL,
  requests      BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (user_id, project_key)
);
CREATE INDEX user_projects_project_idx ON user_projects (project_key);
```

A request without a project is still audited (`project` null) but does not touch `user_projects`.
Add the tables to `docs/DESIGN.md` 8 (header range becomes V1 to V17) and `CLAUDE.md` (migration list).

### 5.2 Code: new package `audit`

| Class | Role |
|---|---|
| `domain.ProjectName` | parse and normalise (section 3) |
| `audit.RequestContext` | record: `KinaPrincipal principal`, `String clientId`, `Channel channel`, `ProjectName project`. Built by each entry point. |
| `audit.AuditEntry` | record for one row (`@Builder(toBuilder = true)`, it is wide) |
| `audit.QueryAuditRepository` | `JdbcClient`, plain SQL: `insert(List<AuditEntry>)` and the `user_projects` upsert (`INSERT ... ON CONFLICT (user_id, project_key) DO UPDATE SET last_seen_at = ..., project = EXCLUDED.project, requests = user_projects.requests + EXCLUDED.requests`), both in one transaction. Read queries for phase 2. Purge by `occurred_at`. |
| `audit.QueryAuditService` | `recordSearch(ctx, request, response, duration)`, `recordBatch(...)`, `recordLookup(...)`, `recordFailure(ctx, ..., Throwable)`. Builds entries from the response DTOs (D4). Swallows and logs every exception (warn, no payload) and counts it. Never throws into the request. Does nothing when `kina.audit.enabled=false`. |
| `audit.AuditMaintenance` | `@Scheduled` purge of `query_audit` rows older than `kina.audit.retention` (same pattern as `CacheMaintenance`). Never touches `user_projects`. |

Wiring: `@Autowired` fields, no constructors, `TestWiring` in unit tests.

Write timing: synchronous after the response is built, inside a try/catch. An insert of a few rows is cheap, and
synchronous keeps tests deterministic. If profiling later shows a cost, move it to a bounded single-thread executor
that drops (and counts) on overflow. Do not do that up front.

Entry points:
- `KinaMcpTools`: wrap the existing `metrics.toolCall(...)` body: time it, call the search, set `project` on the
  response, record, return. On exception: `recordFailure`, rethrow.
- `PartsController`: same for the four endpoints. A 404 from a lookup is outcome `ok` with
  `results.<D>.reason` (`not_found`, `out_of_stock`); validation failures before the search are `rejected`
  (record them from `ApiExceptionHandler` only if the principal and project are already known; otherwise skip).
- `SearchPageController`: channel `web`, only when `q` is not blank.

### 5.3 Spike first: is the principal visible inside an MCP tool?

`KinaMcpTools` does not read the user today. The MCP server is Spring AI 2.0.1 webmvc with
`protocol: STATELESS`. Before anything else, write a failing integration test in `McpToolsIntegrationTest` that calls
`search_parts` with a bearer token and asserts the audit row's `user_id` and `token_id`. Then make
`KinaPrincipal.from(SecurityContextHolder.getContext().getAuthentication())` work in the tool:
- If the tool runs on the servlet thread, it works as is.
- If not, carry the authentication into the MCP request context (Spring AI's MCP transport/request context support)
  and read it there. Do not invent a thread-local of your own. Document what you found in `docs/DESIGN.md` 6.

`client_id`: the bearer filter already resolves the token; expose `oauth_client_id` on `KinaPrincipal` (or look it
up by `tokenId` in `AccessTokenRepository`) rather than parsing anything again.

## 6. Configuration and metrics

`KinaProperties` (extend the existing record tree, do not bind `kina` twice):

```yaml
kina:
  audit:
    enabled: ${KINA_AUDIT_ENABLED:true}
    require-project: ${KINA_AUDIT_REQUIRE_PROJECT:false}
    retention: ${KINA_AUDIT_RETENTION:forever}
    reader-groups: ${KINA_AUDIT_READER_GROUPS:}     # phase 2
```

Add each variable to `.env.example`, `docs/DESIGN.md` 10 and `docs/CONFIGURATION.md` / `docs/OPERATIONS.md`.

Metrics, declared in `metrics.Metric` (the DESIGN.md 3.7 table is checked against it):
- `kina.audit.records` counter, tag `channel`.
- `kina.audit.write.failures` counter, no tags.
No `project` or `user` tag anywhere.

## 7. Reading the log

### Phase 1 (ships with the recording)

- `docs/OPERATIONS.md`, new section "Audit log": what is stored, retention, and ready-to-paste SQL:
  - user+project register: `SELECT u.display_name, u.email, p.project, p.first_seen_at, p.last_seen_at, p.requests
    FROM user_projects p LEFT JOIN users u ON u.id = p.user_id ORDER BY p.last_seen_at DESC;`
  - one project's requests in a period, one user's requests in a period, CSV export with `\copy`.

### Phase 2 (separate commit, can be a separate release)

- Auditor role: at OIDC login, `OidcAccessPolicy` / `OidcUserSynchronizer` grant `ROLE_AUDITOR` when the user is in
  one of `kina.audit.reader-groups` (same claim lookup as the access groups). Membership re-checks already block a user
  who leaves the access groups; the auditor role is recomputed at each login. Dev admin gets it in `dev` mode.
- Web tab `/audit` (Thymeleaf, `AuditPageController`), only for `ROLE_AUDITOR`: two views, "Projects" (the
  `user_projects` register, filter by user or project) and "Requests" (`query_audit`, filter by user, project, period,
  channel; paged, newest first), and a CSV download of the current filter.
- REST `GET /api/v1/audit/requests` and `GET /api/v1/audit/projects` with the same filters, `ROLE_AUDITOR` only.
  Bearer tokens carry no auditor role today, so in practice this is web-session only; say so in `docs/API.md`.
- Every view of the audit log is itself not audited (keep it simple), but is logged at info with the reader's user id.

## 8. Security and privacy rules

- Never log the project name, the query or the user's e-mail at info or above in the audit path. Log user ids only
  (CLAUDE.md rule on refused users applies in spirit to everyone here).
- The `error` column holds the distributor error code or the exception class name, never a message that could contain
  a token, key or URL with credentials.
- The audit tables are never returned by `list_distributors`, the Status tab or `/actuator`.
- Auditor access is a group decision of the organisation (D6); no group configured means no web access.

## 9. Tests

Add or extend, all under `./mvnw -q verify` (Testcontainers):

1. `ProjectNameTest`: trim, collapse, length limit, control characters, key in lower case, blank to null.
2. `QueryAuditRepositoryTest` (Postgres): insert, batch insert with `batch_id`, `user_projects` upsert counts and
   `last_seen_at`, null project skips the register, purge by retention leaves `user_projects` alone.
3. `QueryAuditServiceTest` (unit, `TestWiring`): entries built from a `SearchResponse` and a batch; a repository
   exception is swallowed and counted; `enabled=false` writes nothing.
4. `McpToolsIntegrationTest`: `project` appears in the three tool schemas as optional with its description; the
   `search_parts` description stays under 2,700 characters; a call with a bearer token writes one row with the right
   `user_id`, `token_id`, `client_id`, `channel=mcp`, `project`; the response echoes `project`.
5. `PartsApiTest`: `project` on search, batch (one row per query, same `batch_id`) and lookup (404 still recorded);
   invalid project gives 400; with `require-project=true` a missing project gives 400.
6. Web: the search page renders the field and records `channel=web`.
7. Cache isolation: the same query with two different projects is one cache entry (`cached_searches` row count and
   `cache: "hit"` on the second call). This guards D7.
8. `CachePreservationMigrationTest` still green with V17.
9. `Metric` documentation test and the DESIGN.md table tests still green.
10. Golden tests (`ConstraintGoldenTest`, `ExtractionGoldenTest`) must not change. If they do, something leaked into
    the search pipeline: fix that, do not recapture.

End to end: add `project` to one call in `scripts/e2e/kina_e2e.py` (mcp and rest suites) and assert the echo.

## 10. Documentation to update (same commits as the code)

- `docs/DESIGN.md`: 3.1 (request shape note: project travels beside the request), 4 (tool parameters, response field),
  5 (REST parameters, audit endpoints in phase 2), 6 (principal in MCP tools, auditor role), 3.7 (two counters),
  8 (V17), 10 (config), and a new short section "Audit log".
- `docs/API.md`: `project` on every search and lookup form; response field.
- `docs/OPERATIONS.md`: "Audit log" (section 7, phase 1), and the reader group setup in "Authentik setup" (phase 2).
- `docs/CONFIGURATION.md`, `.env.example`, `README.md` (one line in the feature list).
- `CLAUDE.md`: module map row for `audit`, migration range V1 to V17, a rule: "`project` never reaches cache keys,
  parsing or ranking; audit writes never fail a request".
- Plain language, short sentences, no em-dashes.

## 11. Order of work

1. Spike 5.3 (principal inside MCP tools), with its test.
2. `ProjectName`, `V17`, repository and its tests.
3. `QueryAuditService`, config, metrics.
4. Wire MCP, REST, web; response echo; tests 4 to 7.
5. Docs; `./mvnw -q verify` green, warning-free; e2e against a compose stack.
6. Commit (no `Co-Authored-By` trailer). Release as v0.17.0 per the usual flow.
7. Phase 2 (auditor role, `/audit` tab, REST audit endpoints) as a follow-up commit.

## 12. Acceptance

- A Claude conversation that calls `search_parts` with `project: "PSU-48V rev B"` produces one `query_audit` row with
  the user's id and that project, and a `user_projects` row (`psu-48v rev b`) with `requests = 1`; a second call
  raises it to 2.
- The same search without a project still works, is audited with a null project, and returns identical parts.
- Breaking the database connection for the audit insert does not fail the search; `kina_audit_write_failures_total`
  goes up.
- The OPERATIONS.md SQL lists users per project and projects per user.
