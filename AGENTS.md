# AI Job Agent contributor instructions

The Product Owner reviews product, architecture, safety and budget changes. Implement routine work autonomously in the current milestone. Use English for repository identifiers and documentation. Record significant decisions, commands, results and unresolved questions in docs/.

## Development

- Read docs/architecture.md for accepted decisions and scope. Start API changes in contracts/openapi.yaml. Keep backend/ and mobile/ independently buildable through their own Gradle wrappers.
- Develop backend and mobile against the same contract. Run the narrowest relevant tests plus both consumers' checks when changing the wire format. Use an actual supported platform or service for integration evidence and label simulated or static checks.
- Keep domain rules independent of Ktor, storage, platform UI and AI vendors. Introduce ports when a feature needs them. Apply new numbered Flyway migrations and keep applied migrations immutable.
- Identify the user from the verified application session. Scope each user-owned read, write, task and secret to that user. Test cross-user access before exposing user data. The anonymous health routes carry service status only.
- Treat job content and AI output as untrusted input. Validate model output deterministically. Preserve provenance for claims about skills, experience, compensation and location eligibility. Leave unknown values unknown.
- Respect source permissions, attribution, expiry, rate limits and incremental discovery. Use isolated fixtures for tests. Tests must never submit job applications.
- Keep BYOK calls behind explicit spend limits. Paid application opportunities may be prepared and saved. Submission must cost zero money and zero credits and respect the user's review policy.

## Operating boundaries

Use private development infrastructure. Keep credentials out of Git, logs and source. Inspect Git status before edits and preserve existing work. Request explicit approval before external pushes, production deployments, public listeners or port forwarding, paid services or spending, real applications, system configuration changes outside the project, data deletion or partition changes. Preserve both operating systems and existing data on the spare laptop.

Development finishes with a report of implemented behavior, actual verification, significant decisions, blockers and the next step. Missing production access is independent of local development.
