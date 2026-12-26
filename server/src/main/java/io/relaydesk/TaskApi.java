package io.relaydesk;

import io.relaydesk.domain.Action;
import io.relaydesk.domain.Task;
import io.relaydesk.domain.Template;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class TaskApi {
    record CreateTask(String title, String templateId, List<String> recipients) {}
    record EditTask(String title, String templateId, List<String> recipients, Long version) {}
    record ChangeTask(Action action, Long version, String note) {}
    record SourceVersion(Long version) {}

    private static final Pattern KEY = Pattern.compile("[a-zA-Z0-9._-]{1,80}");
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
                                @RequestBody CreateTask request) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("请提供有效的 Idempotency-Key 请求标识");
        }
        String body = store.write(request);
        TaskStore.Saved result = store.replay(key, body).orElseGet(() -> {
            Template template = TemplateCatalog.require(request.templateId());
            Task task = Task.create(UUID.randomUUID().toString(), request.title(), template,
                    request.recipients(), clock.instant());
            return store.insert(key, body, task);
        });
        return saved(result);
    }

    @PostMapping("/tasks/{id}/edit")
    Task edit(@PathVariable String id, @RequestBody EditTask request) {
        requireVersion(request.version());
        Task current = store.get(id);
        // A saved draft can outlive its entry in the template catalog.
        Template template = current.templateId().equals(request.templateId())
                ? new Template(current.templateId(), current.templateId(), current.channel(), current.content())
                : TemplateCatalog.require(request.templateId());
        Task next = current.edit(request.version(), request.title(), template, request.recipients(), clock.instant());
        return next == current ? current : store.replace(next, request.version());
    }

    @PostMapping("/tasks/{id}/retry-draft")
    ResponseEntity<Task> retryDraft(@PathVariable String id, @RequestBody SourceVersion request) {
        return derive(id, request, "retry:", source ->
                source.retryDraft(UUID.randomUUID().toString(), request.version(), clock.instant()));
    }

    @PostMapping("/tasks/{id}/revision")
    ResponseEntity<Task> revise(@PathVariable String id, @RequestBody SourceVersion request) {
        return derive(id, request, "revision:", source ->
                source.revise(UUID.randomUUID().toString(), request.version(), clock.instant()));
    }

    private ResponseEntity<Task> derive(String id, SourceVersion request, String prefix, Function<Task, Task> create) {
        requireVersion(request.version());
        Task source = store.get(id);
        // HTTP request keys cannot contain a colon. Preserve the existing retry namespace.
        String key = prefix + source.id();
        String body = store.write(request);
        return saved(store.replay(key, body).orElseGet(() -> store.insert(key, body, create.apply(source))));
    }

    private static ResponseEntity<Task> saved(TaskStore.Saved result) {
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.task());
    }

    @PostMapping("/tasks/{id}/actions")
    Task act(@PathVariable String id, @RequestBody ChangeTask request) {
        requireVersion(request.version());
        Task next = store.get(id).apply(request.action(), request.version(), request.note(), clock.instant());
        return store.replace(next, request.version());
    }

    private static void requireVersion(Long version) {
        if (version == null || version < 1) {
            throw new IllegalArgumentException("请提供正确的任务版本");
        }
    }
}
