package io.relaydesk;

import io.relaydesk.domain.Channel;
import io.relaydesk.domain.Status;
import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Keep SQL, page counts and their read transactions independent of the HTTP adapter. */
@Service
class WorkbenchQueries {
    record FamilyVersion(String id, long version) {}
    record Family(List<Task> tasks, String listToken, String reportToken) {}
    record Report(DeliveryReport.Result result, String token) {}
    record Summary(String id, long version, String title, Channel channel, Status status, Instant createdAt,
                   Instant scheduledAt, int recipientCount, String sourceTaskId, String revisionOf) {}
    record Page(List<Summary> rows, int page, int total, int all, int audit, int approved, int completed,
                int isolated, int pending, String token, String reportToken) {}

    private static final List<String> STAGES = enumNames(Status.values());
    private static final List<String> CHANNELS = enumNames(Channel.values());
    // Keep the enum check separate from structural validity so H2 can seek in task_state_seq.
    private static final String VISIBLE = """
            summary_state = 'INDEXED' AND (summary_stage IN ('%s') AND summary_channel IN ('%s')) IS TRUE
            """.formatted(String.join("','", STAGES), String.join("','", CHANNELS));

    private static List<String> enumNames(Enum<?>[] values) {
        return Arrays.stream(values).map(Enum::name).toList();
    }

    private record Counts(int all, int audit, int approved, int completed, int isolated, int pending, int matching) {}

    // Aggregate the covering index once per read. Only keyword searches need a separate count of titles.
    private Counts counts(String stage, String channel) {
        return jdbc.sql("""
                SELECT summary_state, summary_stage, summary_channel, COUNT(*) FROM message_task
                GROUP BY summary_state, summary_stage, summary_channel
                """).query(rs -> {
            int all = 0, audit = 0, approved = 0, completed = 0, isolated = 0, pending = 0, matching = 0;
            while (rs.next()) {
                String state = rs.getString(1), status = rs.getString(2), medium = rs.getString(3);
                int n = rs.getInt(4);
                if ("ISOLATED".equals(state)) {
                    isolated += n;
                } else if (!"INDEXED".equals(state) || !STAGES.contains(status) || !CHANNELS.contains(medium)) {
                    pending += n;
                } else {
                    all += n;
                    boolean inReview = "PENDING".equals(status) || "REVIEW".equals(status);
                    if (inReview) audit += n;
                    if ("APPROVED".equals(status)) approved += n;
                    if ("COMPLETED".equals(status)) completed += n;
                    if ((stage == null || stage.equals(status) || ("AUDIT".equals(stage) && inReview))
                            && (channel == null || channel.equals(medium))) matching += n;
                }
            }
            return new Counts(all, audit, approved, completed, isolated, pending, matching);
        });
    }

    private final TaskStore store;
    private final JdbcClient jdbc;
    private final Clock clock;

    WorkbenchQueries(TaskStore store, JdbcClient jdbc, Clock clock) {
        this.store = store;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    String changeToken() {
        return store.changeToken();
    }

    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    Family family(String id) {
        String before = store.changeToken();
        var tasks = store.family(id);
        return new Family(tasks, before, store.reportToken());
    }

    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    List<FamilyVersion> familyVersions(String id) {
        String parent = jdbc.sql("""
                SELECT COALESCE(retry_origin, revision_origin, task_id) FROM message_task
                WHERE task_id = ? AND summary_issue IS NULL
                """).param(id).query(String.class).optional().orElse(null);
        if (parent == null) return List.of();
        return jdbc.sql("SELECT task_id, revision FROM message_task WHERE summary_issue IS NULL AND "
                + TaskFamily.MATCH).param("id", id).param("parent", parent)
                .query((rs, i) -> new FamilyVersion(rs.getString(1), rs.getLong(2))).list();
    }

    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    Page page(int page, int size, String stage, String channel, String keyword) {
        String where = " WHERE " + VISIBLE;
        var args = new ArrayList<Object>();
        if ("AUDIT".equals(stage)) where += " AND summary_stage IN ('PENDING','REVIEW')";
        else if (stage != null) {
            where += " AND summary_stage = ?";
            args.add(Status.valueOf(stage).name());
        }
        if (channel != null) {
            where += " AND summary_channel = ?";
            args.add(Channel.valueOf(channel).name());
        }
        boolean searching = keyword != null && !keyword.isBlank();
        if (searching) {
            where += " AND LOCATE(?, LOWER(summary_title || ' ' || task_id)) > 0";
            args.add(keyword.strip().toLowerCase(Locale.ROOT));
        }
        // Capture before the first read so a concurrent commit can only cause an extra refresh.
        String token = store.changeToken();
        String reportToken = store.reportToken();
        Counts counts = counts(stage, channel);
        int total = searching && counts.matching() > 0 ? jdbc.sql("SELECT COUNT(*) FROM message_task" + where).params(args)
                .query(Integer.class).single() : counts.matching();
        if (total == 0) return new Page(List.of(), 1, 0, counts.all(), counts.audit(), counts.approved(),
                counts.completed(), counts.isolated(), counts.pending(), token, reportToken);
        page = Math.min(page, (total - 1) / size + 1);
        args.add(size);
        args.add((page - 1) * size);
        // AUDIT spans two stages. Prefer sorting that subset if it has fewer rows than an
        // ordered scan of the visible index is expected to visit up to this page.
        boolean byStage = stage != null && !"AUDIT".equals(stage);
        long through = Math.min(total, (long) page * size);
        boolean sparseAudit = "AUDIT".equals(stage) && (long) counts.audit() * total < through * counts.all();
        String index = byStage || sparseAudit ? "task_stage_seq" : "task_state_seq";
        // Include only a constant leading key in the sort. PENDING and REVIEW must interleave by seq.
        String order = byStage ? "summary_stage DESC, seq DESC" : "summary_state DESC, seq DESC";
        var rows = jdbc.sql("""
                SELECT task_id, revision, summary_title, summary_channel, summary_stage,
                    summary_created, scheduled_at, summary_size, retry_origin, revision_origin FROM message_task USE INDEX (%s)
                """.formatted(index) + where + " ORDER BY " + order + " LIMIT ? OFFSET ?").params(args).query((rs, i) -> {
            Status status = Status.valueOf(rs.getString(5));
            return new Summary(rs.getString(1), rs.getLong(2), rs.getString(3), Channel.valueOf(rs.getString(4)),
                    status, rs.getObject(6, OffsetDateTime.class).toInstant(),
                    status == Status.SCHEDULED ? rs.getObject(7, OffsetDateTime.class).toInstant() : null,
                    rs.getInt(8), rs.getString(9), rs.getString(10));
        }).list();
        return new Page(rows, page, total, counts.all(), counts.audit(), counts.approved(), counts.completed(),
                counts.isolated(), counts.pending(), token, reportToken);
    }

    Report report(Channel channel) {
        // Never attach a newer revision than the rows the reader could have observed.
        String before = store.reportToken();
        var report = new DeliveryReport(channel, clock.instant());
        int isolated = store.forReport(report::add);
        return new Report(report.finish(isolated), before.equals(store.reportToken()) ? before : null);
    }
}
