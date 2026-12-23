# AI Job Agent

Private workspace for autonomous job discovery and AI-assisted matching. The shared mobile client supports Google sign-in, profile and search preferences, on-demand discovery, AI matching criteria with a monthly budget and the user's own Anthropic key, a job inbox ranked by match score with filter reasons and quoted evidence, and saved jobs and applications the user tracks by hand. A background worker discovers real jobs from Himalayas on a schedule and ranks them. Guides: [identity and profile](docs/identity-profile.md) · [job discovery](docs/discovery.md) · [AI matching](docs/matching.md) · [decisions and application tracking](docs/opportunities.md) · [deployment and dogfooding](docs/deployment.md).

| Directory | Entry point |
| --- | --- |
| backend/ | Ktor JVM application, Flyway migrations and storage integration tests |
| mobile/ | Independent Android app, shared Compose UI and HTTP client, iOS host |
| contracts/ | [OpenAPI contract](contracts/openapi.yaml) |
| infra/ | PostgreSQL bootstrap role and the Caddy reverse proxy configuration |
| scripts/ | Local secrets, the Docker-free local stack, host preflight, deployment, backup and restore |
| docs/ | [Architecture and scope](docs/architecture.md) · [Preflight and verification](docs/preflight.md) |

## Run the local stack

With Python 3, Docker Engine and Compose v2 available, run from the repository root.

```sh
./scripts/init-local-env
docker compose config --quiet
docker compose up --build -d
curl --fail http://127.0.0.1:8080/health/live
curl --fail http://127.0.0.1:8080/health/ready
```

Compose starts the HTTP API (`backend`) and the discovery and matching `worker` from the same image. `DISCOVERY_INTERVAL_MINUTES` in .env changes the schedule (default 60). The worker needs outbound HTTPS to himalayas.app and, for AI matching, to api.anthropic.com. `scripts/init-local-env` also generates `SECRETS_MASTER_KEY`, which encrypts stored API keys; rerun it on an existing .env to add the key without changing other values. AI calls are billed to the user's own Anthropic account and stop at the monthly limit set in the app. Readiness returns HTTP 200 with `{"status":"ready"}` when both stores answer, or 503 with `{"status":"unavailable"}` on dependency failure. Liveness reports the HTTP process independently. Startup runs migrations first. Use `docker compose stop` to stop the stack and preserve its data. Keep the generated .env for the lifetime of the local database volume. Compose passes the credentials to local container processes. Access to the local Docker daemon is privileged.

### Without Docker on macOS

On an Apple Silicon Mac with a JDK 21, `scripts/local-stack` runs the API and worker against a persistent PostgreSQL 17 and Redis in `.local/dogfood`. It uses the binaries the backend tests already resolve, installs nothing system-wide and listens only on 127.0.0.1. Ctrl+C stops all three processes and keeps the data.

```sh
./scripts/init-local-env
./scripts/local-stack
```

In a second terminal, `./scripts/local-stack phone` installs the debug app with `GOOGLE_SERVER_CLIENT_ID` from .env on the phone connected to adb (USB or wireless debugging), forwards the phone's `localhost:8080` to the Mac and opens the app. `status` shows what runs and `down` stops a database and cache left over from an interrupted session. See [dogfooding on the Mac](docs/deployment.md#dogfooding-on-the-mac-until-the-laptop-is-ready).

## Build and test

Install a JDK 21 for the backend, a JDK 17 and Android SDK Platform 36 for mobile. Set ANDROID_HOME or configure the Android SDK through Android Studio. Both builds use Gradle wrappers.

```sh
(cd backend && ./gradlew build installDist)
(cd mobile && ./gradlew :shared:testAndroidHostTest :androidApp:assembleDebug)
```

Backend tests launch temporary PostgreSQL and Redis processes on loopback and serve source fixtures from a loopback server. Run them as an ordinary user on macOS arm64 or Linux x86_64. `-PwithMobileContract=true` also compiles the shared mobile HTTP clients into a loopback contract test. `-PliveHimalayas=true --tests '*LiveHimalayasSmokeTest'` sends one real anonymous search request. A direct backend run uses `APP_ROLES` (`api`, `worker`, default both). The debug APK is written to mobile/androidApp/build/outputs/apk/debug/androidApp-debug.apk.

For Android dogfooding with the Compose stack, choose an emulator or a device on adb and run the following commands with the SDK platform tools on PATH. With `scripts/local-stack`, its `phone` command does the same.

```sh
adb reverse tcp:8080 tcp:8080
(cd mobile && ./gradlew :androidApp:installDebug)
adb shell am start -n jobs.agent.android/.MainActivity
```

The debug client permits HTTP to localhost. For iOS, open mobile/iosApp/JobAgent.xcodeproj in full Xcode, select the JobAgent scheme and an Apple Silicon simulator, then run. The Xcode build phase builds the shared framework. The simulator uses the Mac's localhost. Both clients display readiness on launch and support a manual retry. To use a deployed backend, build with `-PapiBaseUrl=https://HOST` on Android or set the API scheme and host in `mobile/iosApp/GoogleSignIn.local.xcconfig` on iOS; see [deployment](docs/deployment.md#mobile-builds).

## Deploy on the self-hosted laptop

`compose.prod.yaml` adds Caddy with automatic HTTPS, restart policies, memory limits, log rotation and a backend health check, and requires `SIGN_IN_ALLOWLIST`, `GOOGLE_SERVER_CLIENT_ID`, `PUBLIC_HOSTNAME` and `SECRETS_MASTER_KEY`. On the host, `scripts/host-preflight` inspects the machine without changing it and `scripts/deploy` backs up, builds, starts and waits for readiness. The [deployment guide](docs/deployment.md) lists every step and which ones need the owner's approval.

## CI

The manual GitHub Actions workflow runs only in a private repository on registered self-hosted runners. Backend runners need JDK 21, Android runners need JDK 17 and Android SDK 36, and iOS runners need Apple Silicon, JDK 17 and compatible Xcode. This repository is public, so the workflow does not run until the [runner question](docs/deployment.md#open-questions-and-blockers-for-the-product-owner) is decided.
