# M1.0 preflight and M1.1 verification

Recorded 2026-12-04 on the development Mac. The repository started as an empty directory and was initialized locally on main. It has no configured remote.

## Development machine

| Check | Observed |
| --- | --- |
| System and capacity | macOS 27.0.1 arm64, Apple M5 Pro, 15 cores, 24 GiB RAM, approximately 725 GiB available on the project volume at preflight. |
| Source and JVM tooling | Git 2.54.0, Temurin 17.0.20.1 and JetBrains Runtime 21.0.11. Gradle 8.13 was available in the wrapper cache. The project wrapper JARs matched the published checksum. [Gradle checksums](https://gradle.org/release-checksums/) |
| Android | Android Studio, SDK Platform 36, Build Tools 35.0.0 and 36.0.0, platform tools and an Apple Silicon emulator image were present. |
| Apple | Command Line Tools available. Full Xcode and the iOS simulator SDK were unavailable. |
| Containers and stores | Docker Engine/CLI, system Compose, Podman, PostgreSQL and Redis commands were unavailable on PATH. The project used a standalone Compose validator and isolated test binaries. |

## Checks executed

Commands below assume the repository root. The verification run used project-local Gradle and Android user directories and the installed SDK. Build tools, native test processes and validators required local sockets or outbound access to public dependency repositories.

| Check | Command or observation | Result |
| --- | --- | --- |
| Backend | `backend/gradlew -p backend build installDist --no-daemon --console plain` | Passed. Runnable JVM distribution produced. Two route tests and one integration test passed. |
| Migration and storage | StorageIntegrationTest with real PostgreSQL 17.12 and Redis 7.4.1 | Applied V1 twice to the same disposable database through Flyway, inserted a user with generated ID and timestamp, and verified local CIO HTTP readiness through Redis down/up/down. Tests cleaned up their processes. |
| Android | `mobile/gradlew -p mobile :shared:testAndroidHostTest :androidApp:assembleDebug --no-daemon --console plain --offline` | Passed after dependency resolution. Four shared client tests covered ready, unavailable, malformed/inconsistent response and transport failure. Debug APK generated. Android device UI and mobile-to-backend networking remain unverified. |
| API contract | `.local/openapi/bin/openapi-spec-validator contracts/openapi.yaml` | OpenAPI 3.0.3 passed. The file specifies the status and JSON shapes of both routes. |
| Compose | `.local/compose/docker-compose-darwin-aarch64 -f compose.yaml config --quiet` | Compose v2.39.4 resolved and validated the configuration with locally generated credentials. The Docker image build, database bootstrap role and full container startup still need a host with a Docker daemon. |
| iOS project | `plutil -lint mobile/iosApp/iosApp/Info.plist mobile/iosApp/JobAgent.xcodeproj/project.pbxproj` and `swiftc -frontend -parse mobile/iosApp/iosApp/JobAgentApp.swift` | Passed static checks. xcodeproj also reopened the target and resolved its Swift source and framework build phase. |
| iOS build | `xcodebuild -project mobile/iosApp/JobAgent.xcodeproj -scheme JobAgent -configuration Debug -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO build` | Blocked before compilation. The selected developer directory contains Command Line Tools only. Native compilation, linking, signing and simulator execution remain unverified. |
| External feasibility | One anonymous Himalayas feed request and the public Google OIDC metadata endpoint | Received a job with identifiers and pagination, and an issuer and signing-key URL respectively. [Candidate decisions](architecture.md) |
| Git and secrets | `git remote`, `git check-ignore .env .local/gradle`, file mode check | No remote. Generated credentials are ignored and the file mode is 0600. |

The initial Redis test binary depended on a system OpenSSL library absent on this Mac. The replacement development-only Redis 7.4.1 fixture supports Apple Silicon and requires Java 21. The backend toolchain and container runtime are aligned on Java 21. The Android build retains Java 17. Private CI is defined locally and has not run on a registered runner.

## Spare Linux laptop

The supplied target inventory is an eighth-generation Intel i7, 8 GB RAM, 500 GB NVMe, 1 TB HDD and Windows/Linux dual boot. These are owner-supplied specifications. Device access is needed for the following read-only checks.

| Check on the laptop | Evidence to collect before deployment |
| --- | --- |
| OS and resources | Boot the existing Linux installation. Record distribution and kernel with `cat /etc/os-release` and `uname -r`. Check architecture, memory, swap and available space with `lscpu`, `free -h` and `df -hT`. |
| Data and recovery | Inspect the partition and filesystem map with `lsblk -o NAME,SIZE,TYPE,FSTYPE,MOUNTPOINTS` and `findmnt`. Identify Windows, Linux, EFI and data volumes, existing backup coverage and a restore location. Confirm the intended PostgreSQL volume on the existing Linux filesystem with the owner. |
| Runtime | Check installed Docker/Compose versions, daemon access, cgroup support and free resources. Measure the running stack's memory and disk footprint on this host before enabling continuous discovery. |
| Network | Inspect addresses, routes, listeners and existing firewall policy. Verify local reachability first. Domain, DNS, external IP/CGNAT, TLS and any router changes need a separate deployment decision. |
| Always-on operation | Inspect power, cooling, lid/suspend policy, Linux boot selection and recovery after power loss. Establish how uptime is affected when Windows boots. Confirm backup, restore and service restart procedures before dogfooding with real user data. |

## Next development slice

Start M1.2 with the OpenAPI session exchange and profile contract, then implement verified subject mapping, application sessions and cross-user isolation tests. Real Google sign-in requires app registrations and approved client IDs. Full Compose and iOS runtime checks can proceed independently when their local prerequisites are available.
