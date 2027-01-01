# RelayDesk user guide

[English home](../README.en.md) · [Start RelayDesk](launch.en.md) · [中文操作手册](guide.md) · [API reference in Chinese](api.md)

RelayDesk simulates SMS, email and RCS delivery on your computer. Use demo IDs only. Anyone with access to the console can change roles. **Demo roles do not authenticate users.**

Select **English** or **简体中文** (Simplified Chinese) in the upper-right corner. The selected language is highlighted. On narrow screens the Chinese label shortens to **中文**. Dialogs show the language you can switch to. Your browser remembers your choice for this address if local storage is available. Task names, group names and reviewer comments stay as entered. Changes to examples such as `RD-1006` persist across restarts.

## Send your first message

1. Under **Demo role**, choose **Author**. Open **Tasks → New task**, name the task and choose **Parcel pickup reminder**. You can also start from **Message templates → Use template**.
2. Enter `demo-001, demo-002, demo-003, demo-010, demo-013`. Check the preview and choose **Create draft**.
3. Choose **Submit for review**. Check the recipient IDs and blocked entries before confirming. Submission locks the draft.
4. Switch to **Reviewer** and choose **Approve**. Switch to **Verifier** and choose **Give final approval**. Confirm each decision. The task is now **Ready to send**.
5. Switch back to **Author**, choose **Simulate delivery** and confirm. Open **Recipients & receipts**. Expect three deliveries, one failure (`demo-010`) and one blocked recipient (`demo-013`). **Completed** means processing finished. Individual receipts tell you who received the message.

Either reviewer can **Reject** with a reason. No role can review its own task or perform both reviews. **Admin** can take one review on another role’s task, manage groups and cancel eligible tasks. The creating role (**Author** or **Admin**) submits, schedules, sends and retries its own tasks.

## Prepare recipients and groups

Enter up to 100 IDs from `demo-001` to `demo-999`, separated by commas, spaces or line breaks. The limit applies before duplicates are removed. RelayDesk keeps the first occurrence of each ID. It blocks `demo-013` and `demo-099`. Include at least one eligible recipient.

In **Recipient groups**, name the current list and choose **Save group**. In another draft, select the group and choose **Add to list**. Check any membership changes. If merging would exceed 100 unique IDs, your input stays unchanged.

**Update group** replaces all members. **Delete group** removes the saved group. Both require confirmation. Existing tasks keep their own recipient lists.

## Edit or revise a draft

Choose **Edit draft** and then **Save changes**. Changing the name or list preserves the message. Switching templates uses the new message and channel. Retry drafts are read-only.

Search for `RD-1002`, the rejected **Experience day survey**.

1. As **Author**, choose **Revise draft → Create revision draft**. This preserves the original and its rejection reason.
2. Choose **Edit draft** and add a future **Survey deadline**. Check the preview and save to upgrade the sample’s V1 message.
3. Open **Compare** to check both messages, dates and recipient changes. Submit the revision for both reviews. If rejected again, revise that latest version.

New **Feedback invitation** and **Event registration** messages require a survey deadline or event date. Choose today or later in UTC. The message expires at midnight UTC immediately after that date.

## Schedule or release a task

On a **Ready to send** task such as `RD-1004`, choose **Schedule** and confirm a future local time. If the clock moves back, select the UTC offset. Skipped times are invalid. Keep the service running. You can close the browser and later check planned and actual times in **Activity**.

Within the delay limit, **Unschedule** removes a pending schedule and keeps approvals. **Cancel task** ends the task.

| Template | Maximum delay | After the limit |
| --- | ---: | --- |
| Parcel pickup reminder | 5 min | Expired |
| Event registration | 15 min | Expired |
| Feedback invitation, Exhibition invitation | 30 min | On hold |
| Welcome message | 60 min | On hold |
| Weekly highlights | 120 min | On hold |

A weekly message scheduled for 9 a.m. can still run at exactly 11 a.m. A later check puts it **On hold**. Only the creating role can choose **Release**, then send or reschedule it.

**Content expiry takes precedence**, including after a restart. Once the message expires, submitted tasks awaiting review or delivery, including held tasks, expire too. Waiting receipts become **Not sent**. Blocked entries stay blocked. Expired tasks cannot resume.

## Retry failures and reapply

On the completed five-recipient task, choose **Retry failed deliveries → Create retry draft**. Only `demo-010` is included. Complete both reviews again and simulate delivery. That recipient now succeeds. **View original** still shows the initial failure.

Each original task allows **one actual retry delivery** using the original channel, message and failed recipients. IDs ending in zero fail initially. Those divisible by 20 still fail on retry. Three other IDs simulate channel-specific outcomes.

| ID | SMS | Email | RCS |
| --- | --- | --- | --- |
| `demo-991` | Recovers on retry | Fails again | Delivered |
| `demo-992` | Delivered | Recovers on retry | Fails again |
| `demo-993` | Fails again | Delivered | Recovers on retry |

Use **Reapply** for a cancelled or rejected unsent retry while the message remains valid, or for a cancelled revision to keep your edits. Each new draft needs both reviews. Schedules do not carry over.

Older events such as `RD-1003` lack a saved date. Verify the event is still active when prompted, including at any new scheduled time.

## Check results and export CSV

Open **Delivery insights** and select a channel. Delivery rate equals first-try deliveries plus recoveries, divided by first attempts. Blocked recipients and expired tasks are excluded. Each original task counts recipients separately.

- Click a count under **Undelivered** to see recipient IDs, last attempts and follow-up advice. **Export undelivered list** downloads the displayed selection.
- Open `RD-1006` and choose **Recipients & receipts → Failed → Export CSV**. Expect eight rows in `relaydesk-RD-1006-FAILED.csv`. The export uses the filter selected at click time. Closing the task cancels a pending download.
- Expired tasks offer all, **Not sent** or **Blocked** receipts. Their timestamps show when the system recorded expiry. Both languages use the same CSV columns and values, UTF-8 with a BOM and UTC times.

**Scheduler status** covers all channels. If the longest wait keeps growing, open **Scheduler details** and compare the latest scan and successful scan. A successful scan can still include individual processing errors. Counts reset at restart.

## Recover after an interruption

Use **Refresh data** to check changes made elsewhere. If a startup check blocks a request, wait until the service is ready and retry. After a connection loss, the earlier request may still take effect.

| Situation | What to do |
| --- | --- |
| No response after creating a draft | Stay in the same tab and role. Keep the name, template, date and recipient order unchanged. Choose **Check previous request** and compare the saved task before opening it. |
| An edit or decision is **Unverified** | Copy any unsaved input, then use **Back to check task** or **Retry refresh**. If the server repeatedly returns the same version, review **Activity** first. After five seconds, **Accept current version and resume** can restore controls, but the original request may still arrive. |
| Unclear retry or revision result | Open the original and choose **Check latest request** if offered. This reads the linked history without submitting another request. |
| Group change unconfirmed | Choose **Refresh groups** and compare members before continuing. |
| Insights are stale or exports paused | Check the affected task and refresh. Pending delivery checks can pause advice and exports for that channel and **All channels**. Historical verification or isolated records can also block the combined export. |

If the browser cannot store pending checks, keep the page open without reloading. Otherwise you can reload the same tab to continue.

For isolated records, open **View flagged IDs and recovery steps**. Record the IDs and reasons. Avoid recreating, resending or manually changing affected records. Stop the service and back up the current `data/` directory before restoring a trusted backup. Check for deliveries or schedules newer than the backup to avoid duplicates. Restart and choose **Check again**.
