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
| 009 | Docker Compose and a private monorepo with independent builds, GitHub Actions and controlled deployment. First host is the spare laptop. Keep the backend portable to cloud infrastructure. |

## Milestone boundaries

| Phase | Outcome |
| --- | --- |
| M1.0 | Local preflight and outstanding checks requiring physical or authorized Linux access. |
| M1.1 | Reproducible builds, HTTP contract, mobile hosts, storage, migrations, health probes and local verification. |
| M1.2 | Verified identity, application sessions, tenant isolation and editable profile. |
| M1.3 | First real connector, durable worker execution, incremental import, deduplication and filtering reasons. |
| M1.4 | Budgeted AI matching, deterministic result validation and financially informed ranking on both clients. |
| M1.5 | Controlled deployment on the verified host and dogfooding with real listings. |

M1 ends with autonomous real-job discovery and ranked results on Android and iOS. Automatic application submission, all 21 platform integrations, full browser automation, email, push notifications and the complete application engine are outside M1.

## Foundation decisions and open questions

- Ktor CIO serves two anonymous status endpoints. Flyway applies migrations before the listener starts. The first table allocates application-owned UUIDs for future user records. Identity mappings, sessions, user-owned resources and queue tables belong to their feature slices.
- Kotlin/JVM 21 for the backend and JDK 17 for Android. Each Gradle 8.13 wrapper pins its distribution checksum. The mobile build has a shared UI/client library, a small Android host and an Xcode host with direct framework integration. [KMP compatibility](https://kotlinlang.org/docs/multiplatform/multiplatform-compatibility-guide.html) · [Xcode integration](https://kotlinlang.org/docs/multiplatform/multiplatform-direct-integration.html)
- Local Compose uses a persistent database and an expendable Redis cache. The backend database role can migrate its schema and has no cluster administration privileges. Generated local database passwords live in an owner-readable, Git-ignored environment file. Production secret provisioning, master-key storage, backups and rotation require a deployment decision.
- A single anonymous Himalayas request returned one record with a GUID, application link and continuation cursor. It is a viable M1.3 candidate. Preserve attribution and the original application link, honor expiry and rate limits, and evaluate retention before enabling continuous import. [API](https://himalayas.app/api) · [Terms](https://himalayas.app/terms)
- Google's public OIDC discovery document resolved. M1.2 needs private Android, iOS and server client registrations, an audience allowlist and a session policy. Validate signature, audience, issuer and expiry on the server and key external identities by issuer and subject. Native sign-in remains to be exercised. [Discovery](https://accounts.google.com/.well-known/openid-configuration) · [Verification](https://developers.google.com/identity/gsi/web/guides/verify-google-id-token)
- Caddy supports reverse proxying and automatic TLS. Domain ownership, DNS, NAT and permitted exposure must be established during deployment preflight. The local stack binds only to loopback. [Caddy HTTPS](https://caddyserver.com/docs/automatic-https)
- The AI provider, models, user-approved hard budget, ranking weights and missing-salary policy remain open. No provider account or paid resource is needed for M1.1.
