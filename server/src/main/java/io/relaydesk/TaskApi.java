package io.relaydesk;

import io.relaydesk.domain.Action;
import io.relaydesk.domain.Task;
import io.relaydesk.domain.Template;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class TaskApi {
    record CreateTask(String title, String templateId, List<String> recipients) {}
    record ChangeTask(Action action, Long version, String note) {}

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
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.task());
    }

    @PostMapping("/tasks/{id}/actions")
    Task act(@PathVariable String id, @RequestBody ChangeTask request) {
        if (request.version() == null || request.version() < 1) {
            throw new IllegalArgumentException("请提供正确的任务版本");
        }
        Task next = store.get(id).apply(request.action(), request.version(), request.note(), clock.instant());
        return store.replace(next, request.version());
    }
}
