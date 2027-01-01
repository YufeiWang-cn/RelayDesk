package io.relaydesk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Status;
import io.relaydesk.domain.Task;
import io.relaydesk.SnapshotIsolation.Peer;
import io.relaydesk.SnapshotIsolation.Source;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Owns command persistence, optimistic writes and change tokens. Reads and repairs share the same checks. */
@Repository
class TaskStore {
    static final int BATCH_SIZE = 100;
    record Saved(Task task, boolean created) {}
    record IndexedTask(String id, long revision, OffsetDateTime due, String snapshot, Projection projection,
                       String issue, long indexRevision, Source source, String retryRef, String sentFor,
                       String conflictSource, List<Peer> peers) {}
    record Projection(String title, String channel, String stage, OffsetDateTime created, Integer size,
                      String retryOrigin, String revisionOrigin, Boolean reportCandidate) {
        static Projection of(Task task) {
            return new Projection(task.title(), task.channel().name(), task.status().name(),
                    task.createdAt().atOffset(ZoneOffset.UTC), task.receipts().size(), task.sourceTaskId(), task.revisionOf(),
                    affectsReport(task));
        }
    }
    record DueTask(String id, OffsetDateTime due, long seq) {}
    record Backlog(long dueChecks, long oldestDelayMillis, long isolatedDueChecks) {}
    record Page(List<Task> tasks, int isolatedCount, Long nextBefore) {}

    static final String RUNNABLE = "(summary_issue IS NULL OR summary_issue = 'SUMMARY_WRITE_FAILED')";
    // A restart always invalidates the browser's last view, even with an empty database.
    private final String instance = UUID.randomUUID().toString();
    private final AtomicLong changes = new AtomicLong();
    private final AtomicLong reportChanges = new AtomicLong();

    String changeToken() {
        return instance + "-" + changes.get();
    }

    String reportToken() {
        return instance + "-" + reportChanges.get();
    }

    private void changed(boolean affectsReport) {
        // Publish the report revision before the page token that wakes the browser.
        if (affectsReport) reportChanges.incrementAndGet();
        changes.incrementAndGet();
    }

    private static boolean affectsReport(Task task) {
        // Active retry applications affect follow-up advice even before there are receipts.
        return task.sourceTaskId() != null || switch (task.status()) {
            case COMPLETED, EXPIRED -> true;
            default -> false;
        };
    }

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final RetryHistory history;
    private final SnapshotReader snapshots;
    private final TaskQueries reads;
    private final TaskRecovery recovery;

    TaskStore(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
        this.history = new RetryHistory(jdbc, json);
        this.snapshots = new SnapshotReader(new SnapshotIsolation(json), history);
        this.reads = new TaskQueries(jdbc, snapshots);
        this.recovery = new TaskRecovery(jdbc, reads, snapshots, history, () -> changed(true));
    }

    void restoreRetryReferences() {
        history.restoreReferences();
    }

    List<Task> list() {
        return listing().tasks();
    }

    Page listing() {
        return reads.listing();
    }

    Page page(int limit, Long before) {
        return reads.page(limit, before);
    }

    boolean sampleExists(String id, String key) {
        return reads.sampleExists(id, key);
    }

    Task checked(String id) {
        return reads.checked(id);
    }

    Task get(String id) {
        return recovery.readDueTask(id);
    }

    Optional<Saved> replay(String key, String body) {
        return reads.replay(key, body);
    }

    Saved insertApplication(String key, String body, Task task, Task origin) {
        if (task.sourceTaskId() != null && !snapshots.canInsertRetry(task, origin)) {
            // A concurrent request may have won since TaskApi's initial replay lookup.
            return replay(key, body).orElseThrow(() -> new IllegalStateException("重试历史冲突，请先核对原任务和历次申请"));
        }
        return insert(key, body, task);
    }

    Saved insert(String key, String body, Task task) {
        var view = Projection.of(task);
        try {
            jdbc.sql("""
                    INSERT INTO message_task (task_id, request_key, request_body, revision, snapshot, scheduled_at,
                        summary_title, summary_channel, summary_stage, summary_created, summary_size, retry_origin, revision_origin,
                        report_candidate, retry_sent_for, retry_ref)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(task.id(), key, body, task.version(), write(task), dueTime(task), view.title(),
                            view.channel(), view.stage(), view.created(), view.size(), view.retryOrigin(), view.revisionOrigin(),
                            view.reportCandidate(), sentFor(task), Objects.toString(task.sourceTaskId(), "")).update();
            changed(affectsReport(task));
            return new Saved(task, true);
        } catch (DuplicateKeyException duplicate) {
            // A concurrent request can win the insert after our optimistic lookup.
            return replay(key, body).orElseThrow(() -> duplicate);
        }
    }

    Task replace(Task task, long expectedVersion) {
        if (!replaceIfCurrent(task, expectedVersion, false)) {
            throw new IllegalStateException("任务已被更新，请刷新后重试");
        }
        return task;
    }

    boolean replaceIfCurrent(Task task, long expectedVersion) {
        return replaceIfCurrent(task, expectedVersion, true);
    }

    static String sentFor(Task task) {
        return task.status() == Status.COMPLETED ? task.sourceTaskId() : null;
    }

    private boolean replaceIfCurrent(Task task, long expectedVersion, boolean scheduler) {
        String claim = sentFor(task);
        if (claim != null) {
            // A successor may have appeared since the manual action or timer read this plan.
            var entry = reads.lookup(task.id());
            if (!snapshots.canCompleteRetry(entry, task, expectedVersion)) return false;
        }
        try {
            return update(task, expectedVersion, scheduler, claim);
        } catch (DuplicateKeyException duplicate) {
            // The unique claim and the simulated receipts commit together, even across service instances.
            if (claim == null) throw duplicate;
            snapshots.remember(task.id());
            return false;
        }
    }

    private boolean update(Task task, long expectedVersion, boolean scheduler, String claim) {
        var view = Projection.of(task);
        boolean saved = jdbc.sql("""
                UPDATE message_task SET revision = ?, snapshot = ?, scheduled_at = ?, summary_issue = NULL,
                    summary_title = ?, summary_channel = ?, summary_stage = ?, summary_created = ?,
                    summary_size = ?, retry_origin = ?, revision_origin = ?, report_candidate = ?, retry_sent_for = ?,
                    retry_conflict_source = NULL
                WHERE task_id = ? AND revision = ? AND retry_sent_for IS NULL AND
                """ + (scheduler ? RUNNABLE : "summary_issue IS NULL"))
                .params(task.version(), write(task), dueTime(task), view.title(), view.channel(), view.stage(),
                        view.created(), view.size(), view.retryOrigin(), view.revisionOrigin(), view.reportCandidate(),
                        claim, task.id(), expectedVersion).update() == 1;
        // Even a scheduler transition to ON_HOLD can clear SUMMARY_WRITE_FAILED and change report isolation.
        if (saved) changed(scheduler || affectsReport(task));
        return saved;
    }

    List<String> dueIds(Instant now) {
        return dueBatch(now, null).stream().map(DueTask::id).toList();
    }

    Backlog backlog(Instant now) {
        return reads.backlog(now);
    }

    List<DueTask> dueBatch(Instant through, DueTask after) {
        return reads.dueBatch(through, after);
    }

    void forEachIndexedTask(Consumer<IndexedTask> action) {
        reads.forEachIndexedTask(action);
    }

    Long auditProjections(Long before) {
        return recovery.auditProjections(before);
    }

    void repairMissingTimers() {
        recovery.repairMissingTimers();
    }

    List<Task> family(String id) {
        return reads.family(id);
    }

    int forReport(Consumer<Task> accept) {
        return reads.forReport(accept);
    }

    SnapshotIsolation.Report diagnostics() {
        return recovery.diagnostics();
    }

    void recheckIsolated() {
        recovery.recheckIsolated();
    }

    void reconcileDueTime(IndexedTask entry) {
        recovery.reconcileDueTime(entry);
    }

    static OffsetDateTime dueTime(Task task) {
        Instant next = task.nextCheckAt();
        return next == null ? null : next.atOffset(ZoneOffset.UTC);
    }

    String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法写入任务快照", e);
        }
    }
}
