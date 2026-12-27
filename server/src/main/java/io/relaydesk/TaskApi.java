package io.relaydesk;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import io.relaydesk.domain.Action;
import io.relaydesk.domain.Actor;
import io.relaydesk.domain.Task;
import io.relaydesk.domain.Template;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class TaskApi {
    // Omit absent variables from the stored request so pre-upgrade idempotency keys still match.
    record CreateTask(String title, String templateId, List<String> recipients,
                      @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> variables) {}
    record EditTask(String title, String templateId, List<String> recipients, Long version,
                    Map<String, Object> variables) {}
    record ChangeTask(Action action, Long version, JsonNode note) {
        String noteText() {
            if (note == null || note.isNull()) return null;
            if (!note.isTextual()) throw new IllegalArgumentException("操作意见必须是字符串");
            return note.textValue();
        }
    }
    record SourceVersion(Long version) {}
    record Reapply(Long version, Integer generation) {}
    private record AttemptRequest(String previousAttemptId, long version, int generation) {}
    record ScheduleTask(Long version, String scheduledAt) {}

    private static final String RETRY = "retry:";
    private static final String REVISION = "revision:";
    private static final Pattern KEY = Pattern.compile("[a-zA-Z0-9._-]{1,80}");
    private static final Instant SCHEDULE_LIMIT = Instant.parse("+10000-01-01T00:00:00Z");
    private final TaskStore store;
    private final Clock clock;

    TaskApi(TaskStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    @GetMapping("/templates")
    List<Template> templates() {
        return TemplateCatalog.ALL;
    }

    @GetMapping("/tasks")
    ResponseEntity<List<Task>> tasks(@RequestParam MultiValueMap<String, String> params,
                                     @RequestHeader HttpHeaders headers) {
        var size = headers.get("X-Relay-Page-Size");
        if (size != null && params.containsKey("limit")) {
            throw new IllegalArgumentException("请只指定一次分页大小");
        }
        Long limit = pageNumber(size == null ? params.get("limit") : size);
        Long before = pageNumber(params.get("before"));
        if (limit == null && before != null) throw new IllegalArgumentException("使用游标时请指定分页大小");
        if (limit != null && limit > TaskStore.BATCH_SIZE) throw new IllegalArgumentException("每页最多 100 条任务");
        var result = limit == null ? store.listing() : store.page(limit.intValue(), before);
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("X-Relay-Isolated-Count", Integer.toString(result.isolatedCount()));
        if (result.nextBefore() != null) response.header("X-Relay-Next-Before", result.nextBefore().toString());
        return response.body(result.tasks());
    }

    private static Long pageNumber(List<String> values) {
        if (values == null) return null;
        if (values.size() != 1 || !values.get(0).matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("分页参数必须是单个正整数");
        }
        try {
            return Long.parseLong(values.get(0));
        } catch (NumberFormatException overflow) {
            throw new IllegalArgumentException("分页参数超出范围");
        }
    }

    @GetMapping("/task-diagnostics")
    ResponseEntity<SnapshotIsolation.Report> diagnostics() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(store.diagnostics());
    }

    @GetMapping("/tasks/{id}")
    Task task(@PathVariable String id) {
        return store.checked(id);
    }

    @PostMapping("/tasks")
    ResponseEntity<Task> create(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                @RequestBody CreateTask request, @RequestHeader HttpHeaders headers) {
        Actor actor = DemoIdentity.read(headers);
        Actor.requireAuthor(actor);
        if (key == null || !KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("请提供有效的 Idempotency-Key 请求标识");
        }
        String body = store.write(request);
        TaskStore.Saved result = store.replay(key, body).orElseGet(() -> {
            Template template = TemplateCatalog.require(request.templateId());
            Task task = Task.create(UUID.randomUUID().toString(), request.title(), template,
                    request.recipients(), clock.instant(), actor, request.variables());
            return store.insert(key, body, task);
        });
        // Check both ordinary replays and concurrent inserts, without changing historical request keys.
        if (result.task().owner() != actor) {
            throw new IllegalStateException("请求标识已由其他创建人使用");
        }
        return saved(result);
    }

    @PostMapping("/tasks/{id}/edit")
    Task edit(@PathVariable String id, @RequestBody EditTask request, @RequestHeader HttpHeaders headers) {
        Actor actor = DemoIdentity.read(headers);
        requireVersion(request.version());
        Task current = store.checked(id);
        // A saved draft can outlive its entry in the template catalog.
        Template template = current.templateId().equals(request.templateId()) && request.variables() == null
                ? new Template(current.templateId(), current.templateId(), current.channel(), current.content())
                : TemplateCatalog.require(request.templateId());
        Task next = current.edit(request.version(), request.title(), template, request.recipients(),
                clock.instant(), actor, request.variables());
        return next == current ? current : store.replace(next, request.version());
    }

    @PostMapping("/tasks/{id}/retry-draft")
    ResponseEntity<Task> retryDraft(@PathVariable String id, @RequestBody SourceVersion request,
                                    @RequestHeader HttpHeaders headers) {
        Actor actor = DemoIdentity.read(headers);
        return derive(id, request, RETRY, actor, source -> {
            requireEventConfirmation(source, headers);
            return source.retryDraft(UUID.randomUUID().toString(), request.version(), clock.instant(), actor);
        });
    }

    @PostMapping("/tasks/{id}/revision")
    ResponseEntity<Task> revise(@PathVariable String id, @RequestBody SourceVersion request,
                                @RequestHeader HttpHeaders headers) {
        Actor actor = DemoIdentity.read(headers);
        return derive(id, request, REVISION, actor, source ->
                source.revise(UUID.randomUUID().toString(), request.version(), clock.instant(), actor));
    }

    @PostMapping("/tasks/{id}/reapply")
    ResponseEntity<Task> reapply(@PathVariable String id, @RequestBody Reapply request,
                                 @RequestHeader HttpHeaders headers) {
        Actor actor = DemoIdentity.read(headers);
        requireVersion(request.version());
        if (request.generation() == null || request.generation() < 1) {
            throw new IllegalArgumentException("请提供上次申请的正整数代次");
        }
        Task previous = store.checked(id);
        previous.requireOwner(actor);
        if (previous.generation() == 0) throw new IllegalStateException("普通任务不能重新申请");

        // The predecessor and origin are both terminal. A unique key arbitrates concurrent inserts.
        boolean retry = previous.sourceTaskId() != null;
        String originId = retry ? previous.sourceTaskId() : previous.revisionOf();
        String key = (retry ? RETRY : REVISION) + originId + ":" + (previous.generation() + 1L);
        String body = store.write(new AttemptRequest(previous.id(), request.version(), request.generation()));
        // An acknowledged attempt stays replayable even after further generations or date expiry.
        return saved(store.replay(key, body).orElseGet(() -> {
            if (retry) requireEventConfirmation(previous, headers);
            Task next = previous.reapply(UUID.randomUUID().toString(), store.checked(originId),
                    request.version(), request.generation(), clock.instant(), actor);
            return store.insert(key, body, next);
        }));
    }

    private ResponseEntity<Task> derive(String id, SourceVersion request, String prefix, Actor actor,
                                        Function<Task, Task> create) {
        requireVersion(request.version());
        Task source = store.checked(id);
        source.requireOwner(actor);
        // HTTP request keys cannot contain a colon. Preserve the existing retry namespace.
        String key = prefix + source.id();
        String body = store.write(request);
        return saved(store.replay(key, body).orElseGet(() -> store.insert(key, body, create.apply(source))));
    }

    private static ResponseEntity<Task> saved(TaskStore.Saved result) {
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.task());
    }

    @PostMapping("/tasks/{id}/schedule")
    Task schedule(@PathVariable String id, @RequestBody ScheduleTask request, @RequestHeader HttpHeaders headers) {
        Actor actor = DemoIdentity.read(headers);
        requireVersion(request.version());
        Instant due;
        try {
            if (request.scheduledAt() == null) throw new IllegalArgumentException("请选择发送时间");
            due = OffsetDateTime.parse(request.scheduledAt()).toInstant();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("请提供包含时区偏移的 ISO 8601 时间");
        }
        if (!due.isBefore(SCHEDULE_LIMIT)) {
            throw new IllegalArgumentException("计划发送时间的 UTC 年份不能超过 9999");
        }
        Task current = store.checked(id);
        Task scheduled = current.schedule(request.version(), due, clock.instant(), actor);
        if (current.sourceTaskId() != null) requireEventConfirmation(current, headers);
        return store.replace(scheduled, request.version());
    }

    @PostMapping("/tasks/{id}/actions")
    Task act(@PathVariable String id, @RequestBody ChangeTask request, @RequestHeader HttpHeaders headers) {
        Actor actor = DemoIdentity.read(headers);
        requireVersion(request.version());
        Task current = store.checked(id);
        Task next = current.apply(request.action(), request.version(), request.noteText(), clock.instant(), actor);
        if (current.sourceTaskId() != null && request.action() == Action.DISPATCH) {
            requireEventConfirmation(current, headers);
        }
        return store.replace(next, request.version());
    }

    // Historical event messages contain no date. Never invent a deadline or rewrite their content.
    private static void requireEventConfirmation(Task task, HttpHeaders headers) {
        if ("event".equals(task.templateId()) && task.templateVersion() == 1
                && !task.variables().containsKey(Template.EVENT_DATE.key())
                && !List.of("true").equals(headers.get("X-Relay-Event-Confirmed"))) {
            throw new IllegalStateException("旧版活动正文没有活动日期，请先人工核对活动仍有效");
        }
    }

    private static void requireVersion(Long version) {
        if (version == null || version < 1) {
            throw new IllegalArgumentException("请提供正确的任务版本");
        }
    }
}
