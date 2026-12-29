package io.relaydesk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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
    record IndexedTask(String id, long revision, OffsetDateTime due, String snapshot, Projection projection, String issue) {}
    record Projection(String title, String channel, String stage, OffsetDateTime created, int size,
                      String retryOrigin, String revisionOrigin) {
        static Projection of(Task task) {
            return new Projection(task.title(), task.channel().name(), task.status().name(),
                    task.createdAt().atOffset(ZoneOffset.UTC), task.receipts().size(), task.sourceTaskId(), task.revisionOf());
        }
    }
    record DueTask(String id, OffsetDateTime due, long seq) {}
    record Backlog(long dueChecks, long oldestDelayMillis, long isolatedDueChecks) {}
    record Page(List<Task> tasks, int isolatedCount, Long nextBefore) {}
    private record IndexedPage(List<IndexedTask> rows, Long nextBefore) {}

    private static final String COLUMNS = """
            task_id, revision, scheduled_at, snapshot, summary_title, summary_channel, summary_stage,
            summary_created, summary_size, retry_origin, revision_origin, summary_issue
            """;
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

    TaskStore(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
        this.isolation = new SnapshotIsolation(json);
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

    private SnapshotIsolation.Check lookup(String id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM message_task WHERE task_id = ?")
                .param(id).query((rs, i) -> isolation.read(indexed(rs))).optional()
                .orElseThrow(() -> new NoSuchElementException("未找到任务，请核对任务编号"));
    }

    Task checked(String id) {
        return lookup(id).required();
    }

    // The worker counts stale revisions as conditional-write conflicts. HTTP callers use checked().
    Task get(String id) {
        var result = lookup(id);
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

    Saved insert(String key, String body, Task task) {
        var view = Projection.of(task);
        try {
            jdbc.sql("""
                    INSERT INTO message_task (task_id, request_key, request_body, revision, snapshot, scheduled_at,
                        summary_title, summary_channel, summary_stage, summary_created, summary_size, retry_origin, revision_origin)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(task.id(), key, body, task.version(), write(task), dueTime(task), view.title(),
                            view.channel(), view.stage(), view.created(), view.size(), view.retryOrigin(), view.revisionOrigin()).update();
            changed(affectsReport(task));
            return new Saved(task, true);
        } catch (DuplicateKeyException duplicate) {
            // A concurrent request can win the insert after our optimistic lookup.
            return replay(key, body).orElseThrow(() -> duplicate);
        }
    }

    Task replace(Task task, long expectedVersion) {
        if (!replaceIfCurrent(task, expectedVersion)) {
            throw new IllegalStateException("任务已被更新，请刷新后重试");
        }
        return task;
    }

    boolean replaceIfCurrent(Task task, long expectedVersion) {
        var view = Projection.of(task);
        boolean saved = jdbc.sql("""
                UPDATE message_task SET revision = ?, snapshot = ?, scheduled_at = ?, summary_issue = NULL,
                    summary_title = ?, summary_channel = ?, summary_stage = ?, summary_created = ?,
                    summary_size = ?, retry_origin = ?, revision_origin = ?
                WHERE task_id = ? AND revision = ?
                """).params(task.version(), write(task), dueTime(task), view.title(), view.channel(), view.stage(),
                        view.created(), view.size(), view.retryOrigin(), view.revisionOrigin(), task.id(), expectedVersion).update() == 1;
        if (saved) changed(affectsReport(task));
        return saved;
    }

    List<String> dueIds(Instant now) {
        return dueBatch(now, null).stream().map(DueTask::id).toList();
    }

    // Include unverified legacy timers. Confirmed issues have a separate recovery queue.
    Backlog backlog(Instant now) {
        return jdbc.sql("""
                SELECT COUNT(*) - COUNT(summary_issue), MIN(CASE WHEN summary_issue IS NULL THEN scheduled_at END),
                       COUNT(summary_issue) FROM message_task WHERE scheduled_at <= ?
                """)
                .param(now.atOffset(ZoneOffset.UTC)).query((rs, i) -> {
                    OffsetDateTime oldest = rs.getObject(2, OffsetDateTime.class);
                    return new Backlog(rs.getLong(1), oldest == null ? 0
                            : Duration.between(oldest.toInstant(), now).toMillis(), rs.getLong(3));
                }).single();
    }

    List<DueTask> dueBatch(Instant through, DueTask after) {
        String query = "SELECT task_id, scheduled_at, seq FROM message_task WHERE scheduled_at <= ? AND summary_issue IS NULL";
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
                        rs.getObject("summary_created", OffsetDateTime.class), rs.getInt("summary_size"),
                        rs.getString("retry_origin"), rs.getString("revision_origin")), rs.getString("summary_issue"));
    }

    private IndexedPage indexedPage(int limit, Long before) {
        String query = "SELECT seq, " + COLUMNS + " FROM message_task";
        if (before != null) query += " WHERE seq < ?";
        var statement = jdbc.sql(query + " ORDER BY seq DESC LIMIT ?");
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
        return jdbc.sql("SELECT " + COLUMNS + """
                FROM message_task WHERE task_id <> ? AND
                  (task_id = ? OR retry_origin IN (?, ?) OR revision_origin IN (?, ?)) ORDER BY seq
                """).params(id, parent, id, parent, id, parent).query(rs -> {
            while (rs.next()) {
                var result = isolation.read(indexed(rs));
                if (result.error() == null) tasks.add(result.task());
            }
            return List.copyOf(tasks);
        });
    }

    // Keep channel comparisons global, but skip unrelated drafts and review histories.
    // Pending rows still need validation. Quarantined rows cannot contribute to totals.
    int forReport(Consumer<Task> accept) {
        return jdbc.sql("SELECT " + COLUMNS + """
                FROM message_task
                WHERE summary_stage IN ('COMPLETED', 'EXPIRED') OR retry_origin IS NOT NULL OR summary_stage IS NULL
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
        known.addAll(jdbc.sql("SELECT task_id FROM message_task WHERE summary_issue IS NOT NULL ORDER BY seq DESC")
                .query(String.class).list());
        var ids = List.copyOf(known);
        var items = new ArrayList<SnapshotIsolation.Item>();
        for (int i = 0; i < ids.size(); i += BATCH_SIZE) {
            for (var entry : indexedTasks(ids.subList(i, Math.min(i + BATCH_SIZE, ids.size())))) {
                var error = isolation.inspect(entry).error();
                if (error == null && entry.issue() != null) {
                    // This snapshot can be read but the worker has not yet restored its indexes.
                    error = SnapshotIsolation.Code.PROJECTION_FAILED;
                }
                if (error != null) items.add(new SnapshotIsolation.Item(entry.id(), error));
            }
        }
        return new SnapshotIsolation.Report(items.size(), List.copyOf(items));
    }

    // Repaired rows may have no due-time index at all, so the normal timer query cannot find them.
    @Scheduled(initialDelay = 5000, fixedDelay = 5000)
    void recheckIsolated() {
        var ids = isolation.nextBatch(BATCH_SIZE);
        if (ids.isEmpty()) return;
        for (var entry : indexedTasks(ids)) {
            try {
                var check = isolation.inspect(entry);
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
        var result = isolation.read(entry);
        if (result.error() != null) hideIsolated(entry, result.error());
        reconcileDueTime(entry, result.required());
    }

    private void hideIsolated(IndexedTask entry, SnapshotIsolation.Code error) {
        if (!error.name().equals(entry.issue()) && jdbc.sql("""
                UPDATE message_task SET summary_stage = NULL, summary_issue = ? WHERE task_id = ? AND revision = ?
                """).params(error.name(), entry.id(), entry.revision()).update() == 1) changed(true);
    }

    private void reconcileDueTime(IndexedTask entry, Task task) {
        OffsetDateTime due = dueTime(task);
        Projection view = Projection.of(task);
        if (entry.issue() != null || !Objects.equals(due, entry.due()) || !view.equals(entry.projection())) {
            try {
                if (jdbc.sql("""
                        UPDATE message_task SET scheduled_at = ?, summary_title = ?, summary_channel = ?, summary_stage = ?,
                            summary_created = ?, summary_size = ?, retry_origin = ?, revision_origin = ?, summary_issue = NULL
                        WHERE task_id = ? AND revision = ?
                        """).params(due, view.title(), view.channel(), view.stage(), view.created(), view.size(),
                                view.retryOrigin(), view.revisionOrigin(), entry.id(), entry.revision()).update() != 1) return;
            } catch (RuntimeException failure) {
                hideIsolated(entry, SnapshotIsolation.Code.PROJECTION_FAILED);
                throw failure;
            }
            changed(true);
        }
        isolation.restored(entry.id());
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
