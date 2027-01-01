package io.relaydesk;

import io.relaydesk.SnapshotIsolation.Check;
import io.relaydesk.SnapshotIsolation.Code;
import io.relaydesk.SnapshotIsolation.RetryFacts;
import io.relaydesk.TaskStore.IndexedTask;
import io.relaydesk.domain.Status;
import io.relaydesk.domain.Task;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Assembles retry evidence and queues stale projections. Snapshot validation itself performs no I/O. */
final class SnapshotReader {
    private final SnapshotIsolation validator;
    private final RetryHistory history;
    private final Set<String> pending = new LinkedHashSet<>();

    SnapshotReader(SnapshotIsolation validator, RetryHistory history) {
        this.validator = validator;
        this.history = history;
    }

    Check read(IndexedTask row) {
        // A readable snapshot alone cannot release a row hidden from the workbench and its report.
        if (row.issue() != null) {
            remember(row.id());
            return new Check(null, Code.PROJECTION_FAILED);
        }
        return forRepair(row);
    }

    Check forRepair(IndexedTask row) {
        Check result = inspect(row);
        // Keep both timer and summary repairs queued until the conditional write succeeds.
        if (result.error() != null || row.issue() != null ||
                !Objects.equals(row.due() == null ? null : row.due().toInstant(), result.task().nextCheckAt()) ||
                !TaskStore.Projection.of(result.task()).equals(row.projection())) {
            remember(row.id());
        }
        return result;
    }

    Check inspect(IndexedTask row) {
        Check result = validator.decode(row.id(), row.revision(), row.snapshot());
        if (result.error() != null) return result;
        Task task = result.task();
        String id = task.sourceTaskId();
        // Keep the normal path on the single joined statement, even for streamed reports.
        // Fall back to the snapshot ID only if a legacy or inconsistent index left a gap.
        var source = row.source();
        var peers = row.peers();
        if (id != null && task.status() != Status.COMPLETED && task.status() != Status.EXPIRED) {
            if (!id.equals(row.retryRef())) source = history.source(id);
            if (!task.status().isTerminal() && (peers == null || !id.equals(row.retryRef()))) {
                peers = history.peers(id, task.id());
            }
        }
        boolean claimed = id != null && task.status() == Status.COMPLETED && row.sentFor() == null
                && history.alreadyClaimed(id);
        return validator.inspect(task, new RetryFacts(row.retryRef(), row.sentFor(), source,
                peers == null ? List.of() : peers, claimed));
    }

    boolean canInsertRetry(Task task, Task source) {
        return !history.disputed(source.id()) &&
                validator.canInsertRetry(task, source, history.peers(source.id(), task.id()));
    }

    // Re-evaluate the exact revision and current history immediately before claiming a delivery.
    boolean canCompleteRetry(IndexedTask entry, Task next, long expectedVersion) {
        if (entry.revision() != expectedVersion || history.disputed(next.sourceTaskId())) return false;
        Check check = forRepair(entry);
        return check.error() == null && next.sourceTaskId().equals(check.task().sourceTaskId())
                && check.task().generation() == next.generation();
    }

    synchronized void remember(String id) {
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
