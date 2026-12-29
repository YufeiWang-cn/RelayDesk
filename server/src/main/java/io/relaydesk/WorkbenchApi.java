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
import java.util.stream.Collectors;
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
    // Keep incomplete indexes out of both the page and its counters until repair. A healthy page never
    // needs to decode a snapshot, and a missing timer cannot fail conversion of its neighbours.
    private static final String VISIBLE = """
            summary_issue IS NULL AND summary_stage IN (%s) AND summary_channel IN (%s)
            AND revision > 0 AND TRIM(summary_title) <> '' AND summary_created IS NOT NULL AND summary_size > 0
            AND (retry_origin IS NULL OR (retry_origin <> task_id AND TRIM(retry_origin) <> '' AND revision_origin IS NULL))
            AND (revision_origin IS NULL OR (revision_origin <> task_id AND TRIM(revision_origin) <> ''))
            AND (summary_stage <> 'SCHEDULED' OR scheduled_at IS NOT NULL)
            """.formatted(enumValues(Status.values()), enumValues(Channel.values()));

    private static String enumValues(Enum<?>[] values) {
        return Arrays.stream(values).map(value -> "'" + value.name() + "'").collect(Collectors.joining(","));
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
        return fresh(store.family(id));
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
        if (keyword != null && !keyword.isBlank()) {
            where += " AND LOCATE(?, LOWER(summary_title || ' ' || task_id)) > 0";
            args.add(keyword.strip().toLowerCase(Locale.ROOT));
        }
        // Capture before the first read so a concurrent commit can only cause an extra refresh.
        String token = store.changeToken();
        String reportToken = store.reportToken();
        int[] counts = jdbc.sql("""
                SELECT COUNT(CASE WHEN ready THEN 1 END), COUNT(summary_issue),
                    COUNT(CASE WHEN ready AND summary_stage IN ('PENDING','REVIEW') THEN 1 END),
                    COUNT(CASE WHEN ready AND summary_stage = 'APPROVED' THEN 1 END),
                    COUNT(CASE WHEN ready AND summary_stage = 'COMPLETED' THEN 1 END),
                    COUNT(CASE WHEN ready IS NOT TRUE AND summary_issue IS NULL THEN 1 END)
                FROM (SELECT summary_stage, summary_issue, %s AS ready FROM message_task) summaries
                """.formatted(VISIBLE)).query((rs, i) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                        rs.getInt(5), rs.getInt(6)}).single();
        int total = args.isEmpty() && stage == null ? counts[0]
                : jdbc.sql("SELECT COUNT(*) FROM message_task" + where).params(args).query(Integer.class).single();
        page = Math.min(page, Math.max(1, (total - 1) / size + 1));
        args.add(size);
        args.add((page - 1) * size);
        var rows = jdbc.sql("""
                SELECT task_id, revision, summary_title, summary_channel, summary_stage,
                    summary_created, scheduled_at, summary_size, retry_origin, revision_origin FROM message_task
                """ + where + " ORDER BY seq DESC LIMIT ? OFFSET ?").params(args).query((rs, i) -> {
            Status status = Status.valueOf(rs.getString(5));
            return new Summary(rs.getString(1), rs.getLong(2), rs.getString(3), Channel.valueOf(rs.getString(4)),
                    status, rs.getObject(6, OffsetDateTime.class).toInstant(),
                    status == Status.SCHEDULED ? rs.getObject(7, OffsetDateTime.class).toInstant() : null,
                    rs.getInt(8), rs.getString(9), rs.getString(10));
        }).list();
        return fresh(new Page(rows, page, total, counts[0], counts[2], counts[3], counts[4], counts[1], counts[5],
                token, reportToken));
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
