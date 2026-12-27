package io.relaydesk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Task;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** A single row is the consistency boundary for a task, its receipts and its history. */
@Repository
class TaskStore {
    static final int BATCH_SIZE = 100;
    record Saved(Task task, boolean created) {}
    record IndexedTask(String id, long revision, OffsetDateTime due, String snapshot) {}
    record DueTask(String id, OffsetDateTime due, long seq) {}
    record Backlog(long dueChecks, long oldestDelayMillis) {}

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    TaskStore(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    List<Task> list() {
        return jdbc.sql("SELECT snapshot FROM message_task ORDER BY seq DESC")
                .query((rs, i) -> read(rs.getString(1))).list();
    }

    Task get(String id) {
        return jdbc.sql("SELECT snapshot FROM message_task WHERE task_id = ?")
                .param(id).query((rs, i) -> read(rs.getString(1))).optional()
                .orElseThrow(() -> new NoSuchElementException("未找到任务"));
    }

    Optional<Saved> replay(String key, String body) {
        return jdbc.sql("SELECT request_body, snapshot FROM message_task WHERE request_key = ?")
                .param(key).query((rs, i) -> {
                    if (!rs.getString(1).equals(body)) {
                        throw new IllegalStateException("该请求标识已用于其他内容，请重新创建");
                    }
                    return new Saved(read(rs.getString(2)), false);
                }).optional();
    }

    Saved insert(String key, String body, Task task) {
        try {
            jdbc.sql("""
                    INSERT INTO message_task (task_id, request_key, request_body, revision, snapshot, scheduled_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """).params(task.id(), key, body, task.version(), write(task), dueTime(task)).update();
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
        return jdbc.sql("""
                UPDATE message_task SET revision = ?, snapshot = ?, scheduled_at = ?
                WHERE task_id = ? AND revision = ?
                """).params(task.version(), write(task), dueTime(task), task.id(), expectedVersion).update() == 1;
    }

    List<String> dueIds(Instant now) {
        return dueBatch(now, null).stream().map(DueTask::id).toList();
    }

    // Include all due checks, even when a snapshot is damaged or the queue spans several batches.
    Backlog backlog(Instant now) {
        return jdbc.sql("SELECT COUNT(*), MIN(scheduled_at) FROM message_task WHERE scheduled_at <= ?")
                .param(now.atOffset(ZoneOffset.UTC)).query((rs, i) -> {
                    OffsetDateTime oldest = rs.getObject(2, OffsetDateTime.class);
                    return new Backlog(rs.getLong(1), oldest == null ? 0
                            : Duration.between(oldest.toInstant(), now).toMillis());
                }).single();
    }

    List<DueTask> dueBatch(Instant through, DueTask after) {
        String query = "SELECT task_id, scheduled_at, seq FROM message_task WHERE scheduled_at <= ?";
        if (after != null) query += " AND (scheduled_at, seq) > (?, ?)";
        var statement = jdbc.sql(query + " ORDER BY scheduled_at, seq LIMIT ?").param(through.atOffset(ZoneOffset.UTC));
        if (after != null) statement.params(after.due(), after.seq());
        return statement.param(BATCH_SIZE).query((rs, i) -> new DueTask(rs.getString(1),
                rs.getObject(2, OffsetDateTime.class), rs.getLong(3))).list();
    }

    // Older rows indexed only the scheduled send. Repair the derived index without rewriting history.
    List<IndexedTask> indexedTasks() {
        return jdbc.sql("SELECT task_id, revision, scheduled_at, snapshot FROM message_task")
                .query((rs, i) -> new IndexedTask(rs.getString(1), rs.getLong(2),
                        rs.getObject(3, OffsetDateTime.class), rs.getString(4))).list();
    }

    void reconcileDueTime(IndexedTask entry) {
        Task task = read(entry.snapshot());
        if (!entry.id().equals(task.id()) || entry.revision() != task.version()) {
            throw new IllegalStateException("任务快照与索引版本不一致");
        }
        OffsetDateTime due = dueTime(task);
        if (Objects.equals(due, entry.due())) return;
        jdbc.sql("UPDATE message_task SET scheduled_at = ? WHERE task_id = ? AND revision = ?")
                .params(due, entry.id(), entry.revision()).update();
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

    private Task read(String value) {
        try {
            return json.readValue(value, Task.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法读取任务快照", e);
        }
    }
}
