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
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

/** Lists read indexed metadata only. Full snapshots stay behind the detail and reporting endpoints. */
@RestController
@RequestMapping("/api")
class WorkbenchApi {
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

    WorkbenchApi(TaskStore store, JdbcClient jdbc, Clock clock) {
        this.store = store;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    private static <T> ResponseEntity<T> fresh(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @GetMapping("/task-changes")
    ResponseEntity<Map<String, String>> changes() {
        return fresh(Map.of("token", store.changeToken()));
    }

    @GetMapping("/tasks/{id}/family")
    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    ResponseEntity<List<Task>> family(@PathVariable String id) {
        String before = store.changeToken();
        var tasks = store.family(id);
        // The list marker precedes the read. The report marker signals that older totals may be stale.
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("X-Relay-List-Token", before)
                .header("X-Relay-Report-Token", store.reportToken())
                .body(tasks);
    }

    record FamilyVersion(String id, long version) {}

    // Compare the entire family independently of pagination without transferring message bodies again.
    @GetMapping("/tasks/{id}/family-versions")
    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    ResponseEntity<List<FamilyVersion>> familyVersions(@PathVariable String id) {
        String parent = jdbc.sql("""
                SELECT COALESCE(retry_origin, revision_origin, task_id) FROM message_task
                WHERE task_id = ? AND summary_issue IS NULL
                """).param(id).query(String.class).optional().orElse(null);
        if (parent == null) return fresh(List.of());
        return fresh(jdbc.sql("SELECT task_id, revision FROM message_task WHERE summary_issue IS NULL AND "
                + TaskFamily.MATCH).param("id", id).param("parent", parent)
                .query((rs, i) -> new FamilyVersion(rs.getString(1), rs.getLong(2))).list());
    }

    @GetMapping(value = "/tasks", headers = "X-Relay-View=summary")
    @Transactional(readOnly = true, isolation = Isolation.SERIALIZABLE)
    ResponseEntity<Page> page(@RequestParam MultiValueMap<String, String> params) {
        for (var entry : params.entrySet()) {
            if (!List.of("page", "size", "stage", "channel", "q").contains(entry.getKey()) || entry.getValue().size() != 1)
                throw new IllegalArgumentException("未知或重复的列表参数");
        }
        int page = number(params.getFirst("page"), 1, Integer.MAX_VALUE);
        int size = number(params.getFirst("size"), 8, 100);
        String stage = params.getFirst("stage");
        String channel = params.getFirst("channel");
        String keyword = params.getFirst("q");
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
        if (total == 0) return fresh(new Page(List.of(), 1, 0, counts.all(), counts.audit(), counts.approved(),
                counts.completed(), counts.isolated(), counts.pending(), token, reportToken));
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
        return fresh(new Page(rows, page, total, counts.all(), counts.audit(), counts.approved(), counts.completed(),
                counts.isolated(), counts.pending(), token, reportToken));
    }

    private static int number(String value, int fallback, int max) {
        if (value == null) return fallback;
        try {
            if (value.matches("[1-9][0-9]{0,9}") && Integer.parseInt(value) <= max) return Integer.parseInt(value);
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException("请检查页码和每页条数");
    }

    @GetMapping("/delivery-report")
    ResponseEntity<DeliveryReport.Result> report(@RequestParam(required = false) Channel channel) {
        // Never attach a newer revision than the rows the reader could have observed.
        String before = store.reportToken();
        var report = new DeliveryReport(channel, clock.instant());
        int isolated = store.forReport(report::add);
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        if (before.equals(store.reportToken())) response.header("X-Relay-Report-Token", before);
        return response.body(report.finish(isolated));
    }
}
