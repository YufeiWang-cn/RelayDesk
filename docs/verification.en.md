# Regression testing guide

[Project home](../README.en.md) · [简体中文](verification.md) · [Platform setup](launch.en.md) · [User guide](guide.en.md) · [API reference](api.en.md)

[Choose tests](#choose-tests) · [Startup and module boundaries](#startup-and-module-boundaries) · [Drafts and groups](#drafts-and-groups) · [Reviews and revisions](#reviews-and-revisions) · [Pagination and batch reads](#pagination-and-batch-reads) · [Console and workflow regression tests](#console-and-workflow-regression-tests) · [Scheduling and recovery](#scheduling-and-recovery) · [Retries and receipts](#retries-and-receipts)

## Choose tests

Follow [Build and verify in the README](../README.en.md#build-and-verify) to set up the environment. The browser tests use the packaged JAR, so rebuild it after changing the console or the server. You can run each of these commands separately from the repository root.

```sh
# Check launcher options, dependencies, occupied ports and changes to build inputs.
node --test scripts/start.test.mjs

# Test startup with a legacy database over HTTP and inspect the query plan for conflicts by source.
mvn -f server/pom.xml "-Dtest=StartupReadinessTest,RetryConflictIndexTest,SnapshotRulesTest" test

# Send two JSON objects in a single request body and verify that even the first action is rejected.
mvn -f server/pom.xml "-Dtest=TaskApiTest#multipleJsonRootsCannotExecuteEvenTheFirstAction" test

# Send to five recipients, retry the failure and export receipts.
npm --prefix web run test:e2e -- walkthrough.spec.ts

# Test language switching, template search, both reviews, scheduling, delivery, exports and retries.
npm --prefix web run test:e2e -- language.spec.ts templateCatalog.spec.ts
```

[Bilingual template checks](../web/e2e/templateCatalog.spec.ts) compare `/api/templates` with the [shared catalog](../server/src/main/resources/template-catalog.json) for all six names and messages in both languages, including the original V1 text and V2 dates. Unknown IDs, unknown versions, mismatched dates and custom wording must keep their original text. A catalog change alone should invalidate stale console builds.

The [five-recipient walkthrough](../web/e2e/walkthrough.spec.ts) compares SMS totals on the local service before and after the test. Expect four first attempts, three deliveries, one failure and one blocked recipient. The retry should add one recovery. The CSV of original failures must remain byte-for-byte identical.

**Check the package.** In an isolated copy, `mvn -f server/pom.xml -Pweb validate` should fail if a build entry point, referenced asset or verification manifest is missing. After building the console, change a source file and backdate it, rename a source file or add a stale file to the output directory. Each change should prevent packaging.

Build into a separate preview directory. The regular output manifest must stay unchanged, and an older build without a manifest must still fail validation. When rebuilding over existing output, the manifest itself must be excluded from the checksums. Rebuild and run Maven with `-Pweb clean verify` to check the set and contents of static files in the final JAR. See [static asset validation](../server/build-support/CheckWeb.java) and the [isolated build tests](../web/e2e/consoleBuild.spec.ts).

| Test method | What it checks |
| --- | --- |
| [Playwright and the local service](../web/playwright.config.ts) | Playwright starts the app on port `18479` with in-memory H2. The browser uses HTTP to interact with the local service. All channels simulate delivery. |
| Browser routing and clocks | To simulate a lost response, let `route.fetch()` complete a server write, then interrupt the response. Use `route.fulfill()` to supply a predefined snapshot. Advancing `page.clock` affects only the page. The server clock runs independently. |
| Java tests | MockMvc calls the Spring API in process. Domain tests supply specific times. Recovery tests use separate temporary H2 files and a controllable Java clock. |

## Startup and module boundaries

From outside the project directory, invoke [start.cmd](../start.cmd) on Windows, [start.command](../start.command) on macOS or [start.sh](../start.sh) on Linux. Use a separate workspace and a free port. Check prompts in both languages, the URL shown when ready, a second launch, shutdown with Ctrl+C and group persistence after a restart. See [platform setup](launch.en.md) for details. The Ubuntu, Debian and macOS checks use a [temporary copy](../scripts/check-launch.sh) to capture the browser URL without opening a desktop window.

**Linux launch checks.** Compare the `unix-launcher` and `debian-launcher` logs for the same commit. Both should cover `ubuntu-24.04` (x64) and `ubuntu-24.04-arm` (ARM64). Debian 12 uses a native `node:22-bookworm` container sharing the Ubuntu host kernel. This exercises the distribution’s tools and runtime. A standalone Debian kernel and desktop interaction remain outside this check.

1. Check that the runner, kernel, Node.js and Java architectures agree. Test the launcher prompts in both languages and run `start.sh --build-only --lang=en` in a directory with spaces and Chinese characters. The Debian parent process explicitly uses `LC_ALL=C` to exercise the UTF-8 fallback.
2. Start with `start.sh --lang=en`. Verify that `/api/readiness` returns `application=RelayDesk` and `ready=true`, the home page includes RelayDesk and `id="app"`, and the browser URL includes `?lang=en`.
3. Create a group, stop the service and restart with `--no-browser --lang=zh`. Check readiness again. The saved group should still be available, with no new browser launch and no change to the build marker.

**Native Windows launch checks.** In the [GitHub Actions](../.github/workflows/verify.yml) logs for the same commit, check both `windows-latest` (x64) and `windows-11-arm` (ARM64).

1. Check the architectures reported by Windows, Node.js and Java, in that order. Expect `X64`, `x64` and `amd64` on x64, and `Arm64`, `arm64` and `aarch64` on ARM64. Running x64 tools under emulation on ARM64 fails this check.
2. Run `start.cmd --build-only` in a clean checkout. Run it again and verify that it reuses the verified JAR. The modification times of `server/target/.relaydesk-launch` and `server/target/relaydesk-0.1.0.jar` should both stay the same.
3. The [Windows launch test](../scripts/check-launch.ps1) uses a free loopback port and in-memory H2 with `--no-browser --lang=en`. The API may return `503` during startup checks. Within 90 seconds, `/api/readiness` should return `200` with `application=RelayDesk` and `ready=true`. Check that `/?lang=en` then returns `200` and that the HTML contains RelayDesk and `id="app"`.

| Scenario | Expected result | Tests and references |
| --- | --- | --- |
| A legacy database is recovering and an earlier retry has reverted to Ready to send | The live HTTP service returns 503 during verification. Afterwards the inconsistent record returns 409. Only the completed later retry retains its receipts. The console keeps the schedule input if the server explicitly rejects the request. | [Startup checks](../server/src/test/java/io/relaydesk/StartupReadinessTest.java) · [Console confirmation](../web/e2e/uncertain.spec.ts) |
| A legacy conflict needs an index entry or the source has been repaired | Look up conflicts by original task ID. Dispatching a healthy task skips unrelated conflicts. Repairing the source clears the corresponding index entries. | [Conflict queries](../server/src/test/java/io/relaydesk/RetryConflictIndexTest.java) · [Independent checks](../server/src/test/java/io/relaydesk/SnapshotRulesTest.java) |
| The console switches between the full task list and summary APIs | Opening the details of one related set of tasks keeps the other tasks available. Global totals still cover the whole list. | [Console state](../web/e2e/workbenchState.spec.ts) |
| Java reports and browser calculations for the legacy API | Use the same test cases to check follow-up status and priority. Verify the explanations for older versions and the CSV output. | [Shared test cases](../server/src/test/resources/delivery-follow-up-cases.json) · [Java](../server/src/test/java/io/relaydesk/FollowUpPolicyTest.java) · [Browser](../web/e2e/followUp.spec.ts) |

## Drafts and groups

| Scenario | Expected result | Tests and references |
| --- | --- | --- |
| Creation succeeds but the response is lost | Retrying as the same role with the same input reuses the request ID. The server returns `200` and the list contains a single draft. Reusing the ID with different content returns `409`. | [Lost creation response](../web/e2e/retry.spec.ts) · [Task API](../server/src/test/java/io/relaydesk/TaskApiTest.java) |
| After the creation response is lost, another tab changes the recipients without changing the count | Read the latest linked history both when replaying the original request and when confirming the differences. Ask for confirmation again if the task changes. Keep the original request if the read fails. | [Recovery checks](../web/e2e/retry.spec.ts) |
| An edit is saved and its response is lost, but a follow-up read retrieves the new version | Notify another tab in the same browser to fetch the latest data. Both tabs show the new list and the server records exactly one edit event. | [Cross-tab recovery](../web/e2e/tabUpdates.spec.ts) |
| Both the response to a list edit and the subsequent refresh fail | Keep the input. Reopening the details still shows **Unverified**. Allow submission only after checking the new list. The history contains one additional edit. | [Interrupted edits](../web/e2e/draftSafety.spec.ts) |
| A title or group name consists entirely of zero-width characters or blank placeholders | The form rejects invisible names. Direct requests with invisible names, numbers or booleans return `400`. A visible name that includes emoji is valid. | [Form validation](../web/e2e/draftSafety.spec.ts) · [Task API](../server/src/test/java/io/relaydesk/TaskApiTest.java) · [Group API](../server/src/test/java/io/relaydesk/GroupApiTest.java) |
| Another tab updates or deletes a group | Check membership again before merging. Preserve the current input if a version conflict occurs, the read fails or the result exceeds the limit. Saved tasks keep their own recipient lists. | [Group merge](../web/e2e/groups.spec.ts) · [Group snapshots](../server/src/test/java/io/relaydesk/GroupApiTest.java) |
| A draft creation response is lost and adding a group adds zero new recipients | Keep the earlier request, original input and prompt. After verification there is still just one draft. | [Draft verification](../web/e2e/groups.spec.ts) |
| A group write loses its response | Use read-only checks to avoid resubmitting. Preserve input if a read fails. If a deletion is uncertain and isolated groups exist, check by ID. Healthy groups can still be added. | [Group verification](../web/e2e/groups.spec.ts) |

## Reviews and revisions

| Scenario | Expected result | Tests and references |
| --- | --- | --- |
| Approval and rejection arrive together for the same version pending first review | One request returns `200` and the other `409`. The version advances from 2 to 3. The history gains one decision. | [Concurrent reviews](../server/src/test/java/io/relaydesk/TaskApiTest.java) |
| One request body contains a submission followed by a cancellation | Return `400`. The draft keeps its original state, version and events. | [Request validation](../server/src/test/java/io/relaydesk/TaskApiTest.java) |
| An author reviews their own task or an admin performs both reviews | Role restrictions apply to both approval and rejection. Unauthorized decisions return `403`. | [Role switching](../web/e2e/permissions.spec.ts) · [Review permissions](../server/src/main/java/io/relaydesk/domain/Actor.java) |
| Repeated clicks, repeated taps or holding Enter | The next action still needs its own confirmation. First approval cannot trigger final approval or delivery. | [Input handling](../web/e2e/review.spec.ts) |
| Only the title changes in a revision of `RD-1002` | Keeping the survey template without adding the date makes submission return `409`. Once dated, the revision uses V2. The original keeps its V1 message and rejection reason. | [Dated templates](../server/src/test/java/io/relaydesk/DateTemplateApiTest.java) · [Revision example](api.en.md#7-revise-a-rejected-task) |
| The list has the same size, but membership or order changes | Both reviewers can see full IDs for additions and removals and any change in the order of shared recipients. | [Revision comparison](../web/e2e/variables.spec.ts) |

## Pagination and batch reads

These tests use a separate in-memory database and simulated tasks. Batch assertions count the snapshots actually parsed. Elapsed time varies by machine.

```sh
mvn -f server/pom.xml "-Dtest=TaskPageTest,TaskPageApiTest,SnapshotIsolationTest" test
npm --prefix web run test:e2e -- pagination.spec.ts isolation.spec.ts
```

| Scenario | Expected result | Tests and references |
| --- | --- | --- |
| Insert another task while reading 1,000 tasks with gaps in their creation sequence | Read batches of 100. Parse every original task exactly once, with no gaps or duplicates. Reading the first page again includes the new task. | [H2 pagination and startup recovery](../server/src/test/java/io/relaydesk/TaskPageTest.java) |
| A completed task still has receipts awaiting delivery | Isolate only the inconsistent task and reject exports of its conflicting receipts. Restoring a trusted snapshot makes the task readable again. | [Snapshot isolation and rechecks](../server/src/test/java/io/relaydesk/SnapshotIsolationTest.java) |
| A fully isolated page, a partial last page, invalid or duplicate parameters | An empty page can still have a continuation. The last page has no cursor. Invalid requests return 400. Omitting pagination parameters still returns the complete array. | [Task list API](../server/src/test/java/io/relaydesk/TaskPageApiTest.java) |
| A later page fails or repeats a cursor or task ID | Keep the previous list and isolation notice. Stop fetching subsequent pages and offer a retry. | [Console pagination](../web/e2e/pagination.spec.ts) |

## Console and workflow regression tests

| Scenario | Expected result | Tests and references |
| --- | --- | --- |
| A retry finishes while the task summary is slow or unavailable | Refresh **Delivery insights** independently. Disable exports until the response arrives. The CSV then lists only undelivered IDs and shows this retry as the last delivery task. | [Reports and downloads](../web/e2e/reportRefresh.spec.ts) |
| The server delivers a message, the response is lost and the first check also fails | Block downloads for the affected channel and **All channels**, both before polling and after reloading. Once verification and refresh finish, the CSV excludes recovered IDs. | [Result verification](../web/e2e/reportRefresh.spec.ts) |
| Closing the details after delivery | For the same summary and report version, calculate totals once whether or not the report has arrived. Subsequent independent deliveries and manual refreshes still update the totals. | [Request counts](../web/e2e/reportRefresh.spec.ts) |
| The first report request after UTC midnight fails | Keep the selected channel and previous totals. Hide follow-up advice and disable downloads. Automatically recheck when the service recovers, even without a task write. | [Midnight recovery](../web/e2e/reportRefresh.spec.ts) |
| Several writes await verification and one read fails | Other rows refresh normally. **New task** remains available. The row that could not be read stays **Unverified**. | [Partial console recovery](../web/e2e/workbenchRecovery.spec.ts) |
| Details reveal a delivery change on another page, a retry request loses its response or one channel query fails | Disable outdated advice and downloads. After verification, export the actual remaining IDs. Channel switching still works when a query fails. | [Reports and downloads](../web/e2e/reportRefresh.spec.ts) |
| A refresh, reload or poll finds a request after its response was lost | Coalesce reads for the same original task without resubmitting. The current channel report can still refresh if the templates or task list fail to load. | [Report and request checks](../web/e2e/reportRefresh.spec.ts) |
| Unrelated drafts keep changing | The original details still open. Reuse an in-progress read for the same unverified action, but fetch again when a genuinely new version appears. | [Console updates](../web/e2e/workbenchRecovery.spec.ts) |
| A task leaves the filter before details or related versions arrive, or a new linked request appears outside the filter | Recheck when the list keeps changing. Update the details when a related version changes. Obsolete actions must stay hidden. | [Related task details](../web/e2e/workbenchRecovery.spec.ts) |
| A retry or revision is saved but the next read fails, or details arrive after an action in another tab | Broadcast the saved result first. On recheck, read only the latest generation. A late response cannot restore actions that are no longer valid. | [Tabs and delayed responses](../web/e2e/workbenchRecovery.spec.ts) |
| A report candidate has the wrong summary stage, a retry loses its source or a snapshot has just been restored after isolation | Verify totals against snapshots. Repair indexes in background batches. Keep viewing, exports and related requests consistent until the isolation flag clears. | [Index and API recovery](../server/src/test/java/io/relaydesk/ProjectionRecoveryTest.java) |
| A pickup reminder is 299 seconds late and a previous summary backfill failed | Process it immediately after verifying the original schedule. Leave records with mismatched scheduling indexes pending review by the service. | [Schedule verification](../server/src/test/java/io/relaydesk/ProjectionRecoveryTest.java) |
| An explicit V1 message contains a date, or a V2 message lacks version and variables and ends in whitespace | Preserve explicitly marked V1 content. Isolate suspected V2 records with missing metadata for verification. Prevent delivery after expiry. | [Historical snapshots](../server/src/test/java/io/relaydesk/HistoricalAudienceTest.java) |
| The list has duplicates, exceeds the limit or contains only blocked IDs | Suspend invalid schedules, retries and reapplications. A historical record with zero attempts cannot replace the last actual delivery task ID. | [Recipients and receipts](../server/src/test/java/io/relaydesk/HistoricalAudienceTest.java) |
| Two threads backfill one record and the first succeeds before the second fails | The late failure cannot restore the isolation flag. A recheck still finds outstanding database flags when the in-memory queue is empty. | [Concurrent backfill](../server/src/test/java/io/relaydesk/IndexRepairTest.java) |
| The schedule time index is missing or a task goes on hold after backfill | Healthy summaries remain searchable. Flag missing times for verification. Restore schedules from snapshots and send a pickup reminder 299 seconds late in the current pass. Clearing isolation updates the report token. | [Scheduler recovery](../server/src/test/java/io/relaydesk/IndexRepairTest.java) |
| A schedule lacks final approval, roles conflict or a retry list differs from the original failures | Isolate the record and stop dispatch. Valid legacy approvals with no recorded role still work. | [Recovery checks](../server/src/test/java/io/relaydesk/ActiveHistoryRecoveryTest.java) |
| A source points to itself, an old schedule for the same source reappears, schedule times disagree or a known submitter is also a reviewer | Report the isolation reason and block execution. Concurrent writes for one original task allow only one actual retry delivery. | [Recovery checks](../server/src/test/java/io/relaydesk/ActiveHistoryRecoveryTest.java) |
| A retry includes recovered, failed and blocked IDs | Both the page and CSV omit recoveries. For each remaining ID, show the actual delivery task and follow-up advice. | [Historical receipts](../server/src/test/java/io/relaydesk/HistoricalAudienceTest.java) · [List download](../web/e2e/insights.spec.ts) |
| Summary filters, pagination and linked requests | Return only eight summaries on the first page. Search across pages by name or ID. Fetch linked snapshots only when opening details. Stale versions cannot change summaries. | [Console API](../server/src/test/java/io/relaydesk/WorkbenchApiTest.java) · [Browser](../web/e2e/workbench.spec.ts) |
| Consecutive search input and late responses | Query only the final input when typing Chinese or emoji in quick succession. Query immediately on paste or clear. Switching views preserves valid refreshes. | [Console search](../web/e2e/workbench.spec.ts) |
| Sparse or dense matches for **In review**, empty results and related queries | Choose the pagination index by match count. Skip fetching a page for empty results. Use the same index selection for linked details and version queries. | [Query plans](../server/src/test/java/io/relaydesk/WorkbenchQueryPlanTest.java) · [Page fetch counts](../server/src/test/java/io/relaydesk/WorkbenchApiTest.java) |
| H2 scans, rechecks with no isolated records and summary queries | Compare query plans and scan counts. Check the total count and page queries. | [Query plans](../server/src/test/java/io/relaydesk/WorkbenchQueryPlanTest.java) |
| A summary backfill fails during an upgrade | Temporarily block summary writes to make the first backfill fail for a legacy draft with no schedule. Once writes resume, the background recheck restores the task to the list and changes the update token without changing the task version. | [Pagination and recovery](../server/src/test/java/io/relaydesk/TaskPageTest.java) |
| A legacy database contains pending checks, isolated records and failed index writes | Count pending checks separately from isolated records. Keep the reason for each source ID that cannot be indexed. Repeated write failures must still allow repaired tasks from the same batch to reappear. | [Rechecks and backfill](../server/src/test/java/io/relaydesk/TaskPageTest.java) · [Console counts](../server/src/test/java/io/relaydesk/WorkbenchApiTest.java) |
| A filter request fails, details arrive late or the UTC date changes | Hide rows outside the current filter. Preserve edits and the ability to close the dialog. After midnight, recheck retry eligibility even without a write. | [Console actions and date changes](../web/e2e/workbenchNavigation.spec.ts) |
| Eight tasks go to review together | One change token triggers a single query for the current page. All eight statuses update together. | [Batch changes](../web/e2e/workbench.spec.ts) |
| The creation response is lost and the original record is then isolated | Return 409 with the isolation error code. Reuse the same request ID after recovery and keep only the original task. | [Replay after isolation](../web/e2e/retry.spec.ts) |
| One group record is corrupt | Healthy groups can still be added. Show the number of affected groups and clear the notice after recovery. | [Groups](../web/e2e/groups.spec.ts) |
| Exporting the remaining recipients after a retry | The original and retry failure files retain their respective row counts. The combined list contains only unrecovered IDs and their last delivery task IDs. | [Lists and exports](../web/e2e/workbench.spec.ts) |
| All three channels use the same IDs | Temporary failures recover on retry. Persistent failures retain the channel-specific reasons. | [Simulated delivery](../web/e2e/simulation.spec.ts) |
| A legacy event is rescheduled | Confirm again and record the corresponding schedule. Older entries without confirmation still indicate that the record does not show whether the event date was checked. | [Event history](../web/e2e/legacyEvent.spec.ts) |

## Scheduling and recovery

For a legacy event with no saved date, verify that creating a retry, reapplying, scheduling and sending manually all require confirmation that the event is still valid. Changing the delivery time clears the checkbox. See [API checks](../server/src/test/java/io/relaydesk/LegacyEventApiTest.java) and [schedule confirmation](../web/e2e/legacyEvent.spec.ts).

Isolation tests cover a single corrupt record, V2 events and surveys with missing dates or dates that disagree with the message variables, missing blocks on IDs that must always be blocked, and restoration of the original scheduling index. Genuine V1 messages and historical receipts for tasks in terminal states remain readable. [Date and receipt recovery](../server/src/test/java/io/relaydesk/DeliveryRecoveryTest.java) · [Isolation notices](../web/e2e/isolation.spec.ts)

| Scenario | Expected result | Tests and references |
| --- | --- | --- |
| Leave task details open with the **Waiting** receipt filter selected until scheduled delivery | Manual delivery is unavailable while scheduled. Expect one `SYSTEM` delivery event at or after the scheduled time. The page returns to all receipts and enables downloads. | [Scheduled delivery with the local service](../web/e2e/schedule.spec.ts) |
| Scheduling or removing a schedule loses its response | Read the task back first. An old version, missing receipts or receipts inconsistent with the final state cannot clear **Unverified** automatically. Test an uncommitted request, a late commit and a concurrent decision. | [Schedule checks](../web/e2e/uncertain.spec.ts) |
| Reload the entire page while a task is **Unverified** | Keep controls locked if the version is unchanged. The waiting period continues from the original start time. If session storage is unavailable, warn against reloading. | [Reload after interruption](../web/e2e/uncertain.spec.ts) |
| A confirmation dialog crosses UTC midnight or the service misses the delivery window | Advancing the page clock past midnight disables confirmation. The server checks content expiry first. Only if the content is still valid does the maximum delay determine whether to send, expire or hold the task. | [Browser clocks and time zones](../web/e2e/policy.spec.ts) · [Domain boundaries](../server/src/test/java/io/relaydesk/domain/TaskTest.java) |
| Restart with historical tasks or removed schedules | Restore missing date indexes. Cancelled tasks and removed schedules must never fire. If a batch crosses midnight, evaluate each task at its actual processing time. | [Scheduler recovery](../server/src/test/java/io/relaydesk/FileRecoveryTest.java) |
| Backlogs and scheduling passes | Process 201 tasks in succession when the time budget allows. With 501 tasks, retain the cursor after reaching the five-batch limit per pass. Near expiry, avoid suggesting the last second by default. | [Scheduler](../server/src/test/java/io/relaydesk/ScheduledDeliveryTest.java) · [Scheduling](../web/e2e/policy.spec.ts) |
| 500 isolated due tasks precede a healthy reminder | Check the healthy reminder in the first pass when it is 299 seconds late. Isolated records take no slots in regular batches. After restoration, evaluate them against the original times. | [Queue and recovery](../server/src/test/java/io/relaydesk/TaskPageTest.java) |
| 101 reminders are due together. Cancel one after fetching the first 100 | Test cancellation before the snapshot read and before the conditional write separately. Task 101 finishes 299 seconds late and still has only one delivery at 301 seconds. Even if the first batch is entirely blocked, process later tasks and revisit the first batch after repair. | [Batches and concurrency](../server/src/test/java/io/relaydesk/ScheduledDeliveryTest.java) |
| Another tab removes a schedule, cancels the task or reschedules it | After reading the new version, the original tab matches the server state and clears the old success message. | [Cross-tab checks](../web/e2e/schedule.spec.ts) |
| Local time repeats or does not exist | Check the distinct UTC times corresponding to the two occurrences of 01:30 when New York clocks go back. Reject local times skipped when clocks go forward. | [Daylight saving transitions](../web/e2e/timezone.spec.ts) |
| Leave a date form open across UTC midnight | Preserve the list and name. Update the date error and preview immediately. A submitted request whose response was lost can still be checked. | [Date changes and replay](../web/e2e/retry.spec.ts) |
| Two tabs in the same browser act at once | After a distant schedule is removed, the original tab fetches the latest version. Preserve draft input, rejection comments and each tab’s role. Saving a stale version produces a conflict. | [Tab notifications](../web/e2e/tabUpdates.spec.ts) |
| New tasks keep coming due or the scan query is interrupted | Finish scanning up to the cutoff for this pass before revisiting repaired records. A failed scan keeps the previous successful scan time. After recovery, process tasks using the current delay. | [Scheduler scans and metrics](../server/src/test/java/io/relaydesk/ScheduledDeliveryTest.java) |
| The database shuts down abruptly after the first 100 tasks and before the next batch | Existing receipts stay unchanged after reopening. The 101st pickup reminder, now 301 seconds late, records exactly one expiry event. | [Batch recovery](../server/src/test/java/io/relaydesk/FileRecoveryTest.java) |
| The scheduler API fails or returns invalid data while the status panel is open | Keep the last result and offer a retry. Update it after recovery. Pause polling while the page is hidden. Channel filters leave global metrics unchanged. | [Scheduler status panel](../web/e2e/schedulerHealth.spec.ts) |
| The database stops unexpectedly or sample initialization runs twice | Reopen the file database and read the saved draft and review submission. Replaying the original request ID returns the latest snapshot. Reseeding preserves existing review decisions. | [File recovery](../server/src/test/java/io/relaydesk/FileRecoveryTest.java) · [Sample initialization](../server/src/test/java/io/relaydesk/DemoTasksTest.java) |

File recovery tests run `SHUTDOWN IMMEDIATELY` on a temporary database and reconnect. They cover abrupt H2 shutdown and reopening. Forced termination of the application process, power loss and hardware failure are outside their scope.

## Retries and receipts

| Scenario | Expected result | Tests and references |
| --- | --- | --- |
| Revisit the original task after retrying failures | Only the original failures enter a new draft requiring fresh reviews. Each task keeps its own message, receipts and events. | [Retries and history](../web/e2e/desk.spec.ts) · [Task model](../server/src/main/java/io/relaydesk/domain/Task.java) |
| An upgrade loses a retry source, an earlier retry reverts or a later retry is corrupt | Block dispatch of a cancelled earlier retry. A pickup reminder that is still valid can be sent 299 seconds late. | [Legacy database recovery](../server/src/test/java/io/relaydesk/RetryHistoryTest.java) |
| The delivery marker and snapshot point to different sources | Suspend retries for both affected original tasks. Other originals remain available. Recheck after restoring a trusted snapshot. | [Source conflicts](../server/src/test/java/io/relaydesk/RetryHistoryTest.java) · [Isolation notices](../web/e2e/isolation.spec.ts) |
| An earlier message is inconsistent or there are 500 cancelled predecessors | Reject inconsistent requests without creating a draft. Reuse verified parsing results, but revalidate a changed snapshot even if its version stays the same. | [History checks and parse counts](../server/src/test/java/io/relaydesk/RetryHistoryTest.java) |
| Concurrent reapplications or lost responses | Create just one draft for the same source, type and generation. Replay returns the latest snapshot of the immediately following request. | [Request history and lost responses](../web/e2e/reapply.spec.ts) · [Concurrent requests](../server/src/test/java/io/relaydesk/TaskApiTest.java) |
| Another tab has already reapplied or changed a request | Check the linked history and open the latest generation. During confirmation, disable navigation that could lose input. Allow failed requests for linked details to be retried in the dialog. | [Request history and dialogs](../web/e2e/familyUpdates.spec.ts) |
| A report takes longer than a polling interval while tasks keep changing | Show the first complete result, then combine pending refreshes. Ordinary draft actions do not recalculate totals. Late responses from a previous channel cannot replace current results. | [Report refresh](../web/e2e/reportRefresh.spec.ts) · [Change tokens](../server/src/test/java/io/relaydesk/WorkbenchApiTest.java) |
| The same recipient ID fails in several tasks | Match recoveries by original task, channel and recipient. Blocks and retries do not increase the first-attempt count. | [Filtered local service data](../web/e2e/insights.spec.ts) · [Predefined receipt combinations](../web/e2e/outcomes.spec.ts) |
| A filter changes during download or the server returns an HTML error page | Generate the file using the filter selected at click time. Do not save an error page as CSV. Allow another download attempt. | [Downloads](../web/e2e/export.spec.ts) |
| Open **Activity** during export or confirm a stale rejection in another tab | Finish the download using the original filter. The stale rejection returns a conflict and leaves the successful review decision intact. | [Tab changes and review conflicts](../web/e2e/exportTabs.spec.ts) |
| 1,997 successes out of 2,000 first attempts | Round both the first-try and final delivery rates to one decimal place, giving 99.9%. | [Delivery rate rounding](../web/e2e/outcomes.spec.ts) |
| An original or retry expires | Count **Not sent** and **Blocked** separately. The expiry CSV uses the recorded expiry time. Only retry rows include the source ID. | [Predefined tasks and download responses](../web/e2e/outcomes.spec.ts) · [Server CSV byte checks](../server/src/test/java/io/relaydesk/TaskApiTest.java) |
