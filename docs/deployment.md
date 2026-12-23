# M1.5 deployment and dogfooding

M1.5 runs the stack on the spare laptop and uses it daily with real listings. This milestone adds the production configuration, the access restriction, the build-time API address of the mobile apps and the host scripts. Steps that change the laptop, the router, DNS or a remote repository wait for the Product Owner's explicit approval; each one is marked below.

## Topology

```text
phone ──HTTPS──▶ router ──(approved port forwarding 80, 443)──▶ laptop, Linux
                                                                 └─ Docker Compose
                                                                    caddy :80 :443 ──▶ backend :8080 ──┐
                                                                    worker ─────────────────────────────┤
                                                                    postgres, redis (internal network) ◀┘
```

Caddy is the only service that listens beyond the host. It obtains and renews the certificate for `PUBLIC_HOSTNAME`, forwards `/v1/*`, `/health/live` and `/health/ready` to the backend and answers everything else with 404. The backend also stays bound to `127.0.0.1:8080` on the host for local checks. PostgreSQL and Redis are reachable only on the internal Compose network. [Caddyfile](../infra/caddy/Caddyfile) · [production overlay](../compose.prod.yaml)

| Service | Memory limit | Restart | Notes |
| --- | --- | --- | --- |
| caddy | 128 MiB | unless stopped | Admin API off, request bodies up to 64 KB, HSTS, JSON access log with credentials redacted |
| backend | 640 MiB | unless stopped | JVM heap 384 MiB, health check on `/health/ready`, requires `SIGN_IN_ALLOWLIST`, `GOOGLE_SERVER_CLIENT_ID`, `SECRETS_MASTER_KEY` |
| worker | 512 MiB | unless stopped | JVM heap 256 MiB, requires `SECRETS_MASTER_KEY` |
| postgres | 1 GiB | unless stopped | Named volume in Docker's data directory |
| redis | 160 MiB | unless stopped | Cache only, 96 MB, no persistence |

The limits add up to about 2.5 GiB of the laptop's 8 GiB. Every service writes JSON logs that Docker rotates at 5 × 10 MB. With Docker enabled at boot, the restart policy brings the stack back after a power loss.

## Access

The production overlay refuses to start without `SIGN_IN_ALLOWLIST`, a comma-separated list of Google addresses. `POST /v1/sessions/google` then opens a session only when the token's email is on the list and Google vouches for its current owner: a verified Gmail address, or a verified Google Workspace account whose hosted domain (`hd`) is the address's domain. Otherwise it answers HTTP 403 and creates no account. Other addresses are refused even when Google once verified them, because they may have changed hands since. [Google guidance](https://developers.google.com/identity/gsi/web/guides/verify-google-id-token) Accounts are still identified by Google's issuer and subject, and the address is neither stored nor logged. Without the setting, for local development and tests, every Google account can sign in and the API logs a warning. Removing an address stops new sign-ins; sessions already issued end within 24 hours. Contract 0.5.0 documents the 403.

The publishing status "Testing" in Google Auth Platform is not a second gate for this app. Google exempts apps that request only the basic Sign in with Google scopes (openid, email, profile) from the test-user list, so any Google account can obtain a token for the client. `SIGN_IN_ALLOWLIST` is the only restriction. [Manage app audience](https://support.google.com/cloud/answer/15549945)

## Mobile builds

The apps read the backend address at build time. The default stays `http://localhost:8080` for development through `adb reverse` or the iOS simulator.

```sh
(cd mobile && ./gradlew :androidApp:assembleDebug -PapiBaseUrl=https://YOUR_HOSTNAME -PgoogleServerClientId=YOUR_WEB_CLIENT_ID)
```

The Android build accepts only `https://` addresses, or `http://localhost` for development, and fails otherwise. The release network policy permits no cleartext traffic. On iOS, set `JOB_AGENT_API_SCHEME = https` and `JOB_AGENT_API_HOST = YOUR_HOSTNAME` in the Git-ignored `mobile/iosApp/GoogleSignIn.local.xcconfig`; the value is split because xcconfig treats `//` as a comment.

## Steps

| # | Step | Who | Approval |
| --- | --- | --- | --- |
| 1 | Boot the existing Linux installation, copy the repository there and run `scripts/host-preflight`. It only reads: OS, memory, disks, Docker, listeners, firewall, lid and suspend settings, boot entry and the names in .env. | Owner, or Claude over SSH if you provide access | None, read-only |
| 2 | Install Docker Engine with the Compose plugin (2.20 or newer), enable it at boot and give the deployment user access. | Owner | System change |
| 3 | Keep the laptop running: ignore the lid on external power, disable suspend, make Linux the default boot entry and, if the firmware offers it, power on after AC loss. Windows and all partitions stay as they are. | Owner | System change |
| 4 | Bring the code to the host. Either a private GitHub repository or a `git bundle` copied over the LAN or USB, which publishes nothing. | Owner decides | Push needs approval |
| 5 | Run `scripts/init-local-env`, then add `GOOGLE_SERVER_CLIENT_ID`, `PUBLIC_HOSTNAME`, `SIGN_IN_ALLOWLIST` and `BACKUP_DIR` from [.env.example](../.env.example). Copying the example first also works: it leaves the generated secrets to the script. Store a copy of `SECRETS_MASTER_KEY` outside the laptop, for example in your password manager. | Owner | None |
| 6 | Create the Google OAuth clients: a web client whose ID is the token audience, an Android client with the SHA-1 of the signing certificate that builds the APK, and an iOS client. | Owner | None, free |
| 7 | Choose a hostname that resolves to the router's public address and check that the provider does not use CGNAT. A dynamic address needs a DNS updater. | Owner decides | Possible cost |
| 8 | Forward TCP 80 and 443 and UDP 443 on the router to the laptop. This creates the public listener. | Owner | Public port |
| 9 | Run `scripts/deploy` on the host. It requires a clean checkout and a complete configuration, backs up a running database, builds the image, starts the stack and waits until the backend reports ready. It records the revision in `.local/deployments.log`. If the stack does not start or the backend does not become ready, it prints the container status, recent logs and the rollback commands with the backup it just took. | Owner or Claude over SSH | Production deployment |
| 10 | Set `BACKUP_DIR` in .env to a directory on the existing HDD filesystem and schedule `scripts/backup-db --keep 14` daily with cron or a systemd timer. Run `scripts/restore-db --check` on the newest backup before you rely on it. | Owner | System change for the schedule |
| 11 | Build the apps with the production address, install them and run the dogfooding checklist. | Owner, Claude can build | None |

## Dogfooding on the Mac until the laptop is ready

Daily use can start before the laptop is prepared. `scripts/local-stack` runs the API and worker on the development Mac (Apple Silicon) with a persistent PostgreSQL 17 and Redis in `.local/dogfood`, taken from the binaries the backend tests already resolve. Nothing is installed system-wide. Every process listens on 127.0.0.1 only, and the phone reaches the API through `adb reverse` over USB or wireless debugging, so no port opens on the network. The PostgreSQL superuser and the application role authenticate with the passwords from .env, and the server has no Unix socket. The agent works only while the Mac is awake and the stack runs. Discovery follows `DISCOVERY_INTERVAL_MINUTES` during that time.

| # | Step | Who |
| --- | --- | --- |
| 1 | Run `scripts/init-local-env`. It adds missing secrets, including `SECRETS_MASTER_KEY`, and keeps existing values. | Owner or Claude |
| 2 | In the Google Cloud console, open Google Auth Platform for the project. Branding needs only the app name and user support email, and Audience stays "Testing" with user type "External". Under Clients, create a client of type "Web application" without JavaScript origins or redirect URIs, and a client of type "Android" for package `jobs.agent.android` with the SHA-1 of the debug certificate, which `mobile/gradlew -p mobile :androidApp:signingReport` prints under `Variant: debug`. The app sends the web client's ID; the Android client only registers the package and certificate. No billing account or free trial is needed. [Manage OAuth clients](https://support.google.com/cloud/answer/15549257) | Owner |
| 3 | Add the web client ID to .env as `GOOGLE_SERVER_CLIENT_ID`. Optionally set `SIGN_IN_ALLOWLIST` to your address. | Owner |
| 4 | Run `scripts/local-stack` and leave the terminal open. | Owner |
| 5 | Pair the phone with adb, then run `scripts/local-stack phone` in a second terminal. Repeat it after the phone reconnects, because adb drops the port forwarding. | Owner |
| 6 | Work through items 2 to 5 of the dogfooding checklist. Item 1 needs the public hostname. | Owner |

The local data stays in `.local/dogfood/postgres` until you delete that directory. It is separate from the Compose volume, and the backup scripts do not cover it. It does not move to the laptop. There you sign in again and enter criteria, the limit and the key again.

## Backups and recovery

`scripts/backup-db` writes a `pg_dump` custom-format file with owner-only permissions to `BACKUP_DIR` (default `.local/backups`) and checks that the result is a dump. It takes `BACKUP_DIR` from the environment or else from .env, so scheduled backups and the backups that `scripts/deploy` and `scripts/restore-db` take land in the same place. It deletes old backups only when `--keep N` is given. Backups contain user data and encrypted API keys but never `SECRETS_MASTER_KEY`, so a stolen backup does not reveal the keys, and a lost master key cannot be recovered from a backup.

Both restore modes first restore the backup into a new database in one transaction, so a damaged backup never touches the live data. `scripts/restore-db --check FILE` prints the schema version and row counts of that copy and drops it. `scripts/restore-db --replace FILE` asks for a typed confirmation, backs up the current state, stops the proxy, API and worker and swaps the databases by renaming them. The previous database stays as `job_agent_before_<time>` until you drop it, and nothing from a newer schema survives in the restored one. The services stay stopped so that the revision matching the backup starts them.

Updates run `scripts/deploy` on the new commit. To roll back, check out the previous revision from `.local/deployments.log`. If the newer revision applied a migration, run `scripts/restore-db --replace` with the backup that `scripts/deploy` took before it. Then run `scripts/deploy`.

## Dogfooding checklist

1. From mobile data, not Wi-Fi, `https://YOUR_HOSTNAME/health/ready` returns 200 and the app shows the backend as ready.
2. Your address signs in; another Google account receives "not invited".
3. Save search preferences, run discovery and see real Himalayas listings with filter reasons.
4. Enter criteria, a monthly AI limit and your Anthropic key, run "Rank with AI" and check quotes, score and spend.
5. During the first week, note memory (`docker stats --no-stream`), disk growth, the discovery schedule and any failed run in an issue list.

## Decisions

| Area | Decision |
| --- | --- |
| Exposure | Caddy with automatic HTTPS behind explicitly approved router port forwarding, as in ADR-008. Only the API and health routes are proxied. A VPN-only setup would avoid the public listener but needs an app on every device; it remains an option. |
| Access | An allowlist of Google addresses, required in production, that admits only addresses Google is authoritative for (Gmail or Workspace). The route has no default policy, so every caller chooses one. It enforces the single-user launch on the server independently of the Google consent screen. |
| Images | Built on the host from the checked-out commit. No registry or CI runner is needed and nothing costs money. |
| Repository | Public on GitHub by the owner's decision of 2026-12-09. Secrets stay in the Git-ignored `.env`, and commits carry the owner's GitHub noreply address. The workflow runs only in a private repository, so CI stays off until the runner question below is decided. |
| Data | PostgreSQL in a Docker volume on the system disk; backups on the HDD. No partition is created, resized or formatted. |
| Secrets | `.env` with mode 600 on the host only. `scripts/deploy` refuses other modes. The master key needs an offline copy; rotation still means users store their keys again. |
| Interim dogfooding | `scripts/local-stack` on the development Mac, reached by the phone through `adb reverse`. It needs no Docker, installation, public listener or money, and its data is disposable. |
| Rate limiting | Not added at the proxy yet. Sign-in is gated by the allowlist and all other routes need a session. Revisit if logs show abuse. |

## Verification on 2026-12-04

| Check | Result |
| --- | --- |
| `backend/gradlew -p backend build installDist -PwithMobileContract=true --offline` | Passed 60 tests (59 standalone) and skipped the opt-in live Himalayas test. The sign-in policy suite (3 tests) covers parsing and matching of the allowlist, that only verified Gmail and matching Workspace addresses reach the policy, and HTTP 403 without an account for an uninvited or unverified address against PostgreSQL. |
| Installed distribution with no database | A malformed `SIGN_IN_ALLOWLIST` stopped startup with a message that names the setting. An unset one logged the open-sign-in warning. A valid one logged neither a warning nor the address. |
| `mobile/gradlew -p mobile :shared:testAndroidHostTest :androidApp:assembleDebug :shared:compileKotlinIosSimulatorArm64 --offline` | Passed 23 host tests, including the not-invited message. Building with `-PapiBaseUrl=https://jobs.example.invalid/` put `https://jobs.example.invalid` into the app's resources; `-PapiBaseUrl=http://jobs.example.invalid` stopped the build with the expected message. |
| `docker-compose -f compose.yaml -f compose.prod.yaml config` with placeholder values | Valid. Without `SIGN_IN_ALLOWLIST` it stops with the configured message. Only Caddy publishes beyond loopback. **Static:** this Mac has no Docker Engine, so no image was built and no container ran. |
| OpenAPI 0.5.0, `plutil -lint` and `swiftc -parse` on the iOS changes | Valid. **Static:** the iOS app was not built because full Xcode is missing. |
| `bash -n` on the four scripts; `scripts/host-preflight` on this Mac | Syntax valid. The preflight ran read-only and reported the missing Docker and .env values. The `BACKUP_DIR` lookup was exercised under `set -e` with plain, quoted, exported, empty and commented values and an environment override. Copying .env.example to .env and running `scripts/init-local-env` generated the three secrets. Its Linux checks, `scripts/deploy`, `scripts/backup-db` and `scripts/restore-db` have not run on Linux with Docker. |

Not verified: anything on the laptop, Caddy's certificate issuance, router forwarding, real Google sign-in on a device and a live Anthropic call.

## Verification on 2026-12-05

| Check | Result |
| --- | --- |
| `scripts/local-stack` first run on this Mac | Created the cluster with SCRAM authentication, TCP on 127.0.0.1:55432 only and no Unix socket, applied migrations V1 to V4 and reported ready. Only PostgreSQL, Redis and the API listened, all on 127.0.0.1. Without a session `/v1/me/profile` answered 401. Without `GOOGLE_SERVER_CLIENT_ID` sign-in answered 503. |
| Restart | The second run created nothing and found the schema at version 4 with no migration to apply. |
| Stopping | SIGTERM and SIGHUP to the script stopped the API, Redis and PostgreSQL and left no process. After a hard kill of the script and the API, `status` showed the database and cache still running, and the next start reused them. `down` refused while the API was still running. |
| `scripts/local-stack phone` | Without `GOOGLE_SERVER_CLIENT_ID` it stopped with the expected message. With a placeholder client ID it built and installed the debug app on the phone connected over wireless debugging and opened it. |
| Phone to Mac | With the stack running and `adb reverse tcp:8080 tcp:8080` over wireless debugging, `curl http://localhost:8080/health/ready` on the phone returned `{"status":"ready"}`. |
| Real Google sign-in | The owner created the web and Android clients and the API ran with `GOOGLE_SERVER_CLIENT_ID` and a one-address `SIGN_IN_ALLOWLIST`. The debug app built with that client ID signed the owner in on the phone. The database then held exactly one account, and the API logged no refusal. |

Not verified on that date: discovery against Himalayas through this stack, a live Anthropic call and a refusal for a second Google account on a real device.

## Verification on 2026-12-23

| Check | Result |
| --- | --- |
| Discovery from the phone | **Live service.** The owner signed in on the Android phone, saved five search terms and started a run. It succeeded on the first attempt: 237 postings fetched, 175 new, 173 in the inbox and 2 filtered as duplicates. 37 of the 175 state pay. |
| Update to contract 0.6.0 with migration V5 | **Local process.** The stopped database was copied first. Flyway then applied V5 to the database with these postings, and the account, the postings and the inbox entries were unchanged. |
| New app version | Installed over adb and opened on the phone without a crash. |

Not verified: a live Anthropic call and a refusal for a second Google account on a real device.

## Open questions and blockers for the Product Owner

1. **Laptop access.** Run `scripts/host-preflight` yourself and send the output, or give SSH access from this Mac on the LAN for read-only checks.
2. **Exposure.** Confirm public HTTPS through router forwarding as in ADR-008, or prefer LAN-only or a VPN for the first weeks. The router must not be behind CGNAT for forwarding to work.
3. **Hostname.** An owned domain or a free dynamic DNS name. A domain is the only item that may cost money.
4. **CI runners.** The repository is public. GitHub recommends self-hosted runners only for private repositories, because a pull request from a fork can run its own workflow on them. Options: standard GitHub-hosted runners, which are free for public repositories and need changes to `verify.yaml`, or making the repository private again, which permanently erases its stars and watchers and leaves existing forks and clones public. Either way the laptop pulls the code and runs `scripts/deploy` itself.
5. **Google and Anthropic.** OAuth client IDs, your Anthropic key and the monthly limit for dogfooding.
6. **Uptime.** While Windows runs, the service is down. Is that acceptable, or should Linux stay booted?
7. **Off-site backup.** Backups stay on the laptop's HDD. Decide whether a copy should leave the device.
