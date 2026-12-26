package io.relaydesk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Task;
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
                    INSERT INTO message_task (task_id, request_key, request_body, revision, snapshot)
                    VALUES (?, ?, ?, ?, ?)
                    """).params(task.id(), key, body, task.version(), write(task)).update();
            return new Saved(task, true);
        } catch (DuplicateKeyException duplicate) {
            // A concurrent request can win the insert after our optimistic lookup.
            return replay(key, body).orElseThrow(() -> duplicate);
        }
    }

    Task replace(Task task, long expectedVersion) {
        int changed = jdbc.sql("""
                UPDATE message_task SET revision = ?, snapshot = ?
                WHERE task_id = ? AND revision = ?
                """).params(task.version(), write(task), task.id(), expectedVersion).update();
        if (changed != 1) {
            throw new IllegalStateException("任务已被更新，请刷新后重试");
        }
        return task;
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
