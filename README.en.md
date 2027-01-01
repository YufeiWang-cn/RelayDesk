<div align="center">

[简体中文](README.md) · **English** ｜ **[Quick start](#start)** · [User&nbsp;guide](docs/guide.en.md) · [Preview](#preview) · [Feedback](https://github.com/YufeiWang-cn/RelayDesk/issues)

</div>

[![RelayDesk on Windows, macOS and Linux. The task console and delivery overview show a simulated campaign with sample data.](docs/images/hero-en.png)](docs/images/hero-en.png)

<div align="center">

[![Verify](https://github.com/YufeiWang-cn/RelayDesk/actions/workflows/verify.yml/badge.svg)](https://github.com/YufeiWang-cn/RelayDesk/actions/workflows/verify.yml)
**Java 17** · **Spring Boot** · **Vue 3** · **TypeScript** · **H2**

[Five-recipient walkthrough](#try-a-five-recipient-delivery) · [Task workflow](#task-workflow) · [Delivery insights](#delivery-insights) · [Architecture](#architecture) · [Build and verify](#build-and-verify) · [Platform setup](docs/launch.en.md) · [API examples](docs/api.en.md)

</div>

# RelayDesk · Local messaging sandbox

RelayDesk simulates SMS, email and RCS campaigns on one computer. Choose a template, prepare a recipient list, switch roles for two reviews and simulate delivery. Inspect individual receipts, schedule a send or retry failed recipients. No real messages are sent. You can export receipts as CSV files.

**Switch between English and Simplified Chinese (简体中文)** in the upper-right corner of the console. The current language is highlighted. On narrow screens the Chinese label shortens to **中文**. You can also switch in a dialog without losing your edits. If local storage is available, your browser remembers your choice the next time you visit the same address.

## Preview

[![Task dashboard with eight sample tasks, two in review, one ready to send and three completed](docs/images/console-en.png)](docs/images/console-en.png)

**Five recipients, three deliveries, one failure and one blocked ID. Why does the task say “Completed”?** In the walkthrough below, you can check each receipt, retry the one failure and compare the two approval histories and CSV files.

> RelayDesk runs locally with demo IDs. You do not need an SMS gateway, an email account or an external database. Anyone can switch demo roles. These roles do not authenticate users.

| What would you like to do? | Where to look |
| --- | --- |
| Handle a rejection, a missed schedule or an interrupted request | [User guide](docs/guide.en.md) |
| Use curl to create, approve and query tasks | [API reference](docs/api.en.md) |
| Test concurrent edits, request replay, recovery and report totals | [Regression testing guide](docs/verification.en.md) |

## Start

Use JDK 17, Maven 3.9, Node.js 22 LTS (22.12 or later) and the bundled npm. See [requirements and older system limits](docs/launch.en.md) for other supported versions. Clone or extract the project into a writable directory. The first build needs an internet connection to download missing dependencies.

| Platform | Start in English from the project directory | Desktop entry |
| --- | --- | --- |
| Windows | `.\start.cmd --lang=en` | Double-click [start.cmd](start.cmd) |
| macOS Intel or Apple Silicon | `./start.command --lang=en` | Double-click [start.command](start.command) |
| Linux including Ubuntu and Debian | `sh ./start.sh --lang=en` | Run [start.sh](start.sh) in a terminal |

All three launchers use [scripts/start.mjs](scripts/start.mjs). You can also run `node scripts/start.mjs` or `node scripts/start.mjs --lang=en` from the project root. The launcher checks dependencies, builds the console, runs the Java tests and checks the packaged JAR. Once startup checks and recovery finish, it opens [the local workspace](http://127.0.0.1:8080). Keep the terminal open and press Ctrl+C to stop the service.

If a running RelayDesk instance on that port passes its readiness check, a normal launch reuses it without checking for code changes. Stop the service before updating the source or switching ports. Run only one service per data directory.

The first visit defaults to Simplified Chinese. Use `--lang=en` to open the console in English. Switching languages keeps your edits without resubmitting the form. Built-in templates and examples have English previews. The console preserves your input, saved messages and recipient data. API fields, values and CSV headers and formats stay unchanged. [中文操作手册](docs/guide.md)

These options work with all three launchers and the Node.js command.

| Option | Effect |
| --- | --- |
| `--lang=zh` or `--lang=en` | Set the language of the prompts and the page that opens. By default, prompts follow the system locale and the console uses the browser’s saved preference. |
| `--port=8081` | Select a different local port. If another application owns the port, the launcher exits and leaves that application running. |
| `--no-browser` | Run the service in the terminal without opening a browser. |
| `--build-only` | Prepare the runnable JAR and exit. |
| `--rebuild` | Force a fresh build and verification even when the source and JAR are unchanged. |

The launcher always runs from the project root. H2 stores its files in the `data/` directory there. After a successful build, it records checksums of the source and JAR. If both still match, it reuses the verified package. The check includes report rules shared by the console and server. It reuses dependencies that match the lockfile and runs `npm ci` if they are missing or out of date. Keep the network available for that step.

### Build and start manually

```sh
git clone https://github.com/YufeiWang-cn/RelayDesk.git
cd RelayDesk
npm --prefix web ci
npm --prefix web run build
mvn -f server/pom.xml -Pweb clean verify
java -jar server/target/relaydesk-0.1.0.jar
```

Open **[http://127.0.0.1:8080](http://127.0.0.1:8080)**. A new workspace starts with six templates and eight sample tasks. The Vue console and Spring Boot service ship in one JAR. On later visits, run just the last command from the same directory.

Vite records the paths and checksums of [build inputs](web/build-inputs.txt) and output files. A separate preview build with `--outDir` writes its manifest to the preview directory. Maven’s `-Pweb` profile uses `web/dist` for packaging. It checks both sets of files before packaging and again during `verify`. This catches additions, deletions and changes to source or output even when timestamps stay the same. If a check fails, run `npm --prefix web run build` and the Maven command again. The `verify` phase also checks the list and contents of static files inside the JAR. Backend tests alone do not require the `web` profile.

When you start the JAR directly, H2 stores tasks and recipient groups in `data/` under the **current working directory**. To start empty, run the JAR by its absolute path from a new directory and append `--relaydesk.seed=false`. This disables sample creation and leaves existing data intact.

Before upgrading, stop the service and back up `data/`. On first startup, RelayDesk fills in missing task summaries and retry links and checks delivery records before starting the scheduler. Large histories can take longer to verify.

## Try a five-recipient delivery

1. As **Author**, choose **New task**. Enter “Weekend pickup reminder” and select **SMS · Parcel pickup reminder**.
2. Select **Use sample**. Optionally add `demo-001` again at the end to see how duplicates merge. Select **Create draft**.
3. Choose **Submit for review**, check the list and confirm. In the task details, switch to **Reviewer**, choose **Approve** and confirm.
4. Switch to **Verifier**, choose **Give final approval** and confirm. The task is now **Ready to send**. No delivery has taken place yet.
5. Switch back to **Author** and choose **Simulate delivery**. Check that four recipients are eligible and one is blocked. Confirm, then open **Recipients & receipts**.

| Demo IDs | First result | Why |
| --- | --- | --- |
| `demo-001`, `demo-002`, `demo-025` | 3 delivered | Ordinary IDs succeed in the simulation. |
| `demo-010` | 1 failed | IDs ending in zero fail on the first attempt. |
| `demo-013` | 1 blocked | RelayDesk blocks this ID and `demo-099` when preparing the list. |

**Completed** means this round has finished. Four recipients were eligible, so the first-try delivery rate is 3 ÷ 4, or **75%**.

Filter receipts by **Failed** and choose **Export CSV** to save the original failure. Select **Retry failed deliveries** and then **Create retry draft**. Only `demo-010` should appear. Repeat steps 3–5 for the retry. This time, expect **one eligible recipient and zero blocked**.

Filter the retry receipts by **Delivered** and export the CSV. Choose **View original** to confirm that the original failure is still on file. Compare the two rows for `demo-010` to see the failure and the successful retry. Check **Delivery insights** for the recovery. Open **Activity** on both tasks to compare the author, reviewer, verifier and delivery time. [View the walkthrough test](web/e2e/walkthrough.spec.ts)

### Compare the three channels

[![RelayDesk local messaging sandbox for SMS, email and RCS](docs/images/relaydesk-en.svg)](docs/images/relaydesk-en.svg)

Create one SMS task, one email task and one RCS task, each with `demo-991, demo-992, demo-993`. Check the failure reasons in **Recipients & receipts**, then request a retry for each task. A temporary failure recovers on retry. A persistent failure keeps its reason. The usual simulation rules apply to other IDs.

| Demo ID | SMS | Email | RCS |
| --- | --- | --- | --- |
| `demo-991` | Temporary failure | Persistent failure | Delivered |
| `demo-992` | Delivered | Temporary failure | Persistent failure |
| `demo-993` | Persistent failure | Delivered | Temporary failure |

The [user guide](docs/guide.en.md) covers template dates, scheduling, rejection, revisions, uncertain writes, stale tabs, retry limits and recovery.

## Task workflow

Authors cannot approve their own tasks. Each review requires a different role. After both approvals, the author can simulate delivery immediately or schedule it for later. **Solid arrows** show changes to the same task. **Dashed arrows** lead to a new draft that needs both reviews again.

[![Task workflow from draft through two approvals to manual or scheduled delivery, with rejection, retry, cancellation, hold and expiry paths](docs/images/workflow-en.svg)](docs/images/workflow-en.svg)

| Try a sample task | Action | What to check |
| --- | --- | --- |
| `RD-1002` Experience day survey | [Revise the rejected task and add the missing survey deadline](docs/guide.en.md#revisions-and-template-dates) | The original keeps its V1 message. The revision uses V2 with the date. |
| `RD-1004` Weekly highlights · Reading list | [Schedule delivery for about 30 seconds from now](docs/guide.en.md#schedule-or-release-a-task) | **Activity** records scheduling and delivery separately and identifies the system as the sender. |
| `RD-1006` Pickup point notification | [Filter failed receipts and export them](docs/guide.en.md#check-results-and-export-csv) | The CSV contains eight failures. Blocked entries stay separate. |
| `RD-1008` Weekend photo exhibition · First session | [Review the same task in two tabs](#review-in-two-tabs) | Only the first decision matching the current version takes effect. |

### Review in two tabs

Open `RD-1008` in two tabs while it is **Pending review**. In the second tab, choose **Admin**, select **Reject** and enter a reason without confirming. In the first tab, approve the task as **Reviewer**. The second tab keeps your comment. Confirming the rejection against the old version triggers a conflict. After refreshing, the task remains in **Final review**. [See the cross-tab tests](web/e2e/tabUpdates.spec.ts) · [How tabs stay in sync](docs/guide.en.md#updates-across-tabs)

### Missed schedules

If the service was offline at the scheduled time, it checks the message’s expiry date first on restart, then the template’s maximum delay. Beyond the limit, a task either expires or goes **On hold**. Only its author can select **Release**. The author then needs to send or schedule it again. [Check the delay limits for all six templates](docs/guide.en.md#delays-and-expiry)

### Recover after an interruption

An interrupted request may still take effect. [Check the result](docs/guide.en.md#recover-after-an-interruption) before continuing. If the browser cannot store a pending check, keep the current tab open without reloading.

| Interrupted action | After reconnecting |
| --- | --- |
| Creating a draft | Stay in the same tab and role. Keep the name, template, date and recipient order unchanged and select **Check previous request**. |
| Editing, reviewing or scheduling | Copy unsaved input. Use **Back to check task** or **Retry refresh** as prompted, then check the version and **Activity**. |
| Requesting a retry or revision | Open the original and choose **Check latest request** if prompted. This reads the history without resubmitting. |
| Changing a group | Choose **Refresh groups** and compare the members before continuing. |

For [isolated records](docs/guide.en.md#task-data-checks), note the affected IDs and reasons. Stop the service and back up the current data. Check for schedules and deliveries newer than the backup before restoring it to avoid duplicate deliveries.

## Delivery insights

**Delivery rate = (first-try deliveries + recoveries) ÷ first attempts.** Each original task counts recipients separately. A recovery must match a failed recipient on the same original task and channel. Blocked recipients, expired entries with no delivery attempt and retry attempts do not increase the denominator.

The sample data starts with 175 delivery attempts. Of those, 159 succeeded and 16 failed. Both retry scenarios below start with **unchanged sample data**. Choose one path, since each original task allows one actual retry delivery. If you have completed the walkthrough, the console also counts your new tasks.

| Scenario | First attempts | First-try deliveries | Recoveries | Undelivered | Delivery rate |
| --- | ---: | ---: | ---: | ---: | ---: |
| Initial data | 175 | 159 | 0 | 16 | 90.9% |
| Retry all eight failures on `RD-1006` | 175 | 159 | 4 | 12 | **93.1%** |
| The same retry expires before delivery | 175 | 159 | 0 | 16 | 90.9% |

[![Delivery insights showing the delivery rate, channel breakdown, undelivered messages, expired tasks and scheduler status](docs/images/insights-en.png)](docs/images/insights-en.png)

To reproduce the expiry case, schedule the retry, stop the service before it is due and restart it six minutes after the scheduled time. The pickup reminder allows five minutes of delay. All eight recipients count as **Not sent** on the expired retry.

Select a channel, then click a count under **Undelivered** to see the IDs. After the completed retry, only `demo-020`, `demo-040`, `demo-060` and `demo-080` remain on `RD-1006`. **Export undelivered list** saves all remaining records for the selected channel. Pending delivery checks pause exports for the affected channel and **All channels**. If an earlier retry blocked an ID, the report shows its last actual attempt.

**View original** still shows all eight initial failures. For expired tasks, export **Not sent** and **Blocked** entries separately. The CSV records when the system marked the task as expired. [How the figures are calculated](docs/guide.en.md#metric-definitions) · [CSV fields](docs/api.en.md#8-export-receipts-for-completed-or-expired-tasks)

**A scheduled delivery is overdue. What should you check?** At the bottom of **Delivery insights**, look at [Scheduler status](docs/guide.en.md#scheduler-status). Check the number of due tasks and the longest wait. Expand **Scheduler details** to inspect the last successful scan and the counts of automatic deliveries, holds and errors. You can also call [`GET /api/scheduler`](docs/api.en.md#scheduler-status) directly.

## Architecture

The browser loads one page of summaries at a time and fetches related records when you open a task. One process runs the packaged JAR against one database. Startup checks reconcile retry history and schedules before the task API, scheduled delivery and background checks begin. Manual actions and the scheduler share the same domain rules and storage. Scheduled work continues after you close the browser as long as the service is running.

[![The Vue console calls Spring Boot over HTTP. The API and scheduler share Java domain rules and JDBC storage. Local H2 keeps tasks and recipient groups in separate tables.](docs/images/architecture-en.svg)](docs/images/architecture-en.svg)

### Code map

| Module | Responsibility |
| --- | --- |
| [Language selection](web/src/i18n.ts) · [Built-in content](web/src/localizedContent.ts) | Translate labels at display time. The console and server share [sample titles](server/src/main/resources/sample-titles.json) and a [bilingual template catalog](server/src/main/resources/template-catalog.json). Search accepts the original or English name. Custom text and differing archived snapshots keep their original wording. |
| [Console state](web/src/taskState.ts) · [Page coordination](web/src/taskDesk.ts) | Keep paged summaries, the legacy full list and related details separate. Handle dialogs, polling and report updates independently. |
| [Startup checks](server/src/main/java/io/relaydesk/StartupReadiness.java) · [Task commands](server/src/main/java/io/relaydesk/TaskCommands.java) | Wait for readiness, check the role, version and request ID, then call the task model. |
| [Console queries](server/src/main/java/io/relaydesk/WorkbenchQueries.java) · [Task reads](server/src/main/java/io/relaydesk/TaskQueries.java) | Plan queries and load related records. Count and page through tasks in the same read-only transaction. |
| [Task storage](server/src/main/java/io/relaydesk/TaskStore.java) · [Recovery](server/src/main/java/io/relaydesk/TaskRecovery.java) | Check versions when writing results. Recheck isolated records, summaries, conflicting sources and due times independently. |
| [Snapshot loading](server/src/main/java/io/relaydesk/SnapshotReader.java) · [Snapshot checks](server/src/main/java/io/relaydesk/SnapshotIsolation.java) | Load the original and each generation of related requests before validating snapshots and their links. Tests can check these rules without a database. |
| [Report follow-up rules](server/src/main/resources/delivery-follow-up.json) | Server reports and browser calculations for the legacy API use the same ordered decision table to turn stable status codes into suggested actions. |

### Design choices and trade-offs

| What can happen? | How RelayDesk handles it | Code and tests |
| --- | --- | --- |
| A draft is saved but the response is lost | The original tab keeps a digest of the input and a random request ID. The server checks that ID for duplicates and verifies the content and creating role. | [Pending drafts](web/src/pendingDraft.ts) · [Task API](server/src/main/java/io/relaydesk/TaskApi.java) |
| The list or template changes after approval | Each task keeps a snapshot of its message, dates and recipients. Revisions and retries have separate IDs and approval histories. | [Task model](server/src/main/java/io/relaydesk/domain/Task.java) · [Revision comparison](web/src/RevisionComparison.vue) |
| The author removes a schedule just as delivery starts | A conditional update checks the version and writes the state, individual receipts and events in one row. The conflicting operation must read the latest result. | [Scheduler](server/src/main/java/io/relaydesk/ScheduledDelivery.java) · [Snapshot storage](server/src/main/java/io/relaydesk/TaskStore.java) |
| Two tabs edit the same task | Tabs on the same origin exchange only task IDs and versions. Each tab checks with the server and preserves work in progress. Version checks prevent stale saves. | [Tab notifications](web/src/taskUpdates.ts) · [Two-tab tests](web/e2e/tabUpdates.spec.ts) |
| The service stops during a batch | On restart it resumes outstanding checks from the database, evaluates expiry and delay limits against the current time and preserves existing receipts. | [Restart tests](server/src/test/java/io/relaydesk/FileRecoveryTest.java) |
| One record is unreadable or inconsistent | RelayDesk isolates the snapshot and flags gaps in the totals. Other tasks can continue. The service rechecks the schedule after recovery. | [Isolation](server/src/main/java/io/relaydesk/SnapshotIsolation.java) · [Pagination with 1,000 tasks](server/src/test/java/io/relaydesk/TaskPageTest.java) |
| A retry succeeds after an initial failure | The server matches retries by original task, channel and recipient ID. The combined list and each round of receipts have separate exports. | [Delivery report](server/src/main/java/io/relaydesk/DeliveryReport.java) · [CSV export](server/src/main/java/io/relaydesk/ReceiptExport.java) |

The service listens on the local loopback address by default. All three channels use repeatable simulation rules without carrier or email integrations. Use fictional content and keep access local.

The console initially requests eight summaries and the overall counts. It groups consecutive keystrokes into one search and queries immediately when you paste or clear text. The server applies search, channel and status filters before pagination. Opening task details loads the message, receipts and linked requests.

While the list or report is visible with no dialog open, the browser checks a change token every 2.5 seconds and queries again when it changes. Reports refresh independently, so ordinary draft edits do not force recalculation. On startup the service rebuilds missing summaries and schedule indexes from historical snapshots in batches. It counts records awaiting verification separately from isolated records and rechecks the latter in the background, preserving the original message. Both the [console API](docs/api.en.md#console-summaries-and-delivery-insights) and the original [cursor-based list API](docs/api.en.md#task-list-pagination) remain available.

## Build and verify

Pushes to `main` and pull requests trigger launcher checks, a console build, Java tests and Chromium tests against the packaged application. Ubuntu 24.04, Debian 12 and macOS jobs on x64 and ARM64 use temporary directories to test startup, shutdown, readiness, the browser URL and H2 persistence after a restart. Debian runs in native containers sharing the Ubuntu host kernel.

To build the Vue 3 console and Spring Boot service as one JAR and run the complete browser suite, start in the repository root.

```sh
node --test scripts/start.test.mjs
# Skip npm ci if the installed dependencies already match the lockfile.
npm --prefix web ci
npm --prefix web run build
mvn -f server/pom.xml -Pweb clean verify

cd web
# Install Chromium before the first browser test.
npx playwright install chromium --only-shell
npm run test:e2e
```

The browser tests use the packaged JAR with a separate in-memory database on port `18479`. [GitHub Actions](.github/workflows/verify.yml) runs the full suite on Linux and exercises the platform launchers. The Windows x64 and ARM64 jobs check the OS, Node.js and Java architectures, build from a clean checkout with `start.cmd`, verify JAR reuse and start the service with in-memory H2 to check the readiness API and home page. To run a verified build directly from the project root, use `java -jar server/target/relaydesk-0.1.0.jar`. The default bind address is `127.0.0.1`.

The [regression testing guide](docs/verification.en.md) lists exceptional cases, boundaries, expected results and individual tests. File recovery tests cover an abrupt H2 shutdown and reopening the database. Power loss and hardware failures are outside their scope. To check just the walkthrough and language switching after packaging, run `npm --prefix web run test:e2e -- walkthrough.spec.ts language.spec.ts` from the repository root.

For development, stop any packaged instance first. Open two terminals in the project root. Run `mvn -f server/pom.xml spring-boot:run` in one and `npm --prefix web run dev` in the other. Open the local URL printed by Vite. It proxies `/api` to port `8080`.
