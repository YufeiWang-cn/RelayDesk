package io.relaydesk;

import io.relaydesk.domain.Task;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

import static io.relaydesk.TaskStore.*;

/** Recovers derived indexes independently of business writes without rewriting historical snapshots. */
final class TaskRecovery {
    private static final Logger log = LoggerFactory.getLogger(TaskRecovery.class);
    private final JdbcClient jdbc;
    private final TaskQueries reads;
    private final SnapshotReader snapshots;
    private final RetryHistory history;
    private final Runnable changed;
    private Long isolatedBefore;
    private Long missingTimerBefore;

    TaskRecovery(JdbcClient jdbc, TaskQueries reads, SnapshotReader snapshots, RetryHistory history, Runnable changed) {
        this.jdbc = jdbc;
        this.reads = reads;
        this.snapshots = snapshots;
        this.history = history;
        this.changed = changed;
    }

    // The worker counts stale revisions as conditional-write conflicts. HTTP callers use checked().
    Task readDueTask(String id) {
        var entry = reads.lookup(id);
        if (SnapshotIsolation.Code.SUMMARY_WRITE_FAILED.name().equals(entry.issue())) {
            // Only the worker may proceed, and only while the stored timer still matches the verified snapshot.
            var check = snapshots.forRepair(entry);
            if (check.error() != null) hideIsolated(entry, check.error());
            Task task = check.required();
            if (!verifiedTimer(entry, task)) {
                hideIsolated(entry, SnapshotIsolation.Code.PROJECTION_FAILED);
                throw new SnapshotIsolation.IsolatedTask();
            }
            return task;
        }
        var result = snapshots.read(entry);
        return result.error() == SnapshotIsolation.Code.VERSION_MISMATCH ? result.task() : result.required();
    }

    // Visit one bounded slice independent of the report predicate. Newer inserts wait for the next sweep.
    // Already isolated records have their own repair queue and cannot crowd out this scan.
    Long auditProjections(Long before) {
        // H2 needs the constant leading key in ORDER BY to stop the index scan at the page boundary.
        var page = reads.indexedPage(BATCH_SIZE, before, "summary_issue IS NULL", "summary_issue DESC, seq DESC");
        repairBatch(page.rows());
        return page.nextBefore();
    }

    // Missing timers never appear in the due index. Verify a bounded slice before dispatch, even without UI reads.
    void repairMissingTimers() {
        var page = reads.indexedPage(BATCH_SIZE, missingTimerBefore,
                "summary_stage = 'SCHEDULED' AND scheduled_at IS NULL AND summary_issue IS NULL",
                "summary_stage DESC, scheduled_at DESC, seq DESC");
        repairBatch(page.rows());
        missingTimerBefore = page.nextBefore();
    }

    // Include persisted issues even while startup is still discovering candidates for the in-memory queue.
    SnapshotIsolation.Report diagnostics() {
        var known = new LinkedHashSet<>(snapshots.knownIds());
        known.addAll(jdbc.sql("SELECT task_id FROM message_task WHERE summary_state = 'ISOLATED' ORDER BY summary_state DESC, seq DESC")
                .query(String.class).list());
        var ids = List.copyOf(known);
        var items = new ArrayList<SnapshotIsolation.Item>();
        for (int i = 0; i < ids.size(); i += BATCH_SIZE) {
            for (var entry : reads.indexedTasks(ids.subList(i, Math.min(i + BATCH_SIZE, ids.size())))) {
                var check = snapshots.inspect(entry);
                var error = check.error();
                if (error == null && entry.issue() != null) {
                    // This snapshot can be read but the worker has not yet restored its indexes.
                    error = SnapshotIsolation.Code.SUMMARY_WRITE_FAILED.name().equals(entry.issue())
                            && verifiedTimer(entry, check.task())
                            ? SnapshotIsolation.Code.SUMMARY_WRITE_FAILED : SnapshotIsolation.Code.PROJECTION_FAILED;
                }
                if (error != null) {
                    var related = error == SnapshotIsolation.Code.RETRY_HISTORY_CONFLICT
                            ? history.relatedIds(entry) : List.<String>of();
                    items.add(new SnapshotIsolation.Item(entry.id(), error, related));
                }
            }
        }
        return new SnapshotIsolation.Report(items.size(), List.copyOf(items));
    }

    // Repaired rows may have no due-time index at all, so the normal timer query cannot find them.
    void recheckIsolated() {
        // Rediscover persisted markers independently of process-local state. Seek past permanent failures.
        String query = "SELECT seq, task_id FROM message_task WHERE summary_state = 'ISOLATED'";
        if (isolatedBefore != null) query += " AND seq < ?";
        var statement = jdbc.sql(query + " ORDER BY summary_state DESC, seq DESC LIMIT ?");
        if (isolatedBefore != null) statement.param(isolatedBefore);
        isolatedBefore = statement.param(BATCH_SIZE + 1).query(rs -> {
            long last = 0;
            int seen = 0;
            while (rs.next()) {
                if (seen++ == BATCH_SIZE) return Optional.of(last);
                last = rs.getLong(1);
                snapshots.remember(rs.getString(2));
            }
            return Optional.<Long>empty();
        }).orElse(null);
        var ids = snapshots.nextBatch(BATCH_SIZE);
        if (!ids.isEmpty()) repairBatch(reads.indexedTasks(ids));
    }

    private void repairBatch(List<IndexedTask> entries) {
        for (var entry : entries) {
            try {
                var check = snapshots.forRepair(entry);
                if (check.error() == null) reconcileDueTime(entry, check.task());
                else hideIsolated(entry, check.error());
            } catch (RuntimeException failure) {
                // A failed index write (including the issue marker itself) cannot block the rest of this batch.
                log.warn("Cannot restore task indexes for {} ({})", entry.id(), failure.getClass().getSimpleName());
            }
        }
    }

    // Older rows indexed only the scheduled send. Repair the derived index without rewriting history.
    void reconcileDueTime(IndexedTask entry) {
        var result = snapshots.forRepair(entry);
        if (result.error() != null) hideIsolated(entry, result.error());
        reconcileDueTime(entry, result.required());
    }

    // Task revisions guard business changes. The index revision also guards overlapping repairs at the
    // same business revision. Verify the source snapshot in case it was restored independently.
    private static final String SAME_SOURCE =
            " WHERE task_id = ? AND revision = ? AND index_revision = ? AND snapshot = ?";

    private void hideIsolated(IndexedTask entry, SnapshotIsolation.Code error) {
        // Backfill the payload origin even if a previous release already recorded the same issue.
        String conflict = error == SnapshotIsolation.Code.RETRY_HISTORY_CONFLICT
                ? history.snapshotSource(entry.snapshot()) : null;
        if (error.name().equals(entry.issue()) && Objects.equals(conflict, entry.conflictSource())
                && !history.pending(entry.id())) return;
        try {
            if (jdbc.sql("""
                    UPDATE message_task SET summary_stage = NULL, summary_issue = ?, retry_conflict_source = ?,
                        index_revision = index_revision + 1
                    """ + SAME_SOURCE)
                    .params(error.name(), conflict, entry.id(), entry.revision(), entry.indexRevision(), entry.snapshot())
                    .update() != 1) return;
        } catch (RuntimeException failure) {
            if (error == SnapshotIsolation.Code.RETRY_HISTORY_CONFLICT) holdIfCurrent(entry, conflict, failure);
            throw failure;
        }
        if (error == SnapshotIsolation.Code.RETRY_HISTORY_CONFLICT) releaseHold(entry);
        snapshots.remember(entry.id());
        changed.run();
    }

    // Serialize the failure recheck with successful releases. An older worker cannot
    // republish a conflict after another worker has already verified the repaired row.
    private synchronized void holdIfCurrent(IndexedTask entry, String source, RuntimeException failure) {
        try {
            if (jdbc.sql("SELECT 1 FROM message_task" + SAME_SOURCE)
                    .params(entry.id(), entry.revision(), entry.indexRevision(), entry.snapshot())
                    .query(Integer.class).optional().isEmpty()) return;
        } catch (RuntimeException unavailable) {
            // Until the row can be read again, protect only the known origins.
            if (unavailable != failure) failure.addSuppressed(unavailable);
        }
        snapshots.remember(entry.id());
        if (history.hold(entry, source)) changed.run();
    }

    private synchronized void releaseHold(IndexedTask entry) {
        history.release(entry);
    }

    private void reconcileDueTime(IndexedTask entry, Task task) {
        OffsetDateTime due = dueTime(task);
        Projection view = Projection.of(task);
        String claim = sentFor(task);
        if (entry.issue() != null || entry.conflictSource() != null || history.pending(entry.id())
                || !Objects.equals(due, entry.due())
                || !view.equals(entry.projection())
                || !Objects.equals(claim, entry.sentFor())) {
            try {
                if (jdbc.sql("""
                        UPDATE message_task SET scheduled_at = ?, summary_title = ?, summary_channel = ?, summary_stage = ?,
                            summary_created = ?, summary_size = ?, retry_origin = ?, revision_origin = ?, report_candidate = ?,
                            retry_sent_for = ?, summary_issue = NULL, retry_conflict_source = NULL,
                            index_revision = index_revision + 1
                        """ + SAME_SOURCE).params(due, view.title(), view.channel(), view.stage(), view.created(), view.size(),
                                view.retryOrigin(), view.revisionOrigin(), view.reportCandidate(), claim, entry.id(), entry.revision(),
                                entry.indexRevision(), entry.snapshot())
                        .update() != 1) return;
            } catch (DuplicateKeyException conflict) {
                if (claim == null) throw conflict;
                hideIsolated(entry, SnapshotIsolation.Code.RETRY_HISTORY_CONFLICT);
                throw conflict;
            } catch (RuntimeException failure) {
                hideIsolated(entry, verifiedTimer(entry, task)
                        ? SnapshotIsolation.Code.SUMMARY_WRITE_FAILED : SnapshotIsolation.Code.PROJECTION_FAILED);
                throw failure;
            }
            releaseHold(entry);
            changed.run();
        }
        snapshots.restored(entry.id());
    }

    private static boolean verifiedTimer(IndexedTask entry, Task task) {
        return entry.due() != null && entry.due().toInstant().equals(task.nextCheckAt());
    }
}
