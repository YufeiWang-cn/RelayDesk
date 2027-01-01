package io.relaydesk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Action;
import io.relaydesk.domain.Status;
import io.relaydesk.domain.Task;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Source membership is independent of the workbench projection and includes isolated successors. */
final class RetryHistory {
    static final String PREFIX = "retry:";

    record Peer(String id, long revision, String snapshot, boolean unavailable) {
        static Peer read(ResultSet row) throws SQLException {
            return new Peer(row.getString(1), row.getLong(2), row.getString(3),
                    row.getString(4) != null || row.getString(5) != null);
        }
    }

    private record Legacy(long seq, String key, String snapshot, String sentFor, String hint) {}
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    RetryHistory(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    // Visit legacy rows before checking any timers. Even an unreadable or version-mismatched
    // successor must block its predecessors, so use the reserved request key before the payload.
    void restoreReferences() {
        long after = 0;
        while (true) {
            var rows = jdbc.sql("""
                    SELECT seq, request_key, snapshot, retry_sent_for, retry_origin FROM message_task
                    WHERE retry_ref IS NULL AND seq > ? ORDER BY retry_ref, seq LIMIT ?
                    """).params(after, TaskStore.BATCH_SIZE).query((rs, i) -> new Legacy(rs.getLong(1),
                    rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5))).list();
            if (rows.isEmpty()) return;
            for (var row : rows) {
                jdbc.sql("UPDATE message_task SET retry_ref=? WHERE seq=? AND retry_ref IS NULL")
                        .params(reference(row), row.seq()).update();
                after = row.seq();
            }
        }
    }

    private String reference(Legacy row) {
        if (row.key().startsWith(PREFIX)) {
            String source = row.key().substring(PREFIX.length()).split(":", 2)[0];
            if (!source.isBlank() && source.length() <= 40) return source;
        }
        if (row.sentFor() != null) return row.sentFor();
        try {
            var data = json.readTree(row.snapshot());
            String source = data.path("sourceTaskId").textValue();
            if (source != null && !source.isBlank() && source.length() <= 40) return source;
            if (data.isObject() && source == null) return "";
        } catch (JsonProcessingException ignored) {
            // The ordinary recovery pass will diagnose the damaged snapshot.
        }
        return Objects.toString(row.hint(), "");
    }

    List<Peer> peers(String source, String exclude) {
        return jdbc.sql("""
                SELECT task_id, revision, snapshot, summary_issue, retry_sent_for FROM message_task
                WHERE retry_ref = ? AND task_id <> ?
                """).params(source, exclude).query((rs, i) -> Peer.read(rs)).list();
    }

    boolean alreadyClaimed(String source) {
        return jdbc.sql("SELECT task_id FROM message_task WHERE retry_sent_for=?")
                .param(source).query(String.class).optional().isPresent();
    }

    // A conflicting receipt can name a different original in its payload. The ordinary
    // peer lookup protects the registered original only. Check both before a new write.
    boolean disputed(String source) {
        return jdbc.sql("""
                SELECT retry_ref, retry_sent_for, snapshot FROM message_task
                WHERE summary_issue = 'RETRY_HISTORY_CONFLICT'
                """).query(rs -> {
            while (rs.next()) {
                if (conflictingSources(rs.getString(1), rs.getString(2), rs.getString(3))
                        .contains(source)) return true;
            }
            return false;
        });
    }

    List<String> relatedIds(TaskStore.IndexedTask row) {
        var ids = conflictingSources(row.retryRef(), row.sentFor(), row.snapshot());
        if (ids.isEmpty()) return List.of();
        // Diagnostics may expose existing database keys only, never raw values from a damaged row.
        return jdbc.sql("SELECT task_id FROM message_task WHERE task_id IN (:ids) ORDER BY seq")
                .param("ids", ids).query(String.class).list();
    }

    private List<String> conflictingSources(String ref, String sentFor, String snapshot) {
        var ids = new LinkedHashSet<String>();
        if (ref != null && !ref.isBlank()) ids.add(ref);
        if (sentFor != null) ids.add(sentFor);
        try {
            var source = json.readTree(snapshot).path("sourceTaskId").textValue();
            if (source != null && !source.isBlank() && source.length() <= 40) ids.add(source);
        } catch (JsonProcessingException ignored) {
            // A damaged record can still carry independent application and delivery references.
        }
        return ids.size() > 1 ? List.copyOf(ids) : List.of();
    }

    // Only decoded, immutable originals and unsent predecessors are reused. The caller still checks current
    // membership, quarantine, claims and source on every read. A restore may reuse a revision, so
    // compare the entire snapshot. Bound both entry count and retained input, including large imports.
    private record Decoded(String snapshot, Task task) {}
    private final LinkedHashMap<String, Decoded> decoded = new LinkedHashMap<>(16, 0.75f, true);
    private int retained;

    synchronized Task find(String id, long revision, String snapshot) {
        Decoded entry = decoded.get(id);
        return entry != null && entry.task().version() == revision && entry.snapshot().equals(snapshot)
                ? entry.task() : null;
    }

    synchronized void remember(String snapshot, Task task) {
        if (task.sourceTaskId() == null ? task.status() != Status.COMPLETED : !canPrecede(task)) return;
        var old = decoded.put(task.id(), new Decoded(snapshot, task));
        retained += snapshot.length() - (old == null ? 0 : old.snapshot().length());
        var entries = decoded.values().iterator();
        while (decoded.size() > 1024 || retained > 4_000_000) {
            retained -= entries.next().snapshot().length();
            entries.remove();
        }
    }

    static boolean canPrecede(Task task) {
        return (task.status() == Status.REJECTED || task.status() == Status.CANCELLED)
                && task.events().stream().noneMatch(event -> event.action() == Action.DISPATCH);
    }
}
