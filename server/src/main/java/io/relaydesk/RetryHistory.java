package io.relaydesk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.SnapshotIsolation.Peer;
import io.relaydesk.SnapshotIsolation.Source;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Source membership is independent of the workbench projection and includes isolated successors. */
final class RetryHistory {
    static final String PREFIX = "retry:";

    static Peer readPeer(ResultSet row) throws SQLException {
        return new Peer(row.getString(1), row.getLong(2), row.getString(3),
                row.getString(4) != null || row.getString(5) != null);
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

    Source source(String id) {
        return jdbc.sql("SELECT snapshot, revision FROM message_task WHERE task_id = ? AND summary_issue IS NULL")
                .param(id).query((rs, i) -> new Source(rs.getString(1), rs.getLong(2))).optional().orElse(null);
    }

    List<Peer> peers(String source, String exclude) {
        return jdbc.sql("""
                SELECT task_id, revision, snapshot, summary_issue, retry_sent_for FROM message_task
                WHERE retry_ref = ? AND task_id <> ?
                """).params(source, exclude).query((rs, i) -> readPeer(rs)).list();
    }

    boolean alreadyClaimed(String source) {
        return jdbc.sql("SELECT task_id FROM message_task WHERE retry_sent_for=?")
                .param(source).query(String.class).optional().isPresent();
    }

    // A conflicting receipt can name a different original in its payload. The ordinary
    // peer lookup protects the registered original only. Check both before a new write.
    boolean disputed(String source) {
        if (held(source)) return true;
        // Each branch seeks a single indexed origin. None reads the snapshot or scans other conflicts.
        return jdbc.sql("""
                SELECT 1 FROM message_task USE INDEX (task_retry_conflict)
                WHERE retry_conflict_source = ? AND summary_issue = 'RETRY_HISTORY_CONFLICT'
                UNION ALL SELECT 1 FROM message_task USE INDEX (task_retry_once)
                WHERE retry_sent_for = ? AND summary_issue = 'RETRY_HISTORY_CONFLICT'
                UNION ALL SELECT 1 FROM message_task USE INDEX (task_retry_ref)
                WHERE retry_ref = ? AND summary_issue = 'RETRY_HISTORY_CONFLICT'
                LIMIT 1
                """).params(source, source, source).query(Integer.class).optional().isPresent();
    }

    // Keep only IDs when a database constraint prevents publishing a conflict. Multiple
    // quarantined receipts may name the same original, so releasing one must preserve the rest.
    private record Hold(long revision, Set<String> sources) {}
    private final Map<String, Hold> unindexed = new HashMap<>();
    private final Map<String, Integer> blocked = new HashMap<>();

    private synchronized boolean held(String source) {
        return blocked.containsKey(source);
    }

    synchronized boolean pending(String id) {
        return unindexed.containsKey(id);
    }

    synchronized boolean hold(TaskStore.IndexedTask row, String source) {
        Hold incoming = new Hold(row.indexRevision(), sources(row, source));
        Hold old = unindexed.get(row.id());
        if (incoming.equals(old) || old != null && old.revision() > incoming.revision()) return false;
        release(row);
        unindexed.put(row.id(), incoming);
        incoming.sources().forEach(id -> blocked.merge(id, 1, Integer::sum));
        return true;
    }

    synchronized void release(TaskStore.IndexedTask row) {
        Hold hold = unindexed.get(row.id());
        if (hold == null || hold.revision() > row.indexRevision()) return;
        unindexed.remove(row.id());
        hold.sources().forEach(id -> blocked.computeIfPresent(id, (key, n) -> n == 1 ? null : n - 1));
    }

    private static Set<String> sources(TaskStore.IndexedTask row, String source) {
        var ids = new LinkedHashSet<String>();
        if (row.retryRef() != null && !row.retryRef().isBlank()) ids.add(row.retryRef());
        if (row.sentFor() != null) ids.add(row.sentFor());
        if (source != null) ids.add(source);
        return ids;
    }

    List<String> relatedIds(TaskStore.IndexedTask row) {
        var ids = sources(row, snapshotSource(row.snapshot()));
        if (ids.size() < 2) return List.of();
        // Diagnostics may expose existing database keys only, never raw values from a damaged row.
        return jdbc.sql("SELECT task_id FROM message_task WHERE task_id IN (:ids) ORDER BY seq")
                .param("ids", ids).query(String.class).list();
    }

    String snapshotSource(String snapshot) {
        try {
            var source = json.readTree(snapshot).path("sourceTaskId").textValue();
            return source != null && !source.isBlank() && source.length() <= 40 ? source : null;
        } catch (JsonProcessingException ignored) {
            // The application and receipt indexes still identify independently recorded origins.
            return null;
        }
    }
}
