# Product and architecture

The first user is a mobile developer seeking international remote employment and freelance contracts. Financial potential is a high-priority ranking signal. Keep salary currency, period and source evidence with the amount. The initial profile describes preferences and supplies no verified CV claims.

The product supports continuous and on-demand discovery from public, authenticated and personalized sources. Match must-have, nice-to-have and flexible criteria, retain filtering reasons in the Job Inbox and prioritize opportunities. Later workflows cover AI-assisted profiles, CV variants, application preparation, screening answers, human review, selective autonomy and email-assisted status tracking. Preserve opportunities that require paid applications for later review. Any application sent by the agent must cost zero money and credits.

## Accepted decisions

| ADR | Decision |
| --- | --- |
| 001 | Modular monolith with separate background workers. Keep transport, use cases and infrastructure boundaries explicit. |
| 002 | Kotlin and Ktor backend. Python workers can be introduced for a demonstrated need. |
| 003 | Kotlin Multiplatform and Compose Multiplatform for Android and iOS. Web follows later. |
| 004 | PostgreSQL for durable data. Redis for caching and rate limiting from the outset. |
| 005 | PostgreSQL durable priority queue with scheduling, leases, heartbeat, retries, recovery and idempotency. Redis Streams dispatch remains optional. |
| 006 | Workflow-driven custom AI engine with constrained autonomy and direct provider adapters, optional LangChain4j inside an adapter. Support multiple BYOK providers with explicit financial limits. |
| 007 | Capability-based connector registry, API-first. REST, RSS, MCP and permitted browser automation map to a canonical job model with incremental discovery and layered deduplication. |
| 008 | Federated identity with application-owned sessions. Encrypt credentials in PostgreSQL via a secret service using a separately held master key. Deployment topology includes a reverse proxy and explicitly approved port forwarding. |
| 009 | Docker Compose and a monorepo with independent builds, GitHub Actions and controlled deployment. The owner made the repository public on GitHub on 2026-12-09; which runners CI uses is [open](deployment.md#open-questions-and-blockers-for-the-product-owner). First host is the spare laptop. Keep the backend portable to cloud infrastructure. |

## Milestone boundaries

| Phase | Outcome |
| --- | --- |
| M1.0 | Local preflight and outstanding checks requiring physical or authorized Linux access. |
| M1.1 | Reproducible builds, HTTP contract, mobile hosts, storage, migrations, health probes and local verification. |
| M1.2 | Verified identity, application sessions, tenant isolation and editable profile. |
| M1.3 | First real connector, durable worker execution, incremental import, deduplication and filtering reasons. |
| M1.4 | Budgeted AI matching, deterministic result validation and financially informed ranking on both clients. |
| M1.5 | Controlled deployment on the verified host and dogfooding with real listings. |
| M2, first part | Save, shortlist and dismiss, and applications tracked by hand in a record that outlives the posting. |

M1 ends with autonomous real-job discovery and ranked results on Android and iOS. Automatic application submission, all 21 platform integrations, full browser automation, email, push notifications and the complete application engine are outside M1.

## Foundation decisions and open questions

- Ktor CIO serves two anonymous status endpoints. Flyway applies migrations before the listener starts. The first table allocates application-owned UUIDs for future user records. Identity mappings, sessions, user-owned resources and queue tables belong to their feature slices.
- Kotlin/JVM 21 for the backend and JDK 17 for Android. Each Gradle 8.13 wrapper pins its distribution checksum. The mobile build has a shared UI/client library, a small Android host and an Xcode host with direct framework integration. [KMP compatibility](https://kotlinlang.org/docs/multiplatform/multiplatform-compatibility-guide.html) · [Xcode integration](https://kotlinlang.org/docs/multiplatform/multiplatform-direct-integration.html)
- Local Compose uses a persistent database and an expendable Redis cache. The backend database role can migrate its schema and has no cluster administration privileges. Generated local database passwords live in an owner-readable, Git-ignored environment file. Production secret provisioning, master-key storage, backups and rotation require a deployment decision.
- M1.3 discovers real jobs through the Himalayas search API. A PostgreSQL task queue runs scheduled and on-demand discovery per user in a separate worker role. Postings are validated, deduplicated in a shared catalog, classified per user with deterministic reasons and removed after source expiry. Redis spaces source requests across workers. [Implementation, compliance and verification](discovery.md) · [API](https://himalayas.app/api) · [Terms](https://himalayas.app/terms)
- M1.2 exchanges verified Google ID tokens for opaque 24-hour application sessions. A unique issuer and subject identify an account. SQL scopes profile access to an active session. Native sign-in still needs private OAuth registrations and an on-device check. [Implementation and verification](identity-profile.md)
- Caddy supports reverse proxying and automatic TLS. Domain ownership, DNS, NAT and permitted exposure must be established during deployment preflight. The local stack binds only to loopback. [Caddy HTTPS](https://caddyserver.com/docs/automatic-https)
- M1.4 assesses inbox jobs against the user's own criteria with Anthropic Claude and the user's own API key (BYOK). Keys are encrypted with a separately held master key. A per-user monthly limit is enforced by reserving each call's maximum cost before it is sent. Model output is validated deterministically: verdicts need verbatim quotes, extracted salaries need quoted amounts and the score is computed by the service. The inbox ranks by score on both clients. [Implementation, decisions and verification](matching.md)
- M1.5 prepares the self-hosted deployment: a production Compose overlay with Caddy as the only public entry point, restart policies, memory limits sized for the 8 GB laptop, log rotation and a backend health check. A required allowlist of verified Google addresses enforces the single-user launch on the server. The mobile apps take the backend address at build time. Host scripts inspect the laptop read-only, deploy committed code with a prior backup and readiness check, and back up and restore PostgreSQL. Host changes, port forwarding, DNS and publishing wait for explicit approval. Until the laptop is ready, `scripts/local-stack` runs the stack on the development Mac without Docker, and the Android phone reaches it through `adb reverse`. [Runbook, decisions and verification](deployment.md)
- M2 starts with the user's own decisions. One record per user and source posting holds a decision, an application status set by hand and their dated history. It refers to the posting by source identity instead of a foreign key, so it survives the purge of expired postings with a minimal snapshot. Dismissed jobs leave the inbox and the AI matching queue. Nothing submits an application. [Implementation, retention and verification](opportunities.md)
- Open questions: [M1.3 discovery](discovery.md#open-questions-for-the-product-owner) · [M1.4 matching](matching.md#open-questions-for-the-product-owner), including the default model, the dogfooding budget, approval of a live API check and the ranking weights · [M1.5 deployment](deployment.md#open-questions-and-blockers-for-the-product-owner) · [M2 opportunities](opportunities.md#open-questions-for-the-product-owner).
