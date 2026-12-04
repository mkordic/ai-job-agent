# AI Job Agent

Private workspace for autonomous job discovery and AI-assisted matching. The shared mobile client supports Google sign-in, profile and search preferences, on-demand discovery, AI matching criteria with a monthly budget and the user's own Anthropic key, and a job inbox ranked by match score with filter reasons and quoted evidence. A background worker discovers real jobs from Himalayas on a schedule and ranks them. Guides: [identity and profile](docs/identity-profile.md) · [job discovery](docs/discovery.md) · [AI matching](docs/matching.md).

| Directory | Entry point |
| --- | --- |
| backend/ | Ktor JVM application, Flyway migrations and storage integration tests |
| mobile/ | Independent Android app, shared Compose UI and HTTP client, iOS host |
| contracts/ | [OpenAPI contract](contracts/openapi.yaml) |
| infra/ | PostgreSQL bootstrap role for the local Compose stack |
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

## Build and test

Install a JDK 21 for the backend, a JDK 17 and Android SDK Platform 36 for mobile. Set ANDROID_HOME or configure the Android SDK through Android Studio. Both builds use Gradle wrappers.

```sh
(cd backend && ./gradlew build installDist)
(cd mobile && ./gradlew :shared:testAndroidHostTest :androidApp:assembleDebug)
```

Backend tests launch temporary PostgreSQL and Redis processes on loopback and serve source fixtures from a loopback server. Run them as an ordinary user on macOS arm64 or Linux x86_64. `-PwithMobileContract=true` also compiles the shared mobile HTTP clients into a loopback contract test. `-PliveHimalayas=true --tests '*LiveHimalayasSmokeTest'` sends one real anonymous search request. A direct backend run uses `APP_ROLES` (`api`, `worker`, default both). The debug APK is written to mobile/androidApp/build/outputs/apk/debug/androidApp-debug.apk.

For Android dogfooding, start the local stack, choose an emulator or USB device and run the following commands with the SDK platform tools on PATH.

```sh
adb reverse tcp:8080 tcp:8080
(cd mobile && ./gradlew :androidApp:installDebug)
adb shell am start -n jobs.agent.android/.MainActivity
```

The debug client permits HTTP to localhost. For iOS, open mobile/iosApp/JobAgent.xcodeproj in full Xcode, select the JobAgent scheme and an Apple Silicon simulator, then run. The Xcode build phase builds the shared framework. The simulator uses the Mac's localhost. Both clients display readiness on launch and support a manual retry. Physical iOS device connectivity and a release service URL belong to the deployment slice.

## Private CI

The manual GitHub Actions workflow runs only in a private repository on registered self-hosted runners. Backend runners need JDK 21, Android runners need JDK 17 and Android SDK 36, and iOS runners need Apple Silicon, JDK 17 and compatible Xcode. Registering runners and publishing this repository are separate operations.
