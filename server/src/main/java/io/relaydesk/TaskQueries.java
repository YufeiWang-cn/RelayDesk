package io.relaydesk;

import io.relaydesk.SnapshotIsolation.Peer;
import io.relaydesk.domain.Task;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.function.Consumer;
import org.springframework.jdbc.core.simple.JdbcClient;

import static io.relaydesk.TaskStore.*;

/** Snapshot reads for the API, reports and batch workers, including the evidence needed for validation. */
final class TaskQueries {
    private final JdbcClient jdbc;
    private final SnapshotReader snapshots;

    TaskQueries(JdbcClient jdbc, SnapshotReader snapshots) {
        this.jdbc = jdbc;
        this.snapshots = snapshots;
    }

    record IndexedPage(List<IndexedTask> rows, Long nextBefore) {}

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
            END AS source_revision, retry_ref, retry_sent_for, retry_conflict_source,
            CASE WHEN retry_ref <> '' AND COALESCE(summary_stage, '') NOT IN
                    ('COMPLETED', 'CANCELLED', 'EXPIRED', 'REJECTED') THEN
                ARRAY(SELECT ROW(peer.task_id, peer.revision, peer.snapshot, peer.summary_issue, peer.retry_sent_for)
                      FROM message_task peer WHERE peer.retry_ref = message_task.retry_ref
                      AND peer.task_id <> message_task.task_id)
            END AS retry_peers
            """;

    Page listing() {
        return jdbc.sql("SELECT " + COLUMNS + " FROM message_task ORDER BY seq DESC").query(rs -> {
            var tasks = new ArrayList<Task>();
            int isolated = 0;
            while (rs.next()) {
                var result = snapshots.read(indexed(rs));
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
            var result = snapshots.read(entry);
            if (result.error() == null) tasks.add(result.task());
        }
        return new Page(List.copyOf(tasks), page.rows().size() - tasks.size(), page.nextBefore());
    }

    boolean sampleExists(String id, String key) {
        return jdbc.sql("SELECT COUNT(*) FROM message_task WHERE task_id = ? OR request_key = ?")
                .params(id, key).query(Long.class).single() > 0;
    }

    IndexedTask lookup(String id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM message_task WHERE task_id = ?")
                .param(id).query((rs, i) -> indexed(rs)).optional()
                .orElseThrow(() -> new NoSuchElementException("未找到任务，请核对任务编号"));
    }

    Task checked(String id) {
        return snapshots.read(lookup(id)).required();
    }

    Optional<Saved> replay(String key, String body) {
        return jdbc.sql("SELECT request_body, " + COLUMNS + " FROM message_task WHERE request_key = ?")
                .param(key).query((rs, i) -> {
                    if (!rs.getString(1).equals(body)) {
                        throw new IllegalStateException("该请求标识已用于其他内容，请重新创建");
                    }
                    return new Saved(snapshots.read(indexed(rs)).required(), false);
                }).optional();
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
                rs.getString("retry_ref"), rs.getString("retry_sent_for"),
                rs.getString("retry_conflict_source"), peers(rs));
    }

    // H2 exposes each ROW inside the correlated ARRAY as a single-row JDBC result set.
    // Null means the index did not suggest an active retry. Inspect a conflicting snapshot separately.
    private static List<Peer> peers(ResultSet rs) throws SQLException {
        var array = rs.getArray("retry_peers");
        if (array == null) return null;
        try {
            var peers = new ArrayList<Peer>();
            for (Object value : (Object[]) array.getArray()) {
                try (ResultSet peer = (ResultSet) value) {
                    if (peer.next()) peers.add(RetryHistory.readPeer(peer));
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

    IndexedPage indexedPage(int limit, Long before, String condition, String order) {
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

    List<IndexedTask> indexedTasks(List<String> ids) {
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
                var result = snapshots.read(indexed(rs));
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
                var result = snapshots.read(indexed(rs));
                if (result.error() == null) accept.accept(result.task());
                else isolated++;
            }
            return isolated;
        });
    }
}
