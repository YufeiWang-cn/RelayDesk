package io.relaydesk;

import io.relaydesk.domain.RecipientGroup;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class GroupStore {
    record Saved(RecipientGroup group, boolean created) {}
    record Listing(List<RecipientGroup> groups, int isolatedCount) {}
    private record StoredGroup(RecipientGroup group) {
        RecipientGroup required() {
            if (group == null) throw new IllegalStateException("分组数据异常，已隔离。请核对本地数据后刷新");
            return group;
        }
    }

    // Only demo-NNN identifiers are valid. No member can contain a delimiter.
    private static final String SELECT = "SELECT group_id, group_name, members, revision FROM recipient_group";
    private static final RowMapper<StoredGroup> ROW = (rs, i) -> {
        try {
            return new StoredGroup(new RecipientGroup(rs.getString("group_id"), rs.getString("group_name"),
                    List.of(rs.getString("members").split(",", -1)), rs.getLong("revision")));
        } catch (IllegalArgumentException invalid) {
            // A malformed stored row must not make unrelated groups look like invalid user input.
            return new StoredGroup(null);
        }
    };
    private final JdbcClient jdbc;

    GroupStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Listing listing() {
        return jdbc.sql(SELECT + " ORDER BY seq DESC").query(rs -> {
            var groups = new ArrayList<RecipientGroup>();
            int isolated = 0;
            while (rs.next()) {
                var stored = ROW.mapRow(rs, groups.size() + isolated);
                if (stored.group() == null) isolated++;
                else groups.add(stored.group());
            }
            return new Listing(List.copyOf(groups), isolated);
        });
    }

    RecipientGroup get(String id) {
        return jdbc.sql(SELECT + " WHERE group_id = ?").param(id).query(ROW).optional()
                .orElseThrow(() -> new NoSuchElementException("分组不存在，请刷新后核对")).required();
    }

    Saved create(RecipientGroup group) {
        try {
            jdbc.sql("""
                    INSERT INTO recipient_group (group_id, group_name, members, revision)
                    VALUES (?, ?, ?, ?)
                    """).params(group.id(), group.name(), String.join(",", group.recipients()), group.version())
                    .update();
            return new Saved(group, true);
        } catch (DuplicateKeyException duplicate) {
            RecipientGroup existing = jdbc.sql(SELECT + " WHERE group_name = ?")
                    .param(group.name()).query(ROW).optional()
                    .orElseThrow(() -> new IllegalStateException("分组已变化，请刷新后核对")).required();
            if (!existing.recipients().equals(group.recipients())) {
                throw new IllegalStateException("同名分组的名单不同，请更换名称或确认更新");
            }
            return new Saved(existing, false);
        }
    }

    RecipientGroup update(String id, long version, List<String> members) {
        RecipientGroup current = get(id);
        RecipientGroup next = current.replaceMembers(version, members);
        if (next != current) {
            requireChange(jdbc.sql("""
                    UPDATE recipient_group SET members = ?, revision = ?
                    WHERE group_id = ? AND revision = ?
                    """).params(String.join(",", next.recipients()), next.version(), id, version).update());
        }
        return next;
    }

    RecipientGroup delete(String id, long version) {
        RecipientGroup current = get(id);
        current.requireVersion(version);
        requireChange(jdbc.sql("DELETE FROM recipient_group WHERE group_id = ? AND revision = ?")
                .params(id, version).update());
        return current;
    }

    private static void requireChange(int changed) {
        if (changed != 1) throw new IllegalStateException("分组已变化，请刷新后核对");
    }
}
