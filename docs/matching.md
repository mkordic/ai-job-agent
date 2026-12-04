# M1.4 AI matching and ranking

## Behavior

A signed-in user writes up to twelve criteria in their own words, marks each as must-have or nice-to-have and may set a minimum salary with currency and period. They choose a Claude model, set a monthly spending limit in USD and store their own Anthropic API key. The worker then assesses inbox jobs against the criteria with that key and ranks the inbox. [OpenAPI 0.4.0](../contracts/openapi.yaml)

| Route | Purpose |
| --- | --- |
| `GET/PUT /v1/me/matching-profile` | Read or replace criteria (3–160 trimmed characters, at most 12, case-insensitive duplicates rejected) and the optional salary expectation (1 to 100 million, ISO 4217 currency, hourly to annual period). |
| `GET/PUT /v1/me/ai-settings` | Provider, model and monthly limit (0.01–1000 USD with at most two decimals, or null to turn AI off). The response also carries key status, this month's usage and the model price list. |
| `PUT/DELETE /v1/me/ai-key` | Store or remove the user's API key. The key is write-only. Responses carry only its status and last four characters. HTTP 503 means the server has no `SECRETS_MASTER_KEY`. |
| `POST /v1/me/matching-runs` | Queue an on-demand run. HTTP 409 returns a Problem with `matching_profile_empty`, `ai_not_configured`, `key_missing`, `key_rejected` or `key_unreadable`. |
| `GET /v1/me/matching-runs/latest` | Status, trigger and summary: assessed, not assessable, still waiting, budget exhausted and cost. |
| `GET /v1/me/jobs?sort=rank\|recent` | `rank` (default) lists the best score first and unassessed jobs last; `recent` keeps M1.3's newest-first order. Each card carries `match`. Cursors are bound to their order. |

A discovery run that succeeds queues a matching run for the same user when matching is set up. A run assesses up to 20 unassessed inbox jobs, newest first, and reports how many still wait. Each assessment is stored with a hash of the posting content and the matching context (prompt version, criteria and salary expectation). A change to either makes the assessment stale: the job is shown unranked until the next run assesses it again. Changing the model keeps existing assessments.

The mobile clients gain a Matching tab with the criteria editor, salary expectation, model choice with list prices, monthly limit, usage, key status and a masked key field. The Inbox has "Rank with AI", the latest ranking status and a Best match / Newest order switch. A job card shows the score, every criterion with its verdict and quoted evidence, the model and time of the assessment, a note when the description was shortened and, when the listing has no salary, compensation read from the posting with its quote. An unmet must-have moves a job to Filtered with the quote that shows it.

## Design decisions

| Area | Decision |
| --- | --- |
| Provider adapter (ADR-006) | Anthropic through the official Java SDK `com.anthropic:anthropic-java` 3.17.0, used only inside `ai/anthropic`. The domain sees the `AiProvider` and `AiSession` ports. Each run opens a client with the user's key and an explicit base URL, so ambient `ANTHROPIC_*` settings are never used. SDK retries are off; the task queue owns retries. Timeout 120 seconds. |
| Request | One Messages API call per job with structured output (JSON schema), effort `low` and no explicit thinking or sampling parameters. The instructions and criteria are a stable prefix marked for prompt caching; the posting follows inside a `<posting>` envelope. The description is cut at 16,000 characters on a word boundary and the assessment records `inputTruncated`. Output is capped at 4,096 tokens. |
| Untrusted input | Posting text cannot close or open its envelope or the criteria block; such tags are neutralized. The instructions tell the model that the posting is data. |
| Deterministic validation | Output that is not valid JSON, misses a criterion, repeats one or names an unknown id is rejected whole and the job becomes `not_assessable`. A `met` or `not_met` verdict needs a verbatim quote of at most 300 characters that occurs in the posting after Unicode and whitespace normalization; otherwise the verdict becomes `unknown`. A refusal or truncated reply is `not_assessable`. Assessments that cannot be made are not retried until the posting or the criteria change. |
| Compensation provenance | Listing compensation always wins. When the listing has none, the model may extract it; it is kept only if the quote contains every amount, the currency is a valid ISO code and the range is ordered. It carries provenance `ai_extracted` and the quote. The model never estimates a salary and nothing is converted between currencies. |
| Score | Computed by the service, never by the model: the share of weight met, where a must-have weighs 3, a nice-to-have 1 and a salary at or above the expectation 2. Unknown adds nothing. Salaries are compared only in the same currency after annualizing (2080 hours, 52 weeks, 26 fortnights, 12 months), using the maximum of the range. A salary below the expectation is a non-blocking `salary_below_expectation` note. An unmet must-have blocks the job with `must_have_not_met`. |
| Budget ledger | Monthly limits are per user and per UTC calendar month. Before each call the service reserves the maximum possible cost under a row lock on the user's settings, so concurrent runs cannot exceed the limit. The maximum assumes every input token at the cache-write price (UTF-8 bytes plus a 4,000-token margin) and the full output cap. After the call the reservation settles to the cost computed from reported usage and list prices. Errors the provider does not bill release it. Timeouts, dropped connections and other unknown outcomes are charged at the reserved maximum. Reservations older than 30 minutes are closed as abandoned at the maximum. Settled amounts are kept in micro-USD and rounded up. |
| Model and prices | Opus 5.5, Sonnet 5.5 and Haiku 5.5 with list prices as of 2026-11-03: input / output / cache read / cache write per million tokens of $4 / $20 / $0.20 / $5, $2 / $10 / $0.10 / $2.50 and $0.10 / $0.50 / $0.01 / $0.125. Haiku is limited to 100,000 input tokens so that one price tier applies. The default is Opus 5.5. With Opus the reservation for a long posting is about $0.20; the settled cost of a typical posting is estimated at a few cents (not measured against the live API). |
| Failures | Rate limits defer the task until `Retry-After`. Overload and server errors retry with back-off, at most four attempts. A rejected key (HTTP 401) is marked `rejected` and stops matching until the user stores a new key. Other rejected requests, including the provider's own spend limit, fail the run. Budget exhaustion ends the run normally and is shown in its summary. |
| Secrets (ADR-008) | Keys are encrypted with AES-256-GCM under `SECRETS_MASTER_KEY` (32 bytes, base64). The associated data binds a ciphertext to its user and provider, so a copied row cannot be opened for another user. A key id detects a changed master key; affected keys report `unreadable` and must be stored again. Plaintext buffers are cleared after use, request bodies redact the key in `toString` and logs never contain it. Without a master key the API refuses to store keys and AI matching stays off; a malformed master key stops startup. |
| Storage | Migration V4 adds `matching_profile`, `ai_settings`, `api_credential`, `ai_spend` and `job_match`. All rows belong to one user and cascade with the account. Spend rows survive the deletion of a job. |
| Isolation | Every route derives the user from the session. Runs, keys, spend and assessments are scoped to that user. Tests cover two users with separate keys, budgets, profiles and rankings over one shared posting. |

## Local setup

`scripts/init-local-env` now also generates `SECRETS_MASTER_KEY`. It never changes existing values, so running it again on an existing .env only appends the missing key. Compose passes the key to the API and the worker. Keep it for the lifetime of the database volume: replacing it makes stored API keys unreadable.

## Verification on 2026-12-04

| Command from repository root | Result |
| --- | --- |
| `backend/gradlew -p backend build installDist -PwithMobileContract=true --offline` | Passed 54 tests and skipped the opt-in live Himalayas test. New suites: secret box (3), costs and limits (5), validation, scoring and prompt rules (7), Anthropic adapter (4), matching end-to-end (3) and the extended mobile loopback test (1). They run against embedded PostgreSQL 17 and Redis. |
| `backend/gradlew -p backend build --offline` | The backend builds and tests standalone without the mobile sources. |
| Anthropic adapter test | **Simulated.** The real SDK sends requests to a loopback stand-in of the Messages API. It checks the request body (model, output cap, structured-output schema, effort, cache marker only on the criteria block, no sampling or thinking parameters), that the user's key is sent as `Authorization: Bearer` with no other credential, usage parsing, refusal and truncation, error mapping and that the SDK does not retry. No request reached Anthropic. |
| Matching end-to-end test | **Scripted provider.** Two users over HTTP with PostgreSQL: ranking, recent order, filtering by an unmet must-have, rejection of an invented quote, a refusal stored as not assessable, a stale assessment after a profile change, a matching run queued after discovery, 20 concurrent reservations against one limit, abandoned reservations, a new month, rate limiting, unknown outcomes charged at the maximum, a rejected key and input validation. |
| `mobile/gradlew -p mobile :shared:testAndroidHostTest :androidApp:assembleDebug --offline` | Passed 21 host tests, including the new matching client (2) and formatting and input parsing (6 new). The debug APK built. Run with `GRADLE_USER_HOME=.local/gradle`, where the offline Android toolchain is cached. |
| `mobile/gradlew -p mobile :shared:compileKotlinIosSimulatorArm64` | The shared code, including the Matching screens, compiled for the iOS simulator. |
| Installed distribution with `APP_ROLES=api,worker` against disposable PostgreSQL and Redis | **Local process.** Flyway applied V1–V4 on an empty database. The listener bound only to 127.0.0.1 and readiness returned 200. All new routes and `GET /v1/me/jobs?sort=rank` returned 401 without a session. Without `SECRETS_MASTER_KEY` the process warned and kept running; with a valid key it started without the warning and the key did not appear in the log; a malformed key stopped startup with a message that names the setting but not the value. |
| `openapi-spec-validator contracts/openapi.yaml` and `docker-compose config --quiet` | Contract 0.4.0 validated after four descriptions that YAML had split at commas were rewritten. Compose validated and passes `SECRETS_MASTER_KEY` to both services. Containers were not started; this Mac has no Docker Engine. |
| `scripts/init-local-env` on a scratch copy | Created a new .env with mode 0600 and three values, left a complete file unchanged and appended only `SECRETS_MASTER_KEY` to an M1.3-style file. The repository's .env was not changed. |

Not verified: a call to the live Anthropic API (it needs your key and spending approval), the new screens on an Android device, emulator or iOS simulator, real Google sign-in and Compose containers.

## Open questions for the Product Owner

These defaults were chosen so that work could continue. Each one is easy to change.

1. **Provider and default model.** Anthropic is the only provider and Opus 5.5 is the default. Sonnet 5.5 costs half and Haiku 5.5 a fortieth. Should a cheaper model be the default, and is a second provider needed in M1?
2. **Budget.** There is no default limit: AI stays off until you enter one, and the hard cap is $1,000 per month. What limit do you want for dogfooding? A live check needs your Anthropic key and your approval to spend.
3. **Live verification.** The SDK's request shape and authentication header were checked only against a loopback stand-in. Approve one live call (a few cents at most) to confirm them against the real API?
4. **Key check.** Keys are checked only for format when stored. A rejected key is detected on the first real call. A free verification call when storing would need its own decision.
5. **Run size and triggers.** A run assesses at most 20 jobs and starts after discovery or on demand, not after a criteria change. Is that the right trade between freshness and cost?
6. **Ranking weights.** Must-have 3, nice-to-have 1, salary 2, with unknown adding nothing. Should missing salaries count against a job, and should listing salary count more than an extracted one?
7. **Currency.** Salaries in another currency are never compared or converted. Should a dated exchange-rate source be added?
8. **Refusals.** Server-side fallbacks after a refusal are off to keep the cost bound simple; refused jobs become not assessable. Keep that?
9. **Prices.** List prices are compiled into the service. The ledger is an estimate; your Anthropic invoice is authoritative. Should prices become configurable without a release?
10. **Master key.** Production storage, backup and rotation of `SECRETS_MASTER_KEY` belong to the M1.5 deployment decision. Rotation currently requires users to store their keys again.
