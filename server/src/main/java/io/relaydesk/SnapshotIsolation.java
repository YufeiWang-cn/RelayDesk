package io.relaydesk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.ReceiptStatus;
import io.relaydesk.domain.Task;
import io.relaydesk.domain.Template;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Retain only database keys. Diagnostics never expose the offending JSON or parser messages. */
final class SnapshotIsolation {
    enum Code {
        UNREADABLE_SNAPSHOT, ID_MISMATCH, VERSION_MISMATCH, INVALID_ORIGIN, PROJECTION_FAILED,
        BODY_DATE_MISMATCH, BLOCKED_RECIPIENT_MISMATCH, INVALID_RECIPIENT_LIST, SUMMARY_WRITE_FAILED
    }
    // These are the saved V2 suffixes. The rest of the historical prose can differ from today's catalog.
    private static final Pattern DATED_END = Pattern.compile(
            "(活动日期|调研截止日期)：([0-9]{4}-[0-9]{2}-[0-9]{2})。\\s*\\z", Pattern.UNICODE_CHARACTER_CLASS);
    record Item(String id, Code code) {}
    record Report(int isolatedCount, List<Item> items) {}

    static final class IsolatedTask extends IllegalStateException {
        IsolatedTask() {
            super("任务快照异常，已隔离。请在任务诊断中核对，修复后重新检查");
        }
    }

    record Check(Task task, Code error) {
        Task required() {
            if (error != null) throw new IsolatedTask();
            return task;
        }
    }

    private final ObjectMapper json;
    private final Set<String> pending = new LinkedHashSet<>();

    SnapshotIsolation(ObjectMapper json) {
        this.json = json;
    }

    Check read(TaskStore.IndexedTask row) {
        // A readable snapshot alone cannot release a row hidden from the workbench and its report.
        if (row.issue() != null) {
            remember(row.id());
            return new Check(null, Code.PROJECTION_FAILED);
        }
        return forRepair(row);
    }

    Check forRepair(TaskStore.IndexedTask row) {
        Check result = inspect(row);
        // Keep both timer and summary repairs queued until the conditional write succeeds.
        if (result.error() != null || row.issue() != null ||
                !Objects.equals(row.due() == null ? null : row.due().toInstant(), result.task().nextCheckAt()) ||
                !TaskStore.Projection.of(result.task()).equals(row.projection())) {
            remember(row.id());
        }
        return result;
    }

    Check inspect(TaskStore.IndexedTask row) {
        Task task;
        try {
            task = json.readValue(row.snapshot(), Task.class);
            if (task == null) return new Check(null, Code.UNREADABLE_SNAPSHOT);
            Code error = dateError(task, row.snapshot());
            if (error == null) error = receiptError(task);
            if (error != null) return new Check(null, error);
            // Some invalid calendar values only surface when deriving the next check.
            task.nextCheckAt();
        } catch (JsonProcessingException | DateTimeException | IllegalArgumentException invalid) {
            return new Check(null, Code.UNREADABLE_SNAPSHOT);
        }
        if (invalidOrigin(task.sourceTaskId()) || invalidOrigin(task.revisionOf())) return new Check(null, Code.INVALID_ORIGIN);
        if (!row.id().equals(task.id())) return new Check(null, Code.ID_MISMATCH);
        if (row.revision() != task.version()) return new Check(task, Code.VERSION_MISMATCH);
        return new Check(task, null);
    }

    private static boolean invalidOrigin(String id) {
        return id != null && (id.isBlank() || id.length() > 40);
    }

    private Code dateError(Task task, String snapshot) throws JsonProcessingException {
        Template.DateVariable field = switch (task.templateId()) {
            case "event" -> Template.EVENT_DATE;
            case "survey" -> Template.DEADLINE;
            default -> null;
        };
        if (field == null) return task.variables().isEmpty() ? null : Code.UNREADABLE_SNAPSHOT;
        var ending = DATED_END.matcher(task.content());
        if (task.templateVersion() == 1) {
            if (!task.variables().isEmpty()) return Code.UNREADABLE_SNAPSHOT;
            if (!ending.find() || !ending.group(1).equals(field.label())) return null;
            // Task normalizes a missing version and variables to V1. Only this ambiguous case
            // needs the original metadata. Explicit V1 prose can contain its own date.
            return json.readTree(snapshot).path("templateVersion").asInt() == 1 ? null : Code.BODY_DATE_MISMATCH;
        }
        String date = task.variables().get(field.key());
        if (task.variables().size() != 1 || date == null || !date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            return Code.UNREADABLE_SNAPSHOT;
        }
        LocalDate.parse(date);
        return ending.find() && ending.group(1).equals(field.label()) && ending.group(2).equals(date)
                ? null : Code.BODY_DATE_MISMATCH;
    }

    // Match the workbench's receipt rules after normalizing legacy terminal snapshots.
    private static Code receiptError(Task task) {
        for (var receipt : task.receipts()) {
            if (!task.status().isTerminal() && !receipt.matchesBlockRule()) return Code.BLOCKED_RECIPIENT_MISMATCH;
            ReceiptStatus status = receipt.status();
            if (status == ReceiptStatus.BLOCKED) continue;
            boolean consistent = switch (task.status()) {
                case COMPLETED -> status == ReceiptStatus.DELIVERED || status == ReceiptStatus.FAILED;
                case EXPIRED, CANCELLED, REJECTED -> status == ReceiptStatus.NOT_SENT;
                default -> status == ReceiptStatus.WAITING;
            };
            if (!consistent) return Code.UNREADABLE_SNAPSHOT;
        }
        if (!task.status().isTerminal() && !task.hasDeliverableList()) return Code.INVALID_RECIPIENT_LIST;
        return null;
    }

    private synchronized void remember(String id) {
        pending.add(id);
    }

    synchronized List<String> knownIds() {
        return List.copyOf(pending);
    }

    // Rotate even when an entire batch stays unreadable. A failing query never drops an ID.
    synchronized List<String> nextBatch(int limit) {
        var ids = pending.stream().limit(limit).toList();
        ids.forEach(pending::remove);
        pending.addAll(ids);
        return ids;
    }

    synchronized void restored(String id) {
        pending.remove(id);
    }
}
