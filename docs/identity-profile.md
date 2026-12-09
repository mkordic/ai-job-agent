# M1.2 identity and profile

## API and session policy

`POST /v1/sessions/google` accepts an ID token from a native Google sign-in flow. Nimbus validates the RS256 signature with keys from Google's fixed HTTPS JWKS endpoint. The adapter accepts Google's two documented issuer spellings, requires the configured server audience, a subject, a valid issue time and a future expiry. Both issuer spellings map to one persistent issuer/subject pair. Email and display claims have no role in account selection. Since M1.5 a deployment can restrict sign-in with `SIGN_IN_ALLOWLIST`: only tokens whose email is on the list and for which Google is authoritative (verified Gmail, or a Workspace account whose hosted domain matches) open a session; others receive HTTP 403 and no account is created. The address is not stored. [Deployment](deployment.md#access) Missing audience configuration disables exchange with HTTP 503. [Google verification guide](https://developers.google.com/identity/gsi/web/guides/verify-google-id-token)

A successful exchange atomically creates or reuses the user and issues a new, independently revocable session. The backend returns a random 256-bit URL-safe bearer token and its absolute expiry. Sessions last 24 hours. PostgreSQL holds only SHA-256 digests of the session tokens. An indexed expiry check applies to every protected operation and successful exchanges prune expired records. `DELETE /v1/sessions/current` revokes the presented session.

`GET /v1/me/profile` and `PUT /v1/me/profile` derive the owner from the session in the same database statement that reads or updates the row. PUT replaces three self-reported fields: display name, target role and two-letter country of residence. Each starts as null and can be cleared. Unknown fields are rejected. Concurrent saves for one account follow last-write-wins semantics. V2 preserves existing V1 user rows without guessing their Google identity. [OpenAPI](../contracts/openapi.yaml)

The shared mobile client keeps the application session in process memory. Android configuration changes retain it; restarting the process requires another sign-in. The profile stays in PostgreSQL. Sign-out clears local access immediately and requests server-side revocation. If the backend is offline the token expires at its original deadline. Native SDKs handle Google account selection.

## Connect a private Google OAuth project

Use a web OAuth client ID as the **server audience** for both platforms. Register the Android package and signing certificate, and the iOS bundle ID, in the same Google project. Keep environment-specific values in local configuration.

| Target | Configuration |
| --- | --- |
| Backend | Set `GOOGLE_SERVER_CLIENT_ID` in the ignored root .env for Compose, or export it for a direct backend run. Restart the backend after a change. The server needs outbound HTTPS to Google's signing keys. |
| Android | Register `jobs.agent.android` and the SHA-1 of the certificate signing the installed APK. Supply `GOOGLE_SERVER_CLIENT_ID` in the Gradle process environment or `-PgoogleServerClientId=<web-client-id>` and rebuild. Gradle does not automatically import Compose's .env. For local testing, use a Google Play-enabled device and the README's adb reverse command. [Android setup](https://developer.android.com/identity/sign-in/credential-manager-siwg-implementation) |
| iOS | Register `jobs.agent.ios`. In the ignored file `mobile/iosApp/GoogleSignIn.local.xcconfig`, set `GOOGLE_IOS_CLIENT_ID`, `GOOGLE_REVERSED_CLIENT_ID` (the iOS callback scheme) and `GOOGLE_SERVER_CLIENT_ID`. Rebuild the JobAgent scheme in Xcode. Swift Package Manager supplies GoogleSignIn 9.2.0. [iOS setup](https://developers.google.com/identity/sign-in/ios/start-integrating) |

The local debug flow uses localhost through the Android port tunnel or the Apple simulator. Use HTTPS for any deployment beyond loopback. User access to a launch deployment and OAuth consent-screen test users remain owner-controlled.

## Verification on 2026-12-04

| Command from repository root | Result |
| --- | --- |
| `backend/gradlew -p backend build installDist -PwithMobileContract=true --no-daemon --console plain --offline` | Passed 9 tests, including the existing foundation tests. The optional monorepo flag compiles the actual shared AccountApi into the loopback integration test. The standalone backend build also passed. |
| `mobile/gradlew -p mobile :shared:testAndroidHostTest :androidApp:assembleDebug --no-daemon --console plain --offline` | Passed 6 host tests. The Android debug APK built and passed apksigner verification. |
| `.local/openapi/bin/openapi-spec-validator contracts/openapi.yaml` and `.local/compose/docker-compose-darwin-aarch64 config --quiet` | Contract and Compose configuration validated. |
| `swiftc -frontend -parse mobile/iosApp/iosApp/*.swift` and `plutil -lint mobile/iosApp/JobAgent.xcodeproj/project.pbxproj mobile/iosApp/iosApp/Info.plist` | Swift syntax and project files passed. The project references both Swift files, the GoogleSignIn product and the configuration file in both build configurations. |
| `xcodebuild -project mobile/iosApp/JobAgent.xcodeproj -scheme JobAgent -configuration Debug -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build` | Blocked before compilation. This Mac has Command Line Tools only. |

Two synthetic Google subjects shared an email claim. Real RSA signatures using test-only keys were verified by the production verifier. With a real PostgreSQL database, each user read and replaced only their own data. Supplying the other user's UUID did not change ownership. The tests also exercised repeated login, revoked and expired sessions, rejected credentials, invalid profile input and oversized requests. A separate loopback test ran the actual shared mobile client against a CIO server through exchange, profile reads and writes, and logout. [Isolation tests](../backend/src/test/kotlin/jobs/agent/identity/ProfileIsolationTest.kt) · [Mobile HTTP integration](../integration/MobileOverHttpTest.kt)

A live Google account chooser, real Google-issued token and device UI still require private OAuth registrations and device testing. The next product slice is M1.3 real job discovery.
