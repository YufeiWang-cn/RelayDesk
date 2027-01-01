package io.relaydesk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Status;
import io.relaydesk.domain.Task;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;

/** A single row is the consistency boundary for a task, its receipts and its history. */
@Repository
class TaskStore {
    private static final Logger log = LoggerFactory.getLogger(TaskStore.class);
    static final int BATCH_SIZE = 100;
    record Saved(Task task, boolean created) {}
    record IndexedTask(String id, long revision, OffsetDateTime due, String snapshot, Projection projection,
                       String issue, long indexRevision, SnapshotIsolation.Source source, String retryRef, String sentFor,
                       List<RetryHistory.Peer> peers) {}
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
    private record IndexedPage(List<IndexedTask> rows, Long nextBefore) {}

    // Fetch any indexed retry source in the same statement, including when streaming a report.
    // A source is read as evidence only, never followed recursively.
    private static final String COLUMNS = """
            task_id, revision, scheduled_at, snapshot, summary_title, summary_channel, summary_stage,
            summary_created, summary_size, retry_origin, revision_origin, report_candidate, summary_issue, index_revision,
            CASE WHEN retry_ref <> '' THEN
                (SELECT original.snapshot FROM message_task original
                 WHERE original.task_id = message_task.retry_ref AND original.summary_issue IS NULL)
            END AS source_snapshot,
            CASE WHEN retry_ref <> '' THEN
                (SELECT original.revision FROM message_task original
                 WHERE original.task_id = message_task.retry_ref AND original.summary_issue IS NULL)
            END AS source_revision, retry_ref, retry_sent_for,
            CASE WHEN retry_ref <> '' AND COALESCE(summary_stage, '') NOT IN
                    ('COMPLETED', 'CANCELLED', 'EXPIRED', 'REJECTED') THEN
                ARRAY(SELECT ROW(peer.task_id, peer.revision, peer.snapshot, peer.summary_issue, peer.retry_sent_for)
                      FROM message_task peer WHERE peer.retry_ref = message_task.retry_ref
                      AND peer.task_id <> message_task.task_id)
            END AS retry_peers
            """;
    private static final String RUNNABLE = "(summary_issue IS NULL OR summary_issue = 'SUMMARY_WRITE_FAILED')";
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
    private final SnapshotIsolation isolation;
    private final RetryHistory history;
    private Long isolatedBefore;
    private Long missingTimerBefore;

    TaskStore(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
        this.history = new RetryHistory(jdbc, json);
        this.isolation = new SnapshotIsolation(json, jdbc, history);
    }

    void restoreRetryReferences() {
        history.restoreReferences();
    }

    List<Task> list() {
        return listing().tasks();
    }

    Page listing() {
        return jdbc.sql("SELECT " + COLUMNS + " FROM message_task ORDER BY seq DESC").query(rs -> {
            var tasks = new ArrayList<Task>();
            int isolated = 0;
            while (rs.next()) {
                var result = isolation.read(indexed(rs));
                if (result.error() == null) tasks.add(result.task());
                else isolated++;
            }
            return new Page(List.copyOf(tasks), isolated, null);
        });
    }

    Page page(int limit, Long before) {
        if (limit < 1 || limit > BATCH_SIZE) throw new IllegalArgumentException("每页任务数须为 1 至 100");
        if (before != null && before < 1) throw new IllegalArgumentException("分页游标须为正整数");
        var page = indexedPage(limit, before);
        var tasks = new ArrayList<Task>(page.rows().size());
        for (var entry : page.rows()) {
            var result = isolation.read(entry);
            if (result.error() == null) tasks.add(result.task());
        }
        return new Page(List.copyOf(tasks), page.rows().size() - tasks.size(), page.nextBefore());
    }

    boolean sampleExists(String id, String key) {
        return jdbc.sql("SELECT COUNT(*) FROM message_task WHERE task_id = ? OR request_key = ?")
                .params(id, key).query(Long.class).single() > 0;
    }

    private IndexedTask lookup(String id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM message_task WHERE task_id = ?")
                .param(id).query((rs, i) -> indexed(rs)).optional()
                .orElseThrow(() -> new NoSuchElementException("未找到任务，请核对任务编号"));
    }

    Task checked(String id) {
        return isolation.read(lookup(id)).required();
    }

    // The worker counts stale revisions as conditional-write conflicts. HTTP callers use checked().
    Task get(String id) {
        var entry = lookup(id);
        if (SnapshotIsolation.Code.SUMMARY_WRITE_FAILED.name().equals(entry.issue())) {
            // Only the worker may proceed, and only while the stored timer still matches the verified snapshot.
            var check = isolation.forRepair(entry);
            if (check.error() != null) hideIsolated(entry, check.error());
            Task task = check.required();
            if (!verifiedTimer(entry, task)) {
                hideIsolated(entry, SnapshotIsolation.Code.PROJECTION_FAILED);
                throw new SnapshotIsolation.IsolatedTask();
            }
            return task;
        }
        var result = isolation.read(entry);
        return result.error() == SnapshotIsolation.Code.VERSION_MISMATCH ? result.task() : result.required();
    }

    Optional<Saved> replay(String key, String body) {
        return jdbc.sql("SELECT request_body, " + COLUMNS + " FROM message_task WHERE request_key = ?")
                .param(key).query((rs, i) -> {
                    if (!rs.getString(1).equals(body)) {
                        throw new IllegalStateException("该请求标识已用于其他内容，请重新创建");
                    }
                    return new Saved(isolation.read(indexed(rs)).required(), false);
                }).optional();
    }

    Saved insertApplication(String key, String body, Task task, Task origin) {
        if (task.sourceTaskId() != null && !isolation.canInsertRetry(task, origin)) {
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

    private static String sentFor(Task task) {
        return task.status() == Status.COMPLETED ? task.sourceTaskId() : null;
    }

    private boolean replaceIfCurrent(Task task, long expectedVersion, boolean scheduler) {
        String claim = sentFor(task);
        if (claim != null) {
            // A successor may have appeared since the manual action or timer read this plan.
            var entry = lookup(task.id());
            if (entry.revision() != expectedVersion || history.disputed(claim)) return false;
            var check = isolation.forRepair(entry);
            if (check.error() != null || !claim.equals(check.task().sourceTaskId())
                    || check.task().generation() != task.generation()) return false;
        }
        try {
            return update(task, expectedVersion, scheduler, claim);
        } catch (DuplicateKeyException duplicate) {
            // The unique claim and the simulated receipts commit together, even across service instances.
            if (claim == null) throw duplicate;
            isolation.remember(task.id());
            return false;
        }
    }

    private boolean update(Task task, long expectedVersion, boolean scheduler, String claim) {
        var view = Projection.of(task);
        boolean saved = jdbc.sql("""
                UPDATE message_task SET revision = ?, snapshot = ?, scheduled_at = ?, summary_issue = NULL,
                    summary_title = ?, summary_channel = ?, summary_stage = ?, summary_created = ?,
                    summary_size = ?, retry_origin = ?, revision_origin = ?, report_candidate = ?, retry_sent_for = ?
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

    // Include legacy timers and verified timers whose display fields could not be written.
    Backlog backlog(Instant now) {
        return jdbc.sql("""
                SELECT COUNT(CASE WHEN %1$s THEN 1 END), MIN(CASE WHEN %1$s THEN scheduled_at END),
                       COUNT(CASE WHEN NOT %1$s THEN 1 END) FROM message_task WHERE scheduled_at <= ?
                """.formatted(RUNNABLE))
                .param(now.atOffset(ZoneOffset.UTC)).query((rs, i) -> {
                    OffsetDateTime oldest = rs.getObject(2, OffsetDateTime.class);
                    return new Backlog(rs.getLong(1), oldest == null ? 0
                            : Duration.between(oldest.toInstant(), now).toMillis(), rs.getLong(3));
                }).single();
    }

    List<DueTask> dueBatch(Instant through, DueTask after) {
        String query = "SELECT task_id, scheduled_at, seq FROM message_task WHERE scheduled_at <= ? AND " + RUNNABLE;
        if (after != null) query += " AND (scheduled_at, seq) > (?, ?)";
        var statement = jdbc.sql(query + " ORDER BY scheduled_at, seq LIMIT ?").param(through.atOffset(ZoneOffset.UTC));
        if (after != null) statement.params(after.due(), after.seq());
        return statement.param(BATCH_SIZE).query((rs, i) -> new DueTask(rs.getString(1),
                rs.getObject(2, OffsetDateTime.class), rs.getLong(3))).list();
    }

    private static IndexedTask indexed(ResultSet rs) throws SQLException {
        return new IndexedTask(rs.getString("task_id"), rs.getLong("revision"),
                rs.getObject("scheduled_at", OffsetDateTime.class), rs.getString("snapshot"),
                new Projection(rs.getString("summary_title"), rs.getString("summary_channel"), rs.getString("summary_stage"),
                        rs.getObject("summary_created", OffsetDateTime.class), rs.getObject("summary_size", Integer.class),
                        rs.getString("retry_origin"), rs.getString("revision_origin"), rs.getObject("report_candidate", Boolean.class)),
                rs.getString("summary_issue"), rs.getLong("index_revision"),
                SnapshotIsolation.Source.from(rs.getString("source_snapshot"), rs.getLong("source_revision")),
                rs.getString("retry_ref"), rs.getString("retry_sent_for"), peers(rs));
    }

    // H2 exposes each ROW inside the correlated ARRAY as a single-row JDBC result set.
    // Null means the index did not suggest an active retry. Inspect a conflicting snapshot separately.
    private static List<RetryHistory.Peer> peers(ResultSet rs) throws SQLException {
        var array = rs.getArray("retry_peers");
        if (array == null) return null;
        try {
            var peers = new ArrayList<RetryHistory.Peer>();
            for (Object value : (Object[]) array.getArray()) {
                try (ResultSet peer = (ResultSet) value) {
                    if (peer.next()) peers.add(RetryHistory.Peer.read(peer));
                }
            }
            return peers;
        } finally {
            array.free();
        }
    }

    private IndexedPage indexedPage(int limit, Long before) {
        return indexedPage(limit, before, "1 = 1", "seq DESC");
    }

    private IndexedPage indexedPage(int limit, Long before, String condition, String order) {
        String query = "SELECT seq, " + COLUMNS + " FROM message_task WHERE " + condition;
        if (before != null) query += " AND seq < ?";
        var statement = jdbc.sql(query + " ORDER BY " + order + " LIMIT ?");
        if (before != null) statement.param(before);
        return statement.param(limit + 1).query(rs -> {
            var rows = new ArrayList<IndexedTask>(limit);
            long last = 0;
            while (rs.next()) {
                // Look ahead without reading the extra CLOB. Even an entirely isolated page advances.
                if (rows.size() == limit) return new IndexedPage(rows, last);
                rows.add(indexed(rs));
                last = rs.getLong("seq");
            }
            return new IndexedPage(rows, null);
        });
    }

    // Close the query before processing each batch so timer repairs can use a separate statement.
    void forEachIndexedTask(Consumer<IndexedTask> action) {
        Long before = null;
        do {
            var page = indexedPage(BATCH_SIZE, before);
            page.rows().forEach(action);
            before = page.nextBefore();
        } while (before != null);
    }

    // Visit one bounded slice independent of the report predicate. Newer inserts wait for the next sweep.
    // Already isolated records have their own repair queue and cannot crowd out this scan.
    Long auditProjections(Long before) {
        // H2 needs the constant leading key in ORDER BY to stop the index scan at the page boundary.
        var page = indexedPage(BATCH_SIZE, before, "summary_issue IS NULL", "summary_issue DESC, seq DESC");
        repairBatch(page.rows());
        return page.nextBefore();
    }

    // Missing timers never appear in the due index. Verify a bounded slice before dispatch, even without UI reads.
    void repairMissingTimers() {
        var page = indexedPage(BATCH_SIZE, missingTimerBefore,
                "summary_stage = 'SCHEDULED' AND scheduled_at IS NULL AND summary_issue IS NULL",
                "summary_stage DESC, scheduled_at DESC, seq DESC");
        repairBatch(page.rows());
        missingTimerBefore = page.nextBefore();
    }

    private List<IndexedTask> indexedTasks(List<String> ids) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM message_task WHERE task_id IN (:ids) ORDER BY seq DESC")
                .param("ids", ids).query((rs, i) -> indexed(rs)).list();
    }

    // Fetch only the current task's origin, siblings and immediate successors, regardless of the list filter.
    List<Task> family(String id) {
        Task current = checked(id);
        String origin = current.sourceTaskId() != null ? current.sourceTaskId() : current.revisionOf();
        String parent = origin == null ? id : origin;
        var tasks = new ArrayList<Task>();
        tasks.add(current);
        return jdbc.sql("SELECT " + COLUMNS + " FROM message_task WHERE task_id <> :id AND "
                + TaskFamily.MATCH + " ORDER BY seq").param("id", id).param("parent", parent).query(rs -> {
            while (rs.next()) {
                var result = isolation.read(indexed(rs));
                if (result.error() == null) tasks.add(result.task());
            }
            return List.copyOf(tasks);
        });
    }

    // The independently stored candidate flag keeps reports complete if a stage or retry link is lost.
    // Fall back to the old hints as well, including unclassified and isolated rows.
    int forReport(Consumer<Task> accept) {
        return jdbc.sql("SELECT " + COLUMNS + """
                FROM message_task
                WHERE report_candidate IS NOT FALSE OR summary_stage IN ('COMPLETED', 'EXPIRED')
                    OR retry_origin IS NOT NULL OR retry_ref <> '' OR summary_stage IS NULL OR summary_issue IS NOT NULL
                ORDER BY seq DESC
                """).query(rs -> {
            int isolated = 0;
            while (rs.next()) {
                if (rs.getString("summary_issue") != null) {
                    isolated++;
                    continue;
                }
                var result = isolation.read(indexed(rs));
                if (result.error() == null) accept.accept(result.task());
                else isolated++;
            }
            return isolated;
        });
    }

    // Include persisted issues even while startup is still discovering candidates for the in-memory queue.
    SnapshotIsolation.Report diagnostics() {
        var known = new LinkedHashSet<>(isolation.knownIds());
        known.addAll(jdbc.sql("SELECT task_id FROM message_task WHERE summary_state = 'ISOLATED' ORDER BY summary_state DESC, seq DESC")
                .query(String.class).list());
        var ids = List.copyOf(known);
        var items = new ArrayList<SnapshotIsolation.Item>();
        for (int i = 0; i < ids.size(); i += BATCH_SIZE) {
            for (var entry : indexedTasks(ids.subList(i, Math.min(i + BATCH_SIZE, ids.size())))) {
                var check = isolation.inspect(entry);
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
    @Scheduled(initialDelay = 5000, fixedDelay = 5000)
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
                isolation.remember(rs.getString(2));
            }
            return Optional.<Long>empty();
        }).orElse(null);
        var ids = isolation.nextBatch(BATCH_SIZE);
        if (!ids.isEmpty()) repairBatch(indexedTasks(ids));
    }

    private void repairBatch(List<IndexedTask> entries) {
        for (var entry : entries) {
            try {
                var check = isolation.forRepair(entry);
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
        var result = isolation.forRepair(entry);
        if (result.error() != null) hideIsolated(entry, result.error());
        reconcileDueTime(entry, result.required());
    }

    // Task revisions guard business changes. The index revision also guards overlapping repairs at the
    // same business revision. Verify the source snapshot in case it was restored independently.
    private static final String SAME_SOURCE =
            " WHERE task_id = ? AND revision = ? AND index_revision = ? AND snapshot = ?";

    private void hideIsolated(IndexedTask entry, SnapshotIsolation.Code error) {
        if (!error.name().equals(entry.issue()) && jdbc.sql("""
                UPDATE message_task SET summary_stage = NULL, summary_issue = ?, index_revision = index_revision + 1
                """ + SAME_SOURCE)
                .params(error.name(), entry.id(), entry.revision(), entry.indexRevision(), entry.snapshot()).update() == 1) {
            isolation.remember(entry.id());
            changed(true);
        }
    }

    private void reconcileDueTime(IndexedTask entry, Task task) {
        OffsetDateTime due = dueTime(task);
        Projection view = Projection.of(task);
        String claim = sentFor(task);
        if (entry.issue() != null || !Objects.equals(due, entry.due()) || !view.equals(entry.projection())
                || !Objects.equals(claim, entry.sentFor())) {
            try {
                if (jdbc.sql("""
                        UPDATE message_task SET scheduled_at = ?, summary_title = ?, summary_channel = ?, summary_stage = ?,
                            summary_created = ?, summary_size = ?, retry_origin = ?, revision_origin = ?, report_candidate = ?,
                            retry_sent_for = ?, summary_issue = NULL, index_revision = index_revision + 1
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
            changed(true);
        }
        isolation.restored(entry.id());
    }

    private static boolean verifiedTimer(IndexedTask entry, Task task) {
        return entry.due() != null && entry.due().toInstant().equals(task.nextCheckAt());
    }

    private static OffsetDateTime dueTime(Task task) {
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
