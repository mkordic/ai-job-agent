# M2 opportunity decisions and application tracking

First part of M2: a user saves, shortlists or dismisses a job and tracks an application by hand. Pay in the score, pay estimates, flexible criteria and score breakdowns are not part of this step. They wait for dogfooding results.

## Behavior

A record belongs to one user and one source posting. It holds two independent values, each with a dated history.

| Value | Choices |
| --- | --- |
| Decision | `none`, `saved`, `shortlisted`, `dismissed` |
| Application status | `none`, `applied`, `interview`, `offer`, `rejected`, `withdrawn` |

The user sets both by hand and in any order. The status only records what the user did on the source. Nothing in the app or the API sends an application. [OpenAPI 0.6.0](../contracts/openapi.yaml)

| Route | Purpose |
| --- | --- |
| `POST /v1/me/opportunities` | Record a decision, a status or both for a job in the user's inbox or filtered view. HTTP 201 creates the record. HTTP 200 changes the existing one. HTTP 404 means this user's discovery never found the job, or its posting is gone. |
| `PATCH /v1/me/opportunities/{id}` | Change or undo either value. An omitted value stays as it is and `none` undoes it. HTTP 204 means both values are now `none` and the record was deleted with its history. |
| `GET /v1/me/opportunities?view=saved\|shortlisted\|applications\|dismissed` | The user's records, last changed first, with keyset pagination. |
| `GET /v1/me/opportunities/{id}/history` | Up to 200 changes, newest first. |
| `GET /v1/me/jobs` | Each card now carries `opportunity` with the record id, decision and status, or null. |

A dismissed job leaves the inbox and filtered views, the counts of a discovery run and the AI matching queue, so no budget is spent on it. Undoing the dismissal brings it back while the posting is live.

In the shared mobile UI every job card has Save, Shortlist and Dismiss chips and a status menu. Tapping a selected chip undoes it. A dismissed card shrinks to a row with Undo, which restores the earlier decision. The new My jobs tab has the four views and shows for each record the status controls, whether the listing is still open, the source link and the history. The app asks for confirmation when an undo would delete a record that has an application status or whose listing is gone.

## What is kept after a posting expires

The worker still deletes expired postings and their inbox entries every minute. The user's record stays.

| Kept in the record | Reason |
| --- | --- |
| Title and company name | The user must recognize the job. |
| Source and source link | Himalayas requires a visible link to the source wherever a job is shown. |
| Source job id | Finds the live posting and recognizes the same listing if the source publishes it again. For Himalayas it equals the source link. |
| Publication time | Tells apart two listings with the same title. |
| Decision, status, their history and the record's own dates | The user's own data. |

The description, excerpt, salary, location, categories, expiry date and application link are not copied. The API reads the application link and expiry date from the posting while it is live. Afterwards `listing` is null and the app offers no apply action.

The [Himalayas terms](https://himalayas.app/terms) and [API page](https://himalayas.app/api) were read again on 2026-12-23. Clause 113 asks to remove jobs once they expire, to show a visible link to Himalayas, to use the supplied application link unchanged and not to pass jobs to third parties. Neither page says whether a user's private note about a job they saved or applied to counts as such a job. This implementation assumes that a minimal private record does not. That is an interpretation, not a permission from the source. See the first open question.

## Design decisions

| Area | Decision |
| --- | --- |
| Link to the posting | The record stores the source and source job id and has no foreign key to `job_posting`. A purge therefore cannot delete or change it, and a listing that returns under the same source id gets its earlier decision back, although the catalog gives it a new id. |
| Empty records | A record with neither a decision nor a status is deleted at once, and a database constraint forbids it. No posting data stays without a reason the user can see. An accidental tap that is undone leaves no trace. |
| History | Each actual change appends one entry with the server time. Repeating the current value adds nothing. Entries are never edited, so a corrected mistake stays visible as two entries while the record exists. |
| Concurrency | One `INSERT … ON CONFLICT` creates the record or locks the existing one. Parallel requests share one record and lose no change. A repeated request after a timeout is safe. |
| Isolation | Every query filters by the user from the session. A record can be created only for a posting in that user's own inbox entries. Another user's record or job answers 404, exactly like one that does not exist. |
| Domain rules | `Tracking` and `TrackingChange` in `jobs.agent.opportunities` hold the rules without Ktor or SQL. `OpportunityStore` is the storage port. |
| Storage | Migration V5 adds `opportunity` and `opportunity_event`. It changes no existing table. Both cascade with the account. |

## Verification on 2026-12-23

| Command from repository root | Result |
| --- | --- |
| `backend/gradlew -p backend build installDist -PwithMobileContract=true --offline` | Passed 65 tests and skipped the opt-in live Himalayas test, on embedded PostgreSQL 17 and Redis. Six tests are new and the mobile loopback test was extended. |
| `mobile/gradlew -p mobile :shared:testAndroidHostTest :androidApp:assembleDebug :shared:compileKotlinIosSimulatorArm64 --offline` | Passed 30 host tests, seven of them new. The debug APK built and the shared code, including the new screens, compiled for the iOS simulator. |
| Fault check of the new tests | With the user filter removed from the change and history queries, the two-user test failed. With dismissed jobs left in the matching queue, the dismissal test failed. Both faults were reverted. |
| Installed distribution with `APP_ROLES=api,worker` against disposable PostgreSQL and Redis | **Local process.** Flyway applied V1–V5 on an empty database, readiness returned 200, the listener bound only to 127.0.0.1 and all four new operations returned 401 without a session. |
| `openapi-spec-validator contracts/openapi.yaml` | Contract 0.6.0 validated. |

The new backend tests use two users over one shared posting. Neither can list, change, undo or read the history of the other's record, a dismissal by one leaves the other's inbox unchanged, and a body or query that names another user has no effect. A record with an application survives the purge of its posting and can still be updated. A listing that returns keeps its decision. The tests also cover concurrent requests, paging and rejected input.

On the owner's Android phone the merged app opens, shows all five tabs and shows the decision and status controls on an inbox card. The owner tried saving, dismissing with undo, the application status, the history and the shortened country list, and reported that all of it works. The database agrees as far as it can: two saved jobs with their history, and four records that were created and then removed by an undo. A removed record leaves no trace of which value it held. An earlier attempt failed because the USB connection had dropped, which also removes the `adb reverse` mapping. The error text now names a missing connection; that change passes the mobile tests and is installed on the phone, but the text has not been seen there.

Not verified: a change from one value to another on a device, such as applied to interview, and any of the new screens on iOS. The migration has since run on the dogfooding database with 175 postings without changing existing data ([deployment](deployment.md#verification-on-2026-12-23)).

## Open questions for the Product Owner

1. **Keeping a record after expiry.** The source terms do not address it. Recommendation: keep the minimal record for personal use and ask Himalayas before other people use the app.
2. **Applied jobs in the inbox.** A job with an application status stays in the inbox and shows the status. Should it leave the inbox like a dismissed one? Recommendation: decide after a week of use.
3. **Reposted jobs.** The same job under a new source id is a new job. While the earlier listing is live, the repost is filtered as a duplicate. Afterwards it appears in the inbox without a hint that the user dismissed or applied to the earlier one. Recommendation: add a note based on company and title in a later step.
4. **Date of a change.** The history records when the user made the entry, not when the interview or rejection happened. Recommendation: add an optional date only if late entries turn out to be common.
