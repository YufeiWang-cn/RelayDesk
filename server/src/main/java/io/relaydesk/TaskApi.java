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
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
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
    record ScheduleTask(Long version, String scheduledAt) {}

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
    List<Task> tasks() {
        return store.list();
    }

    @GetMapping("/tasks/{id}")
    Task task(@PathVariable String id) {
        return store.get(id);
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
        Task current = store.get(id);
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
        return derive(id, request, "retry:", actor, source ->
                source.retryDraft(UUID.randomUUID().toString(), request.version(), clock.instant(), actor));
    }

    @PostMapping("/tasks/{id}/revision")
    ResponseEntity<Task> revise(@PathVariable String id, @RequestBody SourceVersion request,
                                @RequestHeader HttpHeaders headers) {
        Actor actor = DemoIdentity.read(headers);
        return derive(id, request, "revision:", actor, source ->
                source.revise(UUID.randomUUID().toString(), request.version(), clock.instant(), actor));
    }

    private ResponseEntity<Task> derive(String id, SourceVersion request, String prefix, Actor actor,
                                        Function<Task, Task> create) {
        requireVersion(request.version());
        Task source = store.get(id);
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
        Task scheduled = store.get(id).schedule(request.version(), due, clock.instant(), actor);
        return store.replace(scheduled, request.version());
    }

    @PostMapping("/tasks/{id}/actions")
    Task act(@PathVariable String id, @RequestBody ChangeTask request, @RequestHeader HttpHeaders headers) {
        Actor actor = DemoIdentity.read(headers);
        requireVersion(request.version());
        Task next = store.get(id).apply(request.action(), request.version(), request.noteText(), clock.instant(), actor);
        return store.replace(next, request.version());
    }

    private static void requireVersion(Long version) {
        if (version == null || version < 1) {
            throw new IllegalArgumentException("请提供正确的任务版本");
        }
    }
}
