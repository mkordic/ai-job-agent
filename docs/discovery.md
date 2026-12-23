# M1.3 real job discovery

## Behavior

A signed-in user stores up to five search terms and up to thirty excluded terms. Each search term is one source query. Discovery stays idle until the user adds a term. The country of residence from the M1.2 profile drives location eligibility. [OpenAPI](../contracts/openapi.yaml)

| Route | Purpose |
| --- | --- |
| `GET/PUT /v1/me/search-preferences` | Read or replace search and excluded terms. Terms are 2–60 trimmed characters with a letter or digit. Case-insensitive duplicates are rejected. |
| `POST /v1/me/discovery-runs` | Queue an on-demand run. An active run is returned instead of a second one. HTTP 409 means the user has no search terms. |
| `GET /v1/me/discovery-runs/latest` | Status, trigger and summary of the latest scheduled or on-demand run. |
| `GET /v1/me/jobs?view=inbox\|filtered` | Unexpired postings for this user, newest first, with keyset pagination and filter reasons. |

The worker schedules a run for every user with search terms when the last run was requested more than `DISCOVERY_INTERVAL_MINUTES` ago (default 60, minimum 15). A run executes each term against each connector with keyword search, upserts postings into the shared catalog, classifies them for the requesting user and records a summary.

The Android and iOS clients share three tabs. Inbox has "Find jobs now", manual refresh and the latest run status. Filtered lists blocked jobs with their reasons. Profile holds the M1.2 profile, the search preferences and sign-out. Each job card shows salary with currency and period, location restrictions (more than five countries are counted and open on request), reasons, a visible "Source: Himalayas" link and an "Apply on source" button. Links open only over HTTPS.

## Design decisions

| Area | Decision |
| --- | --- |
| Task queue (ADR-005) | Table `task` with priority, `run_at` scheduling, leases with owner fencing, heartbeats every third of the lease, bounded attempts with exponential backoff capped at one hour, `Retry-After` support, lease recovery and an idempotency key unique while pending or running. Claims use `FOR UPDATE SKIP LOCKED` and only take kinds the worker has handlers for, so an older worker never fails a newer task kind. A source rate limit defers the task without spending an attempt for up to six hours. A failed heartbeat is logged and does not abort the handler. User-owned tasks carry `user_id`, and run status is read only by owner. |
| Processes (ADR-001) | One artifact with `APP_ROLES=api`, `worker` or both (default both for a direct run). Compose runs `backend` (api) and `worker` as separate containers. The worker also runs lease recovery, expiry purge and scheduling every minute. |
| Connector port (ADR-007) | `JobSource` declares capabilities, request spacing and source cache freshness. `ConnectorRegistry` runs every keyword-search connector. Connectors return the canonical `SourceJob` after validation. |
| Source data validation | Untrusted records are validated one by one. HTTPS-only application and source links, required title, company, guid and publication time, length limits, plain text extracted from HTML with jsoup, bounded lists, a 4 MiB response limit and no redirects. Invalid records are counted and skipped. Expired records are not imported. |
| Compensation provenance | Salary is kept only when an amount, ISO currency and the source's period are consistent. It keeps the source period (hourly, monthly, annual and others) and provenance `listing`. Anything else stays unknown and yields a non-blocking `salary_undisclosed` note. |
| Deduplication | Layer 1: unique source and source job id. Layer 2: one record per guid within a page. Layer 3: the same company slug and normalized title across postings; the earliest active posting stays canonical and later ones are filtered as `duplicate`. When a canonical posting is removed, its duplicate becomes canonical. |
| Incremental discovery | `discovery_cursor` keeps the newest publication time and last fetch per user, source and query (term plus country). Queries inside the source cache window are skipped. Paging stops at an empty page, a page with only known postings or three pages. A run classifies imports before advancing the cursor, so a crash repeats work instead of losing it. |
| Filtering | Deterministic rules: `excluded_term` (whole-word, case-insensitive, names the field), `location_not_eligible` (all restrictions map to ISO codes and exclude the user's country), `duplicate`. Non-blocking notes: `location_unknown` (no country in profile, or an unrecognized restriction such as "Europe") and `salary_undisclosed`. |
| Reclassification | Each inbox entry stores a digest of posting content, duplicate link, excluded terms and country. Listing reclassifies stale entries, so preference, profile, posting and duplicate changes apply without a new run. Entries are written with one statement per 1,000 rows. |
| Rate limiting (ADR-004) | Redis `SET NX PX` spacing per source shared by all workers: one Himalayas request per 3 seconds. HTTP 429 pauses the source for `Retry-After` (default one minute) and the task is deferred until then. A worker waits at most 30 seconds for a slot. |
| Storage | Public postings are shared across users. Inbox entries, cursors, preferences and tasks belong to one user and cascade with the account. HikariCP pools up to six connections per process. The server ends statements after 60 seconds; the client socket timeout is 120 seconds so migrations and maintenance are not cut off. |

## Himalayas compliance

The connector calls `GET https://himalayas.app/jobs/api/search?q=…&country=…&sort=recent&page=…` anonymously from the backend only. The API documentation and terms (clauses 30A and 113) permit a personal agent using the documented API within its rate limits. [API](https://himalayas.app/api) · [Terms](https://himalayas.app/terms)

| Requirement | Implementation |
| --- | --- |
| Apply with the supplied `applicationLink` | Stored unchanged and exposed as `applicationUrl`. Clients open it for every apply action. |
| Credit Himalayas with a visible link | Every card carries `source.name` and the listing guid URL. |
| Show jobs only in apps we operate | The API serves only authenticated users of this app. There is no feed or export. |
| Cache, stay within limits, remove expired jobs | One request per 3 seconds, at most 3 pages per query and no query repeated inside 55 minutes. Expired postings are hidden immediately and deleted by the worker every minute. |

Passing the user's country to the source lets Himalayas exclude ineligible jobs before they count against the request budget. The local location rule still checks every posting.

## Verification on 2026-12-04

| Command from repository root | Result |
| --- | --- |
| `backend/gradlew -p backend build installDist -PwithMobileContract=true --offline` | Passed 31 tests and skipped the opt-in live test. New suites: task queue (10, including kind filtering, deferral and heartbeat failure), Himalayas connector against a loopback fixture server (3), filter rules and country names (6), discovery end-to-end (3) and the extended mobile loopback test (1). The suites use real embedded PostgreSQL 17.12 and Redis 7.4.1. |
| `backend/gradlew -p backend test -PliveHimalayas=true --tests '*LiveHimalayasSmokeTest'` | **Live service.** One anonymous request for "android developer" with country RS returned 20 valid records. All were imported and classified: 17 inbox, 3 filtered by excluded terms "fintech" and "banking", 7 with disclosed salary including hourly USD ranges. |
| `mobile/gradlew -p mobile :shared:testAndroidHostTest :androidApp:assembleDebug --rerun-tasks --offline` | 48 tasks executed. 13 host tests passed (account, health, jobs client, formatting). The debug APK passed apksigner verification. |
| `mobile/gradlew -p mobile :shared:compileKotlinIosSimulatorArm64` | Shared Kotlin, including the new screens, compiled for the iOS simulator. Framework linking and the Xcode app build still need full Xcode. |
| Installed distribution with `APP_ROLES=api,worker` against disposable PostgreSQL and Redis | **Local process**, repeated after the code review. Flyway applied V1–V3 on an empty database, the worker started, the listener bound only to 127.0.0.1, readiness returned 200, jobs and discovery routes returned 401 without a session and the unconfigured Google exchange returned 503. An invalid `DISCOVERY_INTERVAL_MINUTES` stops startup with a message naming the setting. |
| `openapi-spec-validator contracts/openapi.yaml` and `docker-compose config --quiet` | Contract 0.3.0 and the Compose file with the separate worker validated. Containers were not started; this Mac has no Docker Engine. |

End-to-end assertions with two users and one shared posting: each user lists only postings found by their own queries; a `userId` query parameter is ignored; the shared posting is stored once and classified separately for each user; runs and preferences are per user. The fixture also verifies incremental paging (3, then 0 inside the cache window, then 2 and 1 requests), deduplication, reclassification after preference and country changes, expiry hiding and purge, scheduling, pagination, input validation, HTTP 429 back-off shared through Redis and lease recovery.

Not verified: the UI on an Android device or emulator and on iOS, real Google sign-in, Compose containers and a long-running worker against the live source.

## Open questions for the Product Owner

1. Source terms require removing expired jobs. The worker deletes expired postings and their inbox entries. Later application tracking must keep its own snapshot of an application. Since 2026-12-23 the user's own record keeps a [minimal snapshot](opportunities.md#what-is-kept-after-a-posting-expires); the terms do not address such a record.
2. Live search for "android developer" also returned AI-training gigs and a DevOps role. Himalayas offers `ai_training=hide`. Should that be a default preference, or should relevance wait for M1.4 AI matching?
3. Postings closed before their expiry date stay visible until expiry. Checking them through the single-job endpoint (HTTP 410) costs requests and is not implemented.
4. Anonymous Himalayas limits are undocumented. A free API key raises them to 60 requests per minute but needs an account, which requires your approval.
5. The iOS compile check downloaded the Kotlin/Native toolchain into `~/.konan` (about 1.3 GB, outside the repository). Keep it, delete it, or move it into a project-local `kotlin.native.home`.
