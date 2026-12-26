package io.relaydesk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Task;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** A single row is the consistency boundary for a task, its receipts and its history. */
@Repository
class TaskStore {
    record Saved(Task task, boolean created) {}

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
        return jdbc.sql("""
                SELECT task_id FROM message_task WHERE scheduled_at <= ?
                ORDER BY scheduled_at, seq LIMIT 100
                """).param(now.atOffset(ZoneOffset.UTC)).query(String.class).list();
    }

    private static OffsetDateTime dueTime(Task task) {
        return task.scheduledAt() == null ? null : task.scheduledAt().atOffset(ZoneOffset.UTC);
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
