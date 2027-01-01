# RelayDesk user guide

[English home](../README.en.md) · [Start RelayDesk](launch.en.md) · [中文操作手册](guide.md)

Select **English** or **简体中文** (Simplified Chinese) in the upper-right corner of the console. The current language is highlighted. On narrow screens the Chinese label shortens to **中文**. You can also switch languages in a dialog’s title bar. The button shows the language you can switch to.

Your browser remembers your choice for this address if local storage is available. If storage is disabled, you can still switch languages on the current page. You can also start the launcher with `--lang=zh` or `--lang=en`. Form input, task titles, group names and reviewer comments stay as entered. English previews use the built-in template ID and version to select a translation. Historical or custom messages that differ from that version keep their original wording. Saving, verification and exports use the original data.

[Five-recipient walkthrough](../README.en.md#try-a-five-recipient-delivery) · [API reference](api.en.md) · [Regression testing guide](verification.en.md)

RelayDesk simulates SMS, email and RCS delivery on your computer. Use demo IDs only. Start with the walkthrough above, or choose a topic below. Changes to the built-in tasks with `RD-` IDs, such as `RD-1006`, persist across restarts.

| What would you like to do? | Sections |
| --- | --- |
| Send a first message | [Enter five IDs by hand](#send-your-first-message) |
| Switch roles or check a request | [Demo roles](#demo-roles) · [Updates across tabs](#updates-across-tabs) · [Interrupted requests](#recover-after-an-interruption) · [Task data checks](#task-data-checks) |
| Prepare the recipient list and message | [Groups](#prepare-recipients-and-groups) · [Edit a draft](#edit-or-revise-a-draft) · [Revisions and template dates](#revisions-and-template-dates) |
| Schedule delivery or handle a delay | [Scheduling](#schedule-or-release-a-task) · [Delays and expiry](#delays-and-expiry) · [Scheduler status](#scheduler-status) |
| Check results or submit another request | [Export CSV](#check-results-and-export-csv) · [Retry failures](#retry-failures-and-reapply) · [Reapply](#reapply) · [Delivery insights](#delivery-insights) |

## Send your first message

1. Under **Demo role**, choose **Author**. Open **Tasks → New task**, name the task and choose **Parcel pickup reminder**. You can also start from **Message templates → Use template**.
2. Manually enter `demo-001, demo-002, demo-003, demo-010, demo-013`. Check the preview and choose **Create draft**.
3. Choose **Submit for review**. Check the recipient IDs and blocked entries before confirming. Submission locks the draft.
4. Switch to **Reviewer** and choose **Approve**. Switch to **Verifier** and choose **Give final approval**. Confirm each decision. The task is now **Ready to send**.
5. Switch back to **Author**, choose **Simulate delivery** and confirm. Open **Recipients & receipts**. Expect three deliveries, one failure (`demo-010`) and one blocked recipient (`demo-013`). **Completed** means processing finished. Individual receipts tell you who received the message.

## Demo roles

Choose **Demo role** in the top bar or task details. All roles can view tasks and receipts. Only **Author** and **Admin** can use **Recipient groups** on the creation and editing forms. All roles can query groups through the API.

| Role | Available actions |
| --- | --- |
| Author | Create tasks and manage groups. Edit, submit, send, schedule, cancel, retry or revise tasks you created. |
| Reviewer | For a task in **Pending review**, choose **Approve** or **Reject**. Rejection requires a reason. |
| Verifier | For a task in **Final review**, choose **Give final approval** or **Reject**. Rejection requires a reason. |
| Admin | Create and manage your own tasks, maintain groups and cancel unfinished tasks that still allow manual action. You can perform one review on another role’s task. |

**No role can review its own task or perform both reviews.** Try approving an author’s task as **Admin**. Once it reaches **Final review**, the admin can no longer approve or reject it. Switch to **Verifier**. Tasks created by **Admin** also require other roles to review them.

**Demo roles do not authenticate users.** Anyone with console access can switch roles. The server checks the selected role for each action. During a review it also checks the creation and approval history. If an older task has no recorded creator, **Author** can continue processing it. Past events retain the **Not recorded** label.

## Updates across tabs

Open two tabs at the same address in one browser. Choose **Unschedule** in one tab. When you return to the other, you can check the result immediately, even before the original delivery time. Tabs share task IDs and versions, plus the source ID for a derived task. The receiving tab fetches the latest snapshot from the server. Notifications exclude demo roles, messages and recipient lists.

During confirmation, links to the original task and previous version are disabled to protect unsaved rejection comments. If a linked task fails to load, choose **Try opening linked task again** in the current dialog. If an update arrives while you edit or confirm, keep a copy of your input and leave the confirmation screen to check the latest state. Use **Refresh data** in the top bar when notifications are disabled, the other tab is in a different browser or an API request changed the task directly.

## Recover after an interruption

After a connection loss, the earlier request may still take effect. Check its result before deciding what to do next.

| Situation | What to do |
| --- | --- |
| No response after creating a draft | Stay in the same tab and role. Keep the name, template, date and recipient order unchanged. Choose **Check previous request** to read the latest task and related history. Compare the saved task before opening it. If it changes again during confirmation, compare again. A failed lookup keeps the original request ID. New requests check the 100-entry limit before removing duplicates in input order. Adding a group with no new members preserves the input and the prompt. |
| No response after saving an edit | The form keeps the input and pauses saving. Copy unsaved text, then choose **Back to check task**. If the refresh fails, reconnect, choose **Retry refresh** and verify the recipients before submitting for review. |
| Connection lost after confirming a schedule or review | The console checks automatically. If the task is still **Unverified**, reconnect and choose **Retry refresh**. Actions stay disabled until verification. Closing and reopening the task preserves the warning. |
| Unclear retry or revision result | Refresh or reload the console, or open the original to check linked requests. The console reads the history and verifies the request type, source, generation and previous request ID without resubmitting. |
| Another page changed a group | **Add to list** reads the latest members. If the group changed, check the new list before choosing **Confirm addition**. If the group was deleted or is temporarily unavailable, your input stays unchanged. |
| No response after creating, updating or deleting a group | The panel queries the groups again. If a deleted group is missing from the list and some records are isolated, it checks that ID separately. You can still use other available groups. A failed read preserves your input. Reconnect and retry the check when prompted. If the result differs from what you expected, choose **Refresh groups** and compare the members before continuing. |
| Insights are stale or exports paused | [Check the affected task](#delivery-insights) and refresh. Pending delivery checks can pause advice and exports for that channel and **All channels**. Historical verification or isolated records can also block the combined export. |

**If the server returns the same version**, automatic checks, manual refreshes and list updates leave the task **Unverified**. Check **Activity** first. After repeated checks and at least five seconds in this state, you can choose **Accept current version and resume**. The console reads the task once more. The original request may still take effect later. If a saved draft is temporarily isolated, the console keeps its request ID. After recovery, choose **Check previous request** to retrieve it.

If your browser allows session storage, you can reload the same tab and continue checking. For creation, the tab stores only a digest of your input and a random request ID. For edits, reviews and schedules it stores the task ID, previous version and start time. It also stores the channel if the action can affect delivery totals. For related requests the tab records the type, source ID and generation. After a reload, the console checks the task snapshot and counts the wait from the original start time. Session storage excludes titles, messages and recipients. If the browser cannot store pending checks, keep the page open without reloading until you verify the result. Creating the same draft again after confirming success makes a separate task.

Each task is checked independently after a reload. Updating another draft does not restart an ongoing check. If one read fails, only that task remains **Unverified**. Other tasks and draft creation stay available. If a retry or revision was saved but the next read failed, note the request ID shown and choose **Check latest request**. This only reads the history.

For example, your request included only `demo-001`, but another tab changed the list to `demo-002`. The count is unchanged even though the recipient changed. Compare the IDs before opening the latest draft. Before submission, the confirmation dialog shows every ID and marks the blocked entries. Return to editing if the list is wrong.

**Try a version conflict.** Open a task in **Pending review**, such as an untouched `RD-1008`, in two tabs. In the second tab choose **Admin**, select **Reject** and enter a reason without confirming. In the first tab, approve the task as **Reviewer**. The second tab keeps your comment and warns that the task changed. Confirming rejection with the old version produces a conflict. After refreshing, the task remains in **Final review**. If you wait until the second tab shows **Final review** before opening the rejection form, **Admin** will be rejecting the task at that later stage.

## Task data checks

The task list shows eight summaries per page. Searches and filters cover all pages. While you type, the console waits about 200 milliseconds after the last input, including successive Chinese input method entries and emoji. Pasting, clearing, changing filters and changing pages trigger immediate queries.

Opening a task loads its message, recipients and related requests. If the list changes during the read, the console verifies linked versions even when a related task has disappeared from the current filter. If the list changes again, it checks again. Reopen details if it still cannot verify the result. **Delivery insights** queries server totals separately. While the list or report is visible and idle, the browser checks for changes every 2.5 seconds. A failed read leaves the last successful result visible. Choose **Retry** once the connection recovers.

The service checks historical records each time it starts. The [launcher](launch.en.md) opens a browser when the service is ready. If you see **Checking stored data** in an open tab, wait for the service to become ready before refreshing. An action that returned this message was never submitted. A lost connection still requires the [interruption checks](#recover-after-an-interruption).

After the startup check, the console shows the number of historical tasks still awaiting verification separately. Only confirmed problems count toward the isolated total. Open **View flagged IDs and recovery steps** to see reasons.

- The service checks snapshot IDs, versions, receipts and the dates in event and survey messages. An explicit V1 message stays intact. If both the version and variables are missing but the message still ends with a matching V2 date field, the service isolates it for review, even with trailing whitespace.
- For tasks that can still be sent, it checks the fixed list of blocked IDs, uniqueness, the recipient limit and the eligible count. Review history must match the current stage. Older events may lack a recorded role. If a known submitter and reviewer are the same, the service pauses the task even if the creator is unknown.
- Before scheduling, the service restores retry links, then checks each generation of requests. A pending retry must match the original channel, message and ordered list of failed IDs. A missing or unverifiable original, a previous actual retry or conflicting generations pause that retry. Historical receipts for finished tasks stay intact.
- If the delivery record and retry snapshot disagree on the source ID, expand the flagged details and check all affected original IDs. Those originals cannot create or send retries until the conflict is resolved. Duplicate IDs, more than 100 entries or a fully blocked list of failures prevent creation of a retry and prompt you to review the records. Older retries without an actual delivery attempt leave the last actual delivery ID intact.
- A revision or retry referring to itself is flagged. If the scheduled time conflicts with the latest valid scheduling event, dispatch pauses. For older events without a readable planned time, the service uses its existing snapshot checks.

To recover isolated records, follow these steps.

1. Note the IDs and reasons. Pause work on those tasks. Avoid recreating, resending, deleting or manually changing affected records or version numbers.
2. Before restoring local files, stop the service and back up the current `data/` directory. Check the backup time and any later deliveries and schedules to avoid duplicates. Restore only from a trusted backup. It may lack tasks completed since it was taken.
3. Restart and choose **Check again**. The service rereads snapshots, brings valid records back into use and corrects the due-time index. It keeps existing tasks intact when initializing samples.

For a read-only check, use the local [task diagnostics API](api.en.md#task-diagnostics). It returns only IDs and error categories, excluding message content and recipient lists.

## Prepare recipients and groups

Enter up to 100 IDs from `demo-001` to `demo-999`, separated by commas, spaces or line breaks. The limit applies before duplicates are removed. RelayDesk keeps the first occurrence of each ID. It blocks `demo-013` and `demo-099`. Include at least one eligible recipient.

1. In **New task** or **Edit draft**, enter `demo-002, demo-013`. Expand **Recipient groups**, name the current list and choose **Save group**. The local database stores the group separately, so cancelling the draft keeps the group.
2. Open another draft and enter `demo-005, demo-002`. Select the group you saved and choose **Add to list**. Check any membership changes before confirming.
3. The merged list is `demo-005, demo-002, demo-013` in order of first appearance. Only one `demo-002` remains and `demo-013` will be blocked. If merging would exceed 100 unique IDs, your input stays unchanged.

**Update group** replaces all members of the selected group with the current list. **Delete group** removes the saved group. Both require confirmation. **Tasks keep the recipient list saved with them.** Updating or deleting a group leaves existing drafts, approvals and delivery results intact.

The panel skips unreadable groups and shows how many are affected. Before adding a group, it rereads only the selected ID. If the group is isolated or deleted, or the service is unavailable, the form keeps your current list.

## Edit or revise a draft

Open an ordinary or revision draft you created and choose **Edit draft**. You can rename it, switch templates or edit recipients. Changing only the name or list preserves the message. Switching templates uses the new message and channel.

Try `demo-001, demo-001, demo-013`. Two recipients remain after merging duplicates, and one will be blocked. Choose **Save changes**. The task ID stays the same and **Activity** lists the changed fields. Saving the same content again leaves the version and history unchanged.

Submission locks the draft. Retry drafts are read-only. If another page has saved a new version, copy your unsaved input before returning to details to check the latest version.

## Revisions and template dates

The rejection reason on `RD-1002` is “Please add the survey deadline to the invitation.” Recipients do not see the task name. The recipient needs the date in the message itself.

1. As **Author**, search for `RD-1002` and open **Experience day survey**. Choose **Revise draft**, check the reason, then choose **Create revision draft**.
2. The new draft keeps the previous V1 message and all 36 recipients. Choose **Edit draft** and add a future **Survey deadline**. Check the date at the end of the preview and choose **Save changes**. If you keep the survey template, you must supply the deadline before submitting.
3. Open **Compare** to check the original V1 and revised V2 messages and dates. You can also compare names, channels, added and removed recipients and the order of common IDs. This reveals replacements even when the count is unchanged.
4. Submit for review. Switch to **Reviewer** and then **Verifier** to check the changes. You can revise a rejection at either stage this way.

The original stays **Rejected** with the same reason and review time. Use **View previous** and **View revision** to move between records. If the latest version is rejected again, revise that version based on its new rejection reason. You cannot use a revision to change the recipient list for a retry.

**Template and task versions are tracked separately.** The V2 **Feedback invitation** template requires a survey deadline. V2 **Event registration** requires an event date. When you select one of these templates for a new or existing draft, choose today or later in UTC. The server generates and saves the message. Changing the date uses the current template version. Retries reuse the original message. [Date variables and snapshots](api.en.md#date-variables-and-snapshots)

If the form stays open past midnight UTC, the date hint, preview and save button update together. You may rename a draft or edit its list while retaining an old message whose date has passed. Update the date before submitting for review.

## Schedule or release a task

1. As the role that created the task, open a **Ready to send** task such as an unchanged `RD-1004`. Choose **Schedule** and set a local time about 30 seconds in the future.
2. Check the planned time, eligible count and latest automatic delivery time. Choose **Confirm schedule**. The task becomes **Scheduled** and eligible recipients still show **Waiting**.
3. Keep the details open. When delivery is due, the console checks automatically and switches to receipts when processing finishes. You can also close the browser and leave the service running. Later, check **Activity** for the scheduling role, planned time and actual delivery time recorded by the system.

By default, the form suggests five minutes from now. For a dated message, the suggestion is at least 30 seconds before expiry. The field stays empty if there is too little time. If you manually pick a time in the final 30 seconds, polling or a backlog may delay delivery until after expiry. Choose **simulate delivery now** to review and confirm immediate delivery instead. Even a time buffer cannot guarantee delivery.

When the local clock moves back, choose the UTC offset to distinguish repeated times. For example, in New York the first 01:30 on that day uses UTC-04:00 and the second uses UTC-05:00. The suggested time preserves the intended future instant. You cannot submit a time skipped when clocks move forward.

Before delivery, while the message is valid and the delay limit has not passed, choose **Unschedule** and confirm. This preserves approvals and returns the task to **Ready to send**. You can send immediately or schedule it again. **Cancel task** ends the whole task. If the task becomes due at the same time, only the first result matching the current version is saved. When details load a newer version from another tab, the old scheduling success message clears.

## Delays and expiry

After you restart with the same database, RelayDesk checks message expiry before the scheduled time and delay. It processes up to 100 tasks per batch. With a backlog, each run handles at most five consecutive batches and checks after each batch whether one second has elapsed. At either limit the service pauses for two seconds before continuing.

Each scan covers records due at its start, ordered by next check time and then by insertion order. Cancellations or schedule changes between batches do not move the next batch’s starting point. One unreadable record does not stop the rest. The next scan starts at the front of the queue, including records that could not be written in the previous scan.

**Content expiry takes precedence.** A survey deadline or event date expires at midnight UTC immediately after that date. You cannot schedule delivery at or beyond that instant. Tasks in **Pending review**, **Final review**, **Ready to send**, **Scheduled** or **On hold** automatically become **Expired**. Waiting receipts become **Not sent**. Blocked entries stay blocked. Ordinary and revision drafts still allow date changes. Retry drafts do not.

| Template | Maximum delay | After the limit |
| --- | ---: | --- |
| Parcel pickup reminder | 5 min | Expired |
| Event registration | 15 min | Expired |
| Feedback invitation, Exhibition invitation | 30 min | On hold |
| Welcome message | 60 min | On hold |
| Weekly highlights | 120 min | On hold |

A weekly message scheduled for 9 a.m. can still run at exactly 11 a.m. A later check puts it **On hold**, keeps the receipts and clears the schedule. Only the creating role can choose **Release** and confirm. After release, choose **Simulate delivery** or **Schedule** separately. The creating role or an admin can also cancel the task.

**The server clock determines the cutoff.** Once a submitted message expires or a scheduled task strictly exceeds its delay limit, wait for the service to process it. Cancellation, rejection and schedule removal cannot change the outcome while you wait. Exactly at the maximum delay, delivery is still allowed. Drafts can still be cancelled. Held tasks with valid content can be released or cancelled. Expired tasks cannot resume. [Scheduling API and boundary cases](api.en.md#10-schedule-or-unschedule-delivery)

## Check results and export CSV

Search for the completed `RD-1006` and open **Recipients & receipts**. Choose **Failed**, check for **Failed · 8 rows**, then select **Export CSV**. The file `relaydesk-RD-1006-FAILED.csv` contains just the eight failed receipts. Select **Blocked** to check `demo-013` separately.

The export uses the filter selected when you clicked. Changing filters or switching to **Activity** or **Compare** in the same task lets the original download continue. Closing the task details cancels a pending download.

You can also open an expired task in [Delivery insights](#delivery-insights) and download from **Recipients & receipts**.

| Task status | Available filters | Time and source |
| --- | --- | --- |
| Completed | All, Delivered, Failed, Blocked | The delivery completion time records when this task finished. |
| Expired | All, Not sent, Blocked | The filename includes `-EXPIRED-`. The expiry timestamp records when the system logged the event, which can be later than the cutoff after downtime. Rows identify an original or retry. Retry rows include the original task ID. |

The download button is disabled when no rows match. In either language, files keep the same Chinese column headers and CSV values, preserve the original recipient order and use UTF-8 with a BOM and UTC times. Task titles, messages and review comments are excluded. [CSV fields and examples](api.en.md#8-export-receipts-for-completed-or-expired-tasks)

## Retry failures and reapply

**Check older events before retrying.** Event confirmations such as `RD-1003` lack a saved event date. When you create a retry, reapply or send, confirm that the event is still active. For a schedule, check that it will still be active at the planned time. Check the box again after rescheduling. **Activity** records the manual check for new requests, schedules and manual deliveries. A schedule also records the planned time. Older events without confirmations stay unchanged. The system keeps the original V1 message and cannot infer when the event ends. Existing schedules still follow their original policy. Unschedule them if needed.

1. Open the completed task from the [five-recipient walkthrough](../README.en.md#try-a-five-recipient-delivery) as its creator. Choose **Retry failed deliveries**, check the count and select **Create retry draft**.
2. Only `demo-010` is included. The message and channel stay the same. Submit the draft and complete both reviews again. Switch back to the original creating role and simulate delivery. That recipient now shows **Delivered**.
3. Choose **View original** to see the initial failure.

To see recovery and persistent failure together, create a task for `demo-010, demo-020, demo-013, demo-001`. IDs ending in zero fail initially. On retry, `demo-020` still fails because its number is divisible by 20. The retry succeeds for `demo-010`. The blocked `demo-013` and the delivered `demo-001` stay out of the retry draft.

Try the [channel-specific IDs](../README.en.md#compare-the-three-channels) to compare temporary and persistent failures. For `demo-991`, SMS reports **SMS gateway temporarily busy** and recovers on retry. Email reports **Email address not found** and fails again. Older receipts without a recorded reason show **No failure reason on this older receipt**.

| ID | SMS | Email | RCS |
| --- | --- | --- | --- |
| `demo-991` | Recovers on retry | Fails again | Delivered |
| `demo-992` | Delivered | Recovers on retry | Fails again |
| `demo-993` | Fails again | Delivered | Recovers on retry |

**Each original task allows one actual retry delivery.** A completed retry cannot be retried again, even if failures remain. Requests cancelled or rejected before delivery stay in the history and do not consume that attempt. Once the message date has passed, you cannot create or submit a retry draft. Past delivery records stay available.

## Reapply

Suppose the first retry passed both reviews and was scheduled, then someone cancelled the entire task. To send it after all, open that **Cancelled** task as its creator. Select **Reapply** and then **Confirm new request**. The draft shows **Retry · Request 2**. Schedules and approvals do not carry over. Submit the new draft and complete both reviews again.

| Current record | Next step |
| --- | --- |
| Unsent retry cancelled or rejected | Reapply from the original failure receipts. The original message and failed recipients are read-only. You cannot reapply after the message expires. |
| Unsent revision cancelled | Reapply to keep the edits and the original rejection reason. You can continue editing. |
| Revision rejected again | Choose **Revise draft** on that version and address the new reason. The request count starts again at 1. |
| Ordinary task cancelled, retry delivered or task expired | You can review the result. Reapplying is unavailable. |

On the original task, **View retry** or **View revision** opens the latest request. Use **Previous request**, **Next request** and **Request history** to check earlier states and activity. If two tabs reapply from the same record, the service saves one new draft. Even if a replayed API request returns an earlier generation, the console rereads the linked history and opens the latest request. [Reapplication API](api.en.md#reapply-for-an-unsent-task)

## Delivery insights

Open **Delivery insights**, check the delivery rate and select a channel to find tasks with unresolved failures. Choose **View original** to check the original recipients, export receipts or follow up on a retry. Closing task details keeps the selected channel. Choose **Refresh data** to include changes made in other tabs.

Click a count under **Undelivered** to see recipient IDs, the last actual delivery task for each ID and follow-up advice. **Export undelivered list** saves a combined CSV for the displayed selection. If a retry was cancelled, rejected or expired without delivery, the last attempt ID remains the original task ID. When a retry contains both blocked IDs and actual attempts, expand the list to check each ID. Blocked IDs still point to the original task, both on screen and in the CSV. Each original still gets only one actual retry. Pending historical checks or isolated records pause the combined export.

During a background refresh for the same channel, the console keeps the last complete report and its timestamp visible. An export during that refresh uses the displayed result. Several changes close together trigger a single refresh. Confirmed delivery or retry changes in this tab trigger a fresh calculation immediately, even when they came from another page and were discovered in task details. The updated list can still load if the task list query fails.

If the connection drops after sending or requesting a retry and automatic verification fails, the affected channel and **All channels** pause list exports and follow-up advice. Reloading, refreshing manually or seeing a related request in the task list triggers an automatic check of the retry. Only one check per original runs at a time. You can also choose **Check delivery** to open the task, then **Retry refresh** if it is still **Unverified**. Export resumes after verification and a report refresh. Other channels remain available for separate queries and exports.

When local delivery results change, UTC midnight passes or a report query fails, you can still see the previous figures and timestamp. List exports and follow-up advice pause until the report catches up. The console retries after 2, 5 and 15 seconds. If it still cannot update, choose **Refresh data**. This requests the current channel’s report even if templates or task summaries are unavailable. Switching channels shows only the new channel’s results. You can switch directly to another channel or **All channels** after a failed query.

### Check the sample data

The untouched sample has three completed original tasks with 178 recipient entries. Three were blocked before delivery. Of 175 attempts, 159 succeeded and 16 failed. The overall delivery rate is 159 ÷ 175, or **90.9%**.

The two paths below start with the same initial data. Choose one since each original task has one actual retry opportunity.

| What to do with the eight failures on `RD-1006` | Expected results |
| --- | --- |
| Create a retry draft, complete both reviews and simulate delivery | Of eight retry attempts, four recover and four still fail. The overall rate rises to 163 ÷ 175, or **93.1%**. |
| Schedule the retry, stop the service before it is due and restart it six minutes after the planned time | The pickup reminder’s five-minute delay limit has passed. **Expired retries** gains one task with eight entries marked **Not sent**. The eight original failures remain. There are zero retry attempts and zero recoveries. The rate stays at **90.9%**. |

### Metric definitions

| Metric | How it is calculated |
| --- | --- |
| First attempts | First-try deliveries plus initial failures on completed ordinary tasks and revisions. Each task counts the same ID separately. |
| Blocked initially | Blocked recipients on completed original tasks. These do not count as attempts. |
| Completed retries · Attempts | Deliveries plus failures on completed retries, counted separately. |
| Recovered | A full recipient ID that failed on the original task and was delivered by its linked retry on the same channel. Each ID counts once per original task. |
| Undelivered | Initial failures minus recoveries. Tasks with the most undelivered messages come first. |
| Delivery rate | (First-try deliveries + recoveries) ÷ first attempts. Channels with no actual attempts show “—”. |
| Expired tasks | Task counts and totals for unsent and blocked entries, shown separately for originals and retries. Only tasks the system marked **Expired** count. Held, cancelled and rejected tasks are excluded. |

Delivery rates and retry totals are calculated locally from task snapshots. Expired records do not count toward deliveries, failures, recoveries or the delivery rate denominator. Task details and CSV files preserve the original outcome of each round.

### Scheduler status

**Scheduler status** at the bottom of **Delivery insights** covers all channels. It updates every 30 seconds while the page is visible. You can also choose **Refresh** on the card. If a read fails, the last collection time stays visible. Choose **Retry** if the first read fails.

1. Check **Tasks due** and **Longest wait**. The backlog includes schedules whose delivery time has arrived and messages whose expiry check is due. A short backlog can appear between normal batches.
2. If the wait keeps growing, expand **Scheduler details** and compare **Last scan** with **Last successful scan**. A successful scan means the queue query succeeded. Individual reads or processing steps may still fail.
3. **Peak scheduling delay** measures the greatest difference between actual automatic processing and the planned delivery time. **Failures** counts scan, read, processing and startup recovery failures. Repeated failures on the same record count separately. Changed tasks and write conflicts are listed separately.

Only the normal scheduling queue contributes to tasks due and longest wait. If only a summary write failed, the snapshot is valid and its due time matches the stored schedule index, the task stays in that queue. The service rechecks it before acting. Other isolated due checks appear separately and are reviewed in the background.

After recovery, the service uses the original schedule and message validity to decide what to do. A late task can still expire or go **On hold**. Cumulative counts and peak delay reset on restart. For individual deliveries, check the task’s **Activity** and receipts. [Scheduler field definitions](api.en.md#scheduler-status)
