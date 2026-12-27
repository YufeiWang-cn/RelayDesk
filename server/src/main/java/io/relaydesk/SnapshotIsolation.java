package io.relaydesk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.ReceiptStatus;
import io.relaydesk.domain.Task;
import java.time.DateTimeException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Retain only database keys. Diagnostics never expose the offending JSON or parser messages. */
final class SnapshotIsolation {
    enum Code { UNREADABLE_SNAPSHOT, ID_MISMATCH, VERSION_MISMATCH }
    record Item(String id, Code code) {}
    record Report(int isolatedCount, List<Item> items) {}

    record Check(Task task, Code error) {
        Task required() {
            if (error != null) {
                throw new IllegalStateException("任务快照异常，已隔离。请在任务诊断中核对，修复后重新检查");
            }
            return task;
        }
    }

    private final ObjectMapper json;
    private final Set<String> pending = new LinkedHashSet<>();

    SnapshotIsolation(ObjectMapper json) {
        this.json = json;
    }

    Check read(TaskStore.IndexedTask row) {
        Check result = inspect(row);
        // A restored snapshot may become readable before the next background check.
        if (result.error() != null ||
                !Objects.equals(row.due() == null ? null : row.due().toInstant(), result.task().nextCheckAt())) {
            remember(row.id());
        }
        return result;
    }

    Check inspect(TaskStore.IndexedTask row) {
        Task task;
        try {
            task = json.readValue(row.snapshot(), Task.class);
            if (task == null || !consistentReceipts(task)) return new Check(null, Code.UNREADABLE_SNAPSHOT);
            // Some invalid calendar values only surface when deriving the next check.
            task.nextCheckAt();
        } catch (JsonProcessingException | DateTimeException | IllegalArgumentException invalid) {
            return new Check(null, Code.UNREADABLE_SNAPSHOT);
        }
        if (!row.id().equals(task.id())) return new Check(null, Code.ID_MISMATCH);
        if (row.revision() != task.version()) return new Check(task, Code.VERSION_MISMATCH);
        return new Check(task, null);
    }

    // Match the workbench's receipt rules after normalizing legacy terminal snapshots.
    private static boolean consistentReceipts(Task task) {
        for (var receipt : task.receipts()) {
            ReceiptStatus status = receipt.status();
            if (status == ReceiptStatus.BLOCKED) continue;
            boolean consistent = switch (task.status()) {
                case COMPLETED -> status == ReceiptStatus.DELIVERED || status == ReceiptStatus.FAILED;
                case EXPIRED, CANCELLED, REJECTED -> status == ReceiptStatus.NOT_SENT;
                default -> status == ReceiptStatus.WAITING;
            };
            if (!consistent) return false;
        }
        return true;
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
