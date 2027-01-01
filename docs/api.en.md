# The complete lifecycle of a task

[简体中文](api.md) · [Project home](../README.en.md) · [User guide](guide.en.md) · [Regression testing guide](verification.en.md)

RelayDesk listens on `http://127.0.0.1:8080` by default. These examples use Bash and curl. The service generates task IDs and event timestamps and returns times in UTC. When scheduling a delivery, the client supplies the planned time with a UTC offset.

Run the sections in order in the same UTF-8 terminal. On Windows, you can use Git Bash. The requests keep the original Chinese sample names for the weekend pickup reminder, weekly reading list, experience day survey and weekend activity group. The examples pass the JSON body to curl through standard input to avoid local code page conversions. When copying a multiline request, put the closing `JSON` marker on its own line with no indentation.

## Startup and readiness

Check `GET /api/readiness` first. Wait for `200` and `{"application":"RelayDesk","ready":true}` before working with tasks. The port may already be open while the service loads the database and restores schedules. During that time, every request mapped to `/api/**` returns `503` with `Retry-After: 2` and the error code `SERVICE_STARTING`. A write that returned this code never reached the business logic. Once the service is ready, the user can confirm it again. After a connection timeout or other service error, check the result before resubmitting to avoid duplicates.

## Demo roles and event history

Include exactly one `X-Relay-Actor` header on every write request. GET requests and CSV downloads work without it. The four local roles let you practice separating responsibilities. They do not authenticate the caller.

Write endpoints that take a body accept a single JSON object. Duplicate fields, a second command after the object, or a number or boolean in place of a string return `400` without executing any part of the request. When you create or edit a task, its title must include at least one visible letter, digit, punctuation mark or symbol. The same rule applies to new group names.

| Header value | Permissions |
| --- | --- |
| `AUTHOR` | Create tasks, manage groups and act on tasks created by this role. |
| `REVIEWER` | Use `APPROVE` or `REJECT` while a task is `PENDING`. |
| `VERIFIER` | Use `CONFIRM` or `REJECT` while a task is in `REVIEW`. |
| `ADMIN` | Create tasks, manage groups and act on its own tasks. Cancel nonterminal tasks while manual action is still allowed. Perform one review stage on a task created by another role. |

The creator cannot review their own task. The role that performed the first review cannot give final approval or reject that task at the second stage. These rules also apply to admins. Use the original creator’s role to edit, submit, send manually, schedule, unschedule or create retry and revision drafts.

Each action records its role in `events[].actor`. For a scheduled `DISPATCH`, the service records `SYSTEM` to distinguish automatic delivery from manual delivery. Older events with no recorded role return `LEGACY`. The `AUTHOR` role manages these older tasks, and the original events stay unchanged. Clients cannot submit actions as `SYSTEM` or `LEGACY`.

## 1. List templates and create a draft

```sh
base=http://127.0.0.1:8080/api
curl -sS "$base/templates"
curl -i "$base/tasks" \
  -H 'X-Relay-Actor: AUTHOR' \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-arrival-1' \
  --data-binary @- <<'JSON'
{"title":"周末到站提醒","templateId":"arrival","recipients":["demo-001","demo-010","demo-013","demo-001"]}
JSON
```

The first request returns `201` with status `DRAFT` and version 1. Repeating it with the same creating role, request key and field values returns `200` and the latest snapshot of the original task. Reusing the key with a different creator, title or recipient order returns `409`. Use a new key for a new task. If the original snapshot is temporarily unreadable, the 409 response also includes `code: "TASK_ISOLATED"`. Keep the key and replay the original request after recovery to check the result.

- A request key contains 1–80 characters drawn from ASCII letters, digits, periods, underscores and hyphens.
- A trimmed title must contain 1–60 Unicode code points. The recipient array must have 1–100 entries. The service checks the count before trimming each entry and removing duplicates in order of first appearance.
- Valid IDs range from `demo-001` to `demo-999`. The service blocks `demo-013` and `demo-099` at creation and rejects a list if every recipient is blocked.
- The returned `content` and `channel` come from the snapshot saved when you chose the template. Clients cannot set the status, receipts, template version or template text directly.

### Date variables and snapshots

`GET /api/templates` returns each template’s `version`, base message `content` and date field description `dateVariable`. When creating a task or changing its template, supply the corresponding `variables` object.

| Template ID | Template version | Example variables |
| --- | --- | --- |
| `survey` Feedback invitation | V2 | `{"deadline":"2099-12-31"}` |
| `event` Event registration | V2 | `{"eventDate":"2099-10-01"}` |
| `arrival`, `weekly`, `welcome`, `exhibition` | V1 | Omit this field. |

Use a `YYYY-MM-DD` string with a four-digit year. The date must be today or later in UTC. Invalid calendar dates, duplicate fields, extra variables or variables that do not match the template return `400`. Changing the date while reusing the same creation key returns `409`. You can replay a legacy request without a date using its original key and body. When the console finds a matching legacy record, choose **Check previous request**.

In a task response, `version` controls concurrent updates and `templateVersion` identifies the selected template version. The task also stores `variables`, the channel and the complete generated `content`. If a legacy task lacks the template version and variables, the service treats it as V1 with empty variables and leaves its message intact. Submitting for review or creating a retry draft checks the saved date again. Expired content returns `409`. You can still use the original key to check the result of a previously successful request.

## 2. Submit, review, verify and deliver

Confirm that section 1 returned `201`, `DRAFT` and version 1, then copy the response’s `id` into the variable below. If you got `200`, check the existing task’s progress before continuing. To start over, create a task with a fresh request key. In an application, read the latest `version` from every response.

```sh
id='replace with the task ID from the response'
act() {
  curl -fsS "$base/tasks/$id/actions" \
    -H "X-Relay-Actor: $3" \
    -H 'Content-Type: application/json' \
    -d "{\"action\":\"$1\",\"version\":$2}" || return 1
  printf '\n'
}
act SUBMIT 1 AUTHOR &&
  act APPROVE 2 REVIEWER &&
  act CONFIRM 3 VERIFIER &&
  act DISPATCH 4 AUTHOR &&
  curl -fsS "$base/tasks/$id"
```

An HTTP error or connection failure stops the sequence. After reconnecting, run `curl -fsS "$base/tasks/$id"` separately and use the current status and version to decide what to do next. Switching demo roles in the same terminal is for local simulation only.

Expect **3 recipients, 5 events and version 5**. Delivery succeeds for `demo-001`, fails for `demo-010` and remains blocked for `demo-013`. The task status `COMPLETED` means the simulation has finished. Check individual receipts to see who received the message.

## 3. Other transitions

| Action | Allowed status | Resulting status |
| --- | --- | --- |
| `SUBMIT` | `DRAFT` | `PENDING` |
| `APPROVE` | `PENDING` | `REVIEW` |
| `CONFIRM` | `REVIEW` | `APPROVED` |
| `DISPATCH` | `APPROVED` | `COMPLETED` |
| [Schedule delivery](#10-schedule-or-unschedule-delivery) | `APPROVED` | `SCHEDULED` |
| `UNSCHEDULE` | `SCHEDULED` | `APPROVED` |
| Automatic delivery within the allowed window | `SCHEDULED` | `COMPLETED` |
| The service applies `HOLD` after the delay limit | `SCHEDULED` | `ON_HOLD` |
| `RELEASE` | `ON_HOLD` | `APPROVED` |
| The service applies `EXPIRE` | `PENDING`, `REVIEW`, `APPROVED`, `SCHEDULED` or `ON_HOLD` when the message expires, or a schedule past its automatic expiry limit | `EXPIRED` |
| `REJECT` | `PENDING`, `REVIEW` | `REJECTED` |
| `CANCEL` | Any nonterminal state unless a system expiry or hold is already due | `CANCELLED` |

To reject a task, provide a string `note`, for example `{"action":"REJECT","version":2,"note":"请核对活动时间"}` (“Please check the event time”). After trimming, the note must contain at most 200 Unicode code points and at least one visible letter, digit, punctuation mark or symbol. Booleans, numbers, whitespace alone and notes made entirely of zero-width characters return `400`.

Rejected, completed, cancelled and expired tasks are terminal. Cancellation, rejection and expiry change `WAITING` to `NOT_SENT` and leave `BLOCKED` unchanged. The service applies the same rule when reading older cancellation and rejection records, preserving their versions and timestamps. A `NOT_SENT` receipt is ineligible for a failure retry or a completed task’s CSV filter because no delivery was attempted.

## 4. Queries and errors

- `GET /api/tasks` returns all available tasks in an array by default, newest first.
- `GET /api/tasks/{id}` returns one task with its receipts and events. If a state change times out, read the details before deciding how to proceed.
- Business errors return `{"message":"…"}`. Invalid input returns `400`. A missing, repeated, invalid or unauthorized demo role returns `403`. A missing task returns `404`. A conflict over state, version or idempotency returns `409`. For concurrent actions, only the first update that matches the version takes effect.

### Console summaries and delivery insights

```sh
curl -fsS -H 'X-Relay-View: summary' "$base/tasks?stage=AUDIT&channel=SMS&page=1&size=8"
curl -fsS "$base/task-changes"
curl -fsS "$base/tasks/RD-1006/family"
curl -fsS "$base/delivery-report?channel=SMS"
```

- `X-Relay-View: summary` enables server-side filtering and pagination. Use `q` for a substring of the title or ID, including English display titles for sample tasks. You can also supply `channel`, `stage` (including `AUDIT` for both review stages), `page` (starting at 1) and `size` (default 8, range 1–100). Omitted filters include all values. Requests beyond the last page return the last valid page. An empty result has page number 1. In summary mode, `size` sets the page length.
- Switching the console language changes the display only. The API still returns original task names, template text, comments, follow-up messages and errors. Clients use status codes for workflow decisions and translate known messages at display time. Exports retain the original column names, order and status codes.
- `GET /api/templates` keeps the original `name` and `content`. The console uses the [bilingual template catalog](../server/src/main/resources/template-catalog.json) for display. It checks a saved task’s `templateId`, `templateVersion`, channel, variables and original content. Unknown versions and mismatched messages keep their original wording.
- `rows` are ordered by descending creation sequence. Each row provides `id`, `version`, `title`, `channel`, `status`, `createdAt`, `scheduledAt` and `recipientCount`. Retries and revisions also identify their sources through `sourceTaskId` and `revisionOf` respectively. Only the full task includes the message, recipients and events. The current filters determine `page` and `total`. Global counts `all`, `audit`, `approved` and `completed` include only available summaries. The `pending` count covers unverified records and incomplete summaries, including schedules without a time index. The `isolated` count covers confirmed inconsistencies. Both counts are excluded from `all`. One SQL statement updates the snapshot and summary together.
- `GET /api/task-changes` returns the current `token`. Reload the current page if it differs from the summary token. Tokens support equality checks only and change on process restart. Writes still require the task’s own version.
- The summary’s `reportToken` tracks delivery statistics, retry follow-up and recovery independently. Creating, editing or submitting ordinary drafts leaves it unchanged. Query the report again when the UTC date changes or the user requests a refresh. If the token stays the same throughout the report read, the response includes `X-Relay-Report-Token`. Reuse that report only for the same channel and UTC date, when the token matches the summary and there have been no new local actions. If the header is missing, refresh the report.
- `GET /api/tasks/{id}/family` returns the selected task first, followed by its readable direct source, requests sharing the same source and directly derived tasks. Use each task’s ID fields to identify relationships. A missing target returns 404 and an isolated target returns 409. The `X-Relay-List-Token` header captures the list token before reading the family. The `X-Relay-Report-Token` header captures the report token after the read so clients can decide whether to refresh the report.
- `GET /api/tasks/{id}/family-versions` returns an array of `id` and `version` pairs for the same family, independent of list filters and pagination. A missing or isolated target returns an empty array. When the list token changes, compare family versions first. If the list changes during the comparison, check again with the new token. Reload details when any linked task changes. Pause actions if repeated checks are inconclusive.
- `GET /api/delivery-report` accepts an optional `channel=SMS|EMAIL|RCS` filter. The response provides `total`, `retry`, `expired`, `unresolved`, `isolated` and `observedAt`. The `channels` field always compares all three channels. A recovery counts only when a delivered receipt from a completed retry matches the original task, channel and recipient ID.
- `unresolved[].recipients` lists the remaining IDs. At task level, `lastDeliveryId` identifies the last actual delivery, `followUpCode` gives the follow-up status and `followUp` retains its Chinese description. Where an individual result differs, prefer `lastDeliveryId`, `followUpCode` and `followUp` from `recipientOverrides[recipientId]`. For example, an ID blocked on retry still points to the original delivery. The console builds `relaydesk-remaining-{channel or ALL}.csv` from this query. It includes the original task ID, last actual delivery ID, channel, demo recipient, retry status and report timestamp. Pending verification or isolated records pause the combined export. A delivery awaiting confirmation in the current tab also pauses exports for that channel and for all channels combined. Individual receipt files keep their original format.

### Follow-up codes

Prefer `followUpCode` in new clients. When an older service returns only `followUp`, the browser recognizes known descriptions for compatibility. Do not write unrecognized statuses directly to CSV. Task and recipient rules match in the order defined in the [shared decision table](../server/src/main/resources/delivery-follow-up.json).

| Code | Meaning |
| --- | --- |
| `CHECK_ISOLATION` | Check isolated records first. |
| `RECIPIENT_BLOCKED`, `RECIPIENT_SKIPPED` | The recipient was blocked or skipped on retry. |
| `ALREADY_RETRIED`, `RETRY_NOT_SENT` | A retry delivery took place, or the retry ended without a delivery attempt. |
| `CONTENT_EXPIRED`, `INVALID_RECIPIENTS` | The message expired or the list of failed recipients is invalid. |
| `CAN_RETRY`, `CAN_REAPPLY` | Request the first retry or reapply after rejection or cancellation. |
| `RETRY_EXPIRED`, `RETRY_PENDING` | The retry expired or a retry request is in progress. |

### Task list pagination

For the first page, request `GET /api/tasks?limit=100` or send `X-Relay-Page-Size: 100` with `GET /api/tasks`. Choose one method. Page sizes range from 1 to 100. Each response still contains an array of tasks and disallows caching.

| Response header | How to use it |
| --- | --- |
| `X-Relay-Next-Before` | For a value of `301`, request `GET /api/tasks?limit=100&before=301` next. Pass the original decimal string unchanged. If this header is absent, you have reached the last page. |
| `X-Relay-Isolated-Count` | Number of isolated records on this page. Sum the values across pages for the total in this traversal. |

The query sorts by descending creation sequence and selects only records before the cursor. Isolated records count toward the page size, so check the next cursor even after an empty array. Duplicate parameters, a page size outside the allowed range, a cursor without a page size or a cursor other than a positive integer return `400`.

Tasks created during pagination appear when you next refresh from the first page. Pages are read independently. Task status can change between requests, so writes still require the version number.

## 5. Create a retry draft from failed receipts

Keep the completed task ID and final version from section 2.

```sh
curl -i "$base/tasks/$id/retry-draft" \
  -H 'X-Relay-Actor: AUTHOR' \
  -H 'Content-Type: application/json' \
  -d '{"version":5}'
```

The endpoint accepts only the original task’s version. The service selects `FAILED` receipts from that completed task and keeps its message and channel. The example returns a new task ID, `sourceTaskId`, status `DRAFT`, version 1 and a single waiting recipient, `demo-010`. The original task’s version, events and receipts stay unchanged.

The first successful request returns `201`. Repeating the request on the same original task returns `200` and the latest snapshot of the first retry request. No `Idempotency-Key` is needed. This endpoint never creates a second request. The client cannot override the recipients or message. A missing original returns `404`. The service returns `409` if the version is stale, there are no failures, the task is incomplete or the target is itself a retry.

Choose one of two exercises for this draft.

- **Check recovery.** Set `id` to the retry draft’s ID and repeat the four actions in section 2. Recipients with numeric IDs divisible by 20 still fail. The [channel simulation rules](../README.en.md#compare-the-three-channels) apply to `demo-991` through `demo-993`. Other failures recover. New failed receipts include `failureReason`. Leave the reason unknown for older receipts that lack this field. Use `GET /api/tasks/{sourceTaskId}` to check the original results.
- **Practice reapplying.** Keep this draft and go to [Reapply for an unsent task](#reapply-for-an-unsent-task). Once delivery finishes, cancellation is unavailable. Repeating `/retry-draft` on the original task only returns the existing record.

## 6. Edit an ordinary draft before submission

Create another ordinary draft with a fresh request key. Substitute the actual `id` and `version` below. An edit must supply the complete title, template ID and recipient list.

```sh
id='replace with the ordinary draft ID'
curl -i "$base/tasks/$id/edit" \
  -H 'X-Relay-Actor: AUTHOR' \
  -H 'Content-Type: application/json' \
  --data-binary @- <<'JSON'
{"version":1,"title":"本周阅读推荐","templateId":"weekly","recipients":["demo-001","demo-013"]}
JSON
```

Success returns `200` and the complete task. The draft keeps its ID, creation time and existing events. Changing the template or date regenerates the message using the current template in the catalog. For the same template, omitting `variables` preserves the saved date and message. If trimming the title and normalizing and deduplicating the list leaves the task unchanged, the version and update time stay the same. A real change increments the version and appends one `EDIT` event. Use the new version to submit for review. Clients cannot create an edit event directly through `/actions`.

Submitted tasks, retry drafts and stale versions return `409`. Read the details first to check the latest version. You can still replay the original creation key and fields to retrieve the current snapshot. An edit needs no extra idempotency header.

## 7. Revise a rejected task

The sample task `RD-1002` was rejected at the first review. Read the task, confirm its `status` is `REJECTED` and use the returned `version` when requesting a revision.

```sh
curl -sS "$base/tasks/RD-1002"
curl -i "$base/tasks/RD-1002/revision" \
  -H 'X-Relay-Actor: AUTHOR' \
  -H 'Content-Type: application/json' \
  -d '{"version":3}'
```

The first successful request returns `201`. The new task’s `revisionOf` points to the immediately preceding rejected version, and `sourceTaskId` is empty. The draft copies the original title, channel and message snapshot and revalidates the recipients. It starts at version 1 with only a creation event. The previous version’s `REJECT` event retains the reviewer’s comment.

`RD-1002` uses the V1 survey template without a date. If you keep that template and change only the task name, submitting for review returns `409`. The Bash example below keeps the original 36 demo recipients, adds a deadline and submits the task. Use a newly created revision draft with no edits. Define the `act` function from section 2 in the same terminal first.

```sh
id='replace with the new revision draft ID'
members=$(printf '"demo-%03d",' {1..36})
printf '{"version":1,"title":"体验日满意度调研","templateId":"survey","variables":{"deadline":"2099-12-31"},"recipients":[%s]}\n' "${members%,}" |
  curl -fsS "$base/tasks/$id/edit" \
    -H 'X-Relay-Actor: AUTHOR' \
    -H 'Content-Type: application/json' \
    --data-binary @- &&
  act SUBMIT 2 AUTHOR
```

After saving, `templateVersion` is 2. The message ends with “调研截止日期：2099-12-31。” (survey deadline of December 31, 2099). Submitting for review advances the task to version 3. Use `revisionOf` to load the previous task and compare its title, message, channel, template version and recipient list.

Concurrent or repeated `/revision` requests on the same original return `200` and the latest snapshot of the first revision request if one already exists. If the revision is also rejected, call `/revision` with that revision’s own ID and version to address the new feedback. The endpoint accepts only the version field. Extra fields return `400`. A stale version, a task that was never rejected or a retry task returns `409`.

### Reapply for an unsent task

If a retry was cancelled or rejected, or a revision was cancelled, its creator can call `POST /api/tasks/{id}/reapply` with **the ID of that specific request**. Ordinary cancelled tasks and tasks already delivered are ineligible.

Start with the unsubmitted retry draft from section 5. If you already delivered it, repeat section 5’s `/retry-draft` request on sample task `RD-1006` (version 5) if it has no retry yet. Check for `201`, `DRAFT` and version 1. Use the `act` function from section 2 to cancel the draft and reapply.

```sh
id='replace with the first retry request ID'
act CANCEL 1 AUTHOR &&
  curl -fsSi "$base/tasks/$id/reapply" \
    -H 'X-Relay-Actor: AUTHOR' \
    -H 'Content-Type: application/json' \
    -d '{"version":2,"generation":1}'
```

Success returns `201` and a new draft with its own ID, `version` 1, `generation` 2 and `previousAttemptId` pointing to the record you just cancelled. The new task has only a creation event and no schedule. Submit it again for both reviews.

| Field | Meaning |
| --- | --- |
| `generation` | Ordinary tasks use 0. The first retry or revision of a source uses 1. Each reapplication adds 1. For legacy records, the service infers the generation from the source links. |
| `previousAttemptId` | From generation 2 onward, this points to the previous request for the same source so you can trace the history. |
| `sourceTaskId` | Every retry points to the initial delivery. The service extracts the failures from it again, checks them against the previous list and reuses the saved message. |
| `revisionOf` | Every revision request points to the rejected record containing that particular review comment. Reapplying preserves edits to the message and list made before cancellation. |

- The service keeps one record per source, type and generation. Concurrent requests and replays after a timeout return `200` and the latest snapshot of **the immediate successor**. For example, if a third request exists, replaying the request from generation 1 to 2 still returns generation 2. It never creates a fourth request.
- To find the latest request, filter the array from `GET /api/tasks` by the corresponding `sourceTaskId` or `revisionOf` and select the highest `generation`.
- The request takes exactly two positive integers. Missing fields, incorrect types or a custom recipient list return `400`. A role other than the creator returns `403`. Version, generation or status mismatches, prior delivery and a new retry request after expiry return `409`. A change of date does not prevent you from replaying a successful request to check its result.

## 8. Export receipts for completed or expired tasks

`GET /api/tasks/{id}/receipts.csv` exports all results by default. You can supply a single case-sensitive `status` parameter. The allowed values and timestamp column depend on task status.

| Task status | Allowed `status` values | Filename |
| --- | --- | --- |
| Completed `COMPLETED` | `ALL`, `DELIVERED`, `FAILED`, `BLOCKED` | `relaydesk-{id}-{status}.csv` |
| Expired `EXPIRED` | `ALL`, `NOT_SENT`, `BLOCKED` | `relaydesk-{id}-EXPIRED-{status}.csv` |

This example uses a completed sample task. It prints the response headers and saves failed receipts in a temporary directory.

```sh
out=$(mktemp -d)
curl -fsS -D - "$base/tasks/RD-1006/receipts.csv?status=FAILED" \
  -o "$out/relaydesk-RD-1006-FAILED.csv"
```

A successful response returns `200 text/csv; charset=UTF-8` with the download filename in `Content-Disposition` and `Cache-Control: no-store`. The file uses a UTF-8 BOM, Chinese column headers and CRLF line endings. This example returns eight data rows in the original recipient order. A filter with no matches returns just the header row.

| Original CSV header | Contents |
| --- | --- |
| `任务编号`, `任务版本` | Task ID and snapshot version of the exported task. |
| `投递通道` | Delivery channel, either `SMS`, `EMAIL` or `RCS`. |
| `虚拟收件人` | Deduplicated demo recipient ID from `demo-001` to `demo-999`. |
| `回执状态` | Receipt status. Completed tasks use `DELIVERED`, `FAILED` or `BLOCKED`. Expired tasks use `NOT_SENT` or `BLOCKED`. |
| `投递完成时间(UTC)` | Column 6 for completed tasks only. Time the task completed. |
| `过期记录时间(UTC)` | Column 6 for expired tasks only. Time the system recorded the `EXPIRE` event, which may be later than the actual deadline. |
| `任务类型` | Column 7 for expired tasks only. `INITIAL` means a first delivery, including a revision. `RETRY` means a retry of failed deliveries. |
| `重试来源编号` | Column 8 for expired tasks only. The original task ID from `sourceTaskId` for a retry, or an empty field for a first delivery. |

Both timestamps come from `updatedAt` on the terminal snapshot and use ISO 8601 UTC. Completed exports keep their original six columns. If a retry expires, query its `receipts.csv?status=NOT_SENT` to see who missed the retry. Then use the original ID from the last column to query `receipts.csv?status=FAILED` on the original task. The two lists should match.

The endpoint is read-only and leaves tasks and events untouched. An incorrect parameter name, empty value, repeated parameter or filter incompatible with the task status returns `400`. A missing task returns `404`. Other task states (including on hold, cancelled and rejected) or receipts inconsistent with the terminal state return `409`. Check the HTTP status and content type before saving a download so an error response does not become a receipt file.

## 9. Manage recipient groups

Save frequently used IDs locally. This example returns `id`, `name`, `recipients` and `version`. The list retains two IDs in order of first appearance.

```sh
curl -i "$base/groups" \
  -H 'X-Relay-Actor: AUTHOR' \
  -H 'Content-Type: application/json' \
  --data-binary @- <<'JSON'
{"name":"周末活动","recipients":["demo-002","demo-013","demo-002"]}
JSON
curl -sS "$base/groups"
```

| Endpoint | Behavior |
| --- | --- |
| `GET /api/groups` | Lists available groups newest first. An empty list returns `[]`. The `X-Relay-Isolated-Count` header reports the isolated count. |
| `GET /api/groups/{id}` | Read the selected group before adding its members to a list. A deleted group returns `404` and an inconsistent record returns `409`. |
| `POST /api/groups` | The first save returns `201`. The same name and normalized list in the same order return `200`. The same name with a different list returns `409`. |
| `PUT /api/groups/{id}` | Replace the entire list with `{"version":1,"recipients":["demo-005"]}`. The name stays the same and the version increases only for a change. |
| `DELETE /api/groups/{id}?version=2` | Permanently delete the specified group version and return its last snapshot. Existing tasks and their recipient lists stay unchanged. |

A trimmed group name must contain 1–30 Unicode code points. Names are case-sensitive and cannot contain control characters. Section 1’s recipient rules apply. Supply at most 100 entries and keep at least one eligible recipient after deduplication. Updates and deletions require the current version. Invalid parameters return `400`, a missing group returns `404` and a version conflict returns `409`. After a conflict, read the group again and check the current members before deciding whether to make changes.

The task API accepts the expanded `recipients` array directly. Groups help prepare the list and have no dynamic link to existing tasks.

## 10. Schedule or unschedule delivery

Create a task with a fresh request key and set `id` to its ID. Use the `act` function from section 2 for the three actions below. Stop at `APPROVED` and leave `DISPATCH` for later.

```sh
act SUBMIT 1 AUTHOR &&
  act APPROVE 2 REVIEWER &&
  act CONFIRM 3 VERIFIER
```

Confirm the task is `APPROVED` at version 4. Replace the sample time with a future instant, then call `POST /api/tasks/{id}/schedule`.

```sh
curl -i "$base/tasks/$id/schedule" \
  -H 'X-Relay-Actor: AUTHOR' \
  -H 'Content-Type: application/json' \
  -d '{"version":4,"scheduledAt":"2030-05-01T10:30:00+08:00"}'
curl -sS "$base/tasks/$id"
```

Success returns `200`, version 5 and status `SCHEDULED`. The service converts the example’s `scheduledAt` to `2030-05-01T02:30:00Z`. The `SCHEDULE` event’s `note` records the planned time. Receipts stay unchanged at this point. When the service delivers within the allowed window, it records a `DISPATCH` event, changes the status to `COMPLETED` and clears `scheduledAt`. Read the updated receipts to check the outcome.

- **Remove the schedule** with `act UNSCHEDULE 5 AUTHOR`. The task returns to `APPROVED` and keeps its final approval. Use the new version to schedule again or deliver manually.
- **Cancel the task** while it is scheduled with `act CANCEL 5 AUTHOR`. It becomes `CANCELLED`. Both cancellation and unscheduling clear the planned time and retain the event history.
- **Validate the time.** Use an ISO 8601 string with `Z` or an explicit UTC offset. It must be later than the server’s current time, with a UTC year no later than 9999. Invalid input or sending `SCHEDULE` to `/actions` returns `400`.
- **Resolve conflicts.** Concurrent updates return `409` on conflict. Missing final approval, scheduling twice or sending `DISPATCH` manually on a scheduled task also returns `409`. After a timeout or conflict, read the current status and version first.

### Message dates and maximum delays

The service stores a `deliveryPolicy` for each task based on its template. For example, a parcel pickup reminder uses `{"maxDelayMinutes":5,"onLate":"EXPIRE"}`. Clients cannot supply a policy at creation or scheduling. The service uses the template to fill in missing policies in older snapshots. Retries and revisions retain the saved policy. Changing templates or updating template variables uses the current policy.

1. **Check the message date first.** Surveys and events expire at midnight UTC immediately after the selected date. For a `deadline` of `2099-12-30`, the message is valid at `2099-12-31T07:59:59+08:00` and expired at `2099-12-31T08:00:00+08:00`. Scheduling at or beyond expiry returns `400`. Once the message has expired, submission, approval, scheduling, unscheduling, manual delivery and manual release return `409`. The system records `EXPIRE` for submitted tasks still in progress.
2. **Check the planned time next.** No delivery occurs before that time. The automatic delivery window runs from the scheduled time through the next `maxDelayMinutes` minutes, inclusive at both ends. Once the limit has passed, unscheduling cannot bypass the policy. An `EXPIRE` policy ends the task. A `HOLD` policy preserves the existing receipts and moves it to `ON_HOLD`. Both clear the schedule and set the event’s `actor` to `SYSTEM`.
3. **Release a held task separately.** Only the creating role can use `RELEASE` on a task in `ON_HOLD`. Try the `weekly` template. If the service restarts 121 minutes after the scheduled time, it places the version 5 task on hold at version 6. Run `act RELEASE 6 AUTHOR` using the function from section 2 to return to `APPROVED` at version 7. To deliver, submit `DISPATCH` separately with the new version or schedule again. Parcel pickup reminders expire after more than five minutes of delay and cannot resume. Submitting `HOLD` or `EXPIRE` directly returns `400`.

The service checks tasks by the next scheduled delivery or message deadline. Each batch contains up to 100 tasks, with up to five batches per round. After each batch, the service ends the round if at least one second has elapsed since the round started. It waits two seconds between rounds. You can close the browser. When restarting against the same database, the service corrects check times from snapshots, reads the current time for each task and writes back against the task version. It records success only after processing finishes.

### Time limits and manual decisions

Once submitted content reaches its UTC deadline or a scheduled delivery goes strictly beyond its maximum delay, cancellation and rejection return `409` even before the scheduler acts. Wait for the system to update the task, then read the result before continuing. This rule applies to every role. Unsubmitted drafts can still be cancelled.

### Retrying legacy events without dates

For V1 `event` tasks without `eventDate`, include `X-Relay-Event-Confirmed: true` when creating a retry draft or reapplying for one. Include the same header on each manual delivery or scheduling call for such a retry. Missing confirmation returns `409` without creating a request or recording a decision. Before scheduling, confirm the event will still be valid at the planned time. Replaying a successful request for a derived task with the original parameters only retrieves the existing result. The new request’s `CREATE` event, the `SCHEDULE` event and a manual `DISPATCH` record `eventConfirmed: true`. Check `actor`, `at` and the schedule’s `note` alongside it. Automatic delivery does not repeat the manual confirmation. Older events with no declaration display it as unrecorded. Each confirmation applies only to the current action and cannot establish the event deadline.

## Task diagnostics

The `X-Relay-Isolated-Count` response header from `GET /api/tasks` counts records the query could not read. The list includes only available tasks. Reading, modifying or exporting receipts for a corrupt record returns `409`. Unknown IDs still return `404`.

`GET /api/task-diagnostics` performs a read-only check of known problem IDs and returns `isolatedCount` and `items`. Every item includes `id` and `code`. Conflicting retry sources also include `relatedIds`, limited to related IDs present in the task table. Counts can change if repairs occur between queries.

| `code` | Meaning |
| --- | --- |
| `UNREADABLE_SNAPSHOT` | The snapshot could not be restored or required fields have the wrong format. |
| `ID_MISMATCH`, `VERSION_MISMATCH` | The ID or version disagrees with the database. |
| `INVALID_ORIGIN` | A historical request has a source ID unsuitable for indexing, or a revision points to itself. |
| `BODY_DATE_MISMATCH` | The event or survey date in the message disagrees with the saved template data. |
| `BLOCKED_RECIPIENT_MISMATCH` | A nonterminal task’s blocked statuses conflict with the rules for recipient IDs. |
| `INVALID_RECIPIENT_LIST` | A nonterminal task has duplicate IDs, more than 100 entries or no eligible recipients. |
| `INVALID_APPROVAL_HISTORY` | A nonterminal task has missing review events or an event sequence or role inconsistent with its stage. Legacy events without recorded roles are supported. |
| `RETRY_SOURCE_UNAVAILABLE` | The original task for a pending retry is missing, isolated or temporarily unverifiable. |
| `RETRY_SOURCE_MISMATCH` | The retry points to itself or disagrees with the original task’s status, channel, template content, delivery policy, creating role or ordered list of failed recipients. |
| `RETRY_HISTORY_CONFLICT` | Generations, links to previous attempts or actual delivery records conflict. A retry with a delivery marker must be completed and reference the original identified by that marker. |
| `SCHEDULE_TIME_MISMATCH` | The planned time in the snapshot differs from the last valid scheduling event. |
| `SUMMARY_WRITE_FAILED` | The summary still needs to be restored. A verified due time remains eligible for scheduling. The service rechecks the snapshot and time before acting. |
| `PROJECTION_FAILED` | The summary or schedule index still needs to be restored. A background worker will retry. |

Every five seconds, a background worker rechecks up to 100 isolated records and replenishes its in-memory queue from the database. When restoring data, it checks the task version, index version and original snapshot together. A delayed failure cannot overwrite an index another thread has repaired. Each round checks scheduled tasks with missing time indexes in batches before handling due tasks. A failed repair leaves other records unaffected. Once a snapshot is restored, the index must also be rebuilt before the service allows details, family queries, replays, exports or derived tasks again. Accessing an isolated task directly returns `409 TASK_ISOLATED`. Restored schedules retain the original message date and delay limit. [Recovery steps](guide.en.md#task-data-checks)

On startup the service fills in `retry_ref` in batches, then checks request chains and schedules. Only then does it enable business requests and the scheduler. The `retry_ref` field records the original task ID at request time, separately from `retry_origin` used by console queries. Earlier generations must account for later requests even if they are isolated or lack a summary index. For older databases, the service first recovers the source from the derived request key. If the key is absent, it checks the delivery marker and snapshot. For isolated retry conflicts, `retry_conflict_source` stores the source identified by the snapshot. Requests and dispatches use the source index to check for conflicts. Startup checks populate this field for older records. Successful recovery clears it along with the isolation flag.

Schedule recovery compares instants, allowing for older events that lack a parseable time. For tasks still eligible for action, the service cross-checks recorded submitter and reviewer roles. It verifies the original and every generation when requesting, recovering or dispatching a retry. Verified historical retries that completed receive a `retry_sent_for` marker. New retries write the marker in the same transaction as the receipts. A unique index prevents concurrent writes from creating a second result. If the marker and snapshot point to different original tasks, the service keeps the snapshot, isolates the retry and pauses new retry requests and retry deliveries for both sources.

Report queries use an independent candidate flag, summary stage and retry source together. After startup checks, another background worker scans up to 100 non-isolated records every five seconds in descending creation order. It starts again at the newest record after a full pass. It repairs summaries, relationship fields, report candidate flags and due times from the original snapshots. If several indexes are inconsistent at once, report totals may be temporarily inaccurate until the scan reaches that record.

The console uses the H2 generated column `summary_state` to distinguish summary states. It aggregates global counts by summary state, task stage and channel. With no search term, the same aggregation supplies the filtered total. Routine scans and isolated-record checks each read indexed batches.

## Scheduler status

`GET /api/scheduler` returns a global snapshot of the local scheduler. The query reads the database’s due-time index directly without triggering tasks or reading message bodies, recipients or receipts.

```sh
curl -sS http://127.0.0.1:8080/api/scheduler
```

| Field | Meaning |
| --- | --- |
| `observedAt` | Server observation time in UTC. |
| `dueChecks` | All checks due in the normal queue across all batches, including message expiries and scheduled deliveries. |
| `isolatedDueChecks` | Due checks for isolated records. These do not consume the normal queue’s scheduling allowance. |
| `oldestDelayMillis` | Milliseconds since the oldest check in the normal queue became due. Zero when no checks are due. |
| `worker.lastScanAt`, `worker.lastSuccessfulScanAt` | Start times of the latest scan and the latest successful queue read. An empty queue counts as a successful read. Each field is `null` until the corresponding scan occurs. |
| `worker.dispatched`, `worker.expired`, `worker.held` | Counts of automatic deliveries, expiries and holds written by the scheduler. Manual deliveries are excluded. |
| `worker.maxDispatchDelayMillis` | Largest delay from scheduled time to processing time among successfully recorded automatic deliveries. Zero before any automatic delivery. |
| `worker.changed`, `worker.conflicts` | Counts of selected tasks that no longer needed processing and conditional writes that failed a version check. |
| `worker.scanFailures`, `worker.readFailures` | Counts of queue scan failures and failures to read or verify individual task snapshots. |
| `worker.processingFailures`, `worker.restoreFailures` | Counts of individual processing or write errors and failures to correct individual indexes at startup. |

The `worker` counters cover only the current process lifetime. The backlog and process counters are sampled separately, so they may differ by one update while processing is underway. Failures count attempts. The same task may contribute more than once.
