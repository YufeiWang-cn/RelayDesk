package io.relaydesk;

import com.fasterxml.jackson.databind.JsonNode;
import io.relaydesk.domain.Action;
import io.relaydesk.domain.Task;
import io.relaydesk.domain.Template;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class TaskApi {
    record ChangeTask(Action action, Long version, JsonNode note) {
        String noteText() {
            if (note == null || note.isNull()) return null;
            if (!note.isTextual()) throw new IllegalArgumentException("操作意见必须是字符串");
            return note.textValue();
        }
    }
    record ScheduleTask(Long version, String scheduledAt) {}

    private final TaskStore store;
    private final TaskCommands commands;

    TaskApi(TaskStore store, TaskCommands commands) {
        this.store = store;
        this.commands = commands;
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
                                @RequestBody TaskCommands.CreateTask request, @RequestHeader HttpHeaders headers) {
        return saved(commands.create(key, request, DemoIdentity.read(headers)));
    }

    @PostMapping("/tasks/{id}/edit")
    Task edit(@PathVariable String id, @RequestBody TaskCommands.EditTask request, @RequestHeader HttpHeaders headers) {
        return commands.edit(id, request, DemoIdentity.read(headers));
    }

    @PostMapping("/tasks/{id}/retry-draft")
    ResponseEntity<Task> retryDraft(@PathVariable String id, @RequestBody TaskCommands.SourceVersion request,
                                    @RequestHeader HttpHeaders headers) {
        return saved(commands.retryDraft(id, request, DemoIdentity.read(headers), eventConfirmed(headers)));
    }

    @PostMapping("/tasks/{id}/revision")
    ResponseEntity<Task> revise(@PathVariable String id, @RequestBody TaskCommands.SourceVersion request,
                                @RequestHeader HttpHeaders headers) {
        return saved(commands.revise(id, request, DemoIdentity.read(headers)));
    }

    @PostMapping("/tasks/{id}/reapply")
    ResponseEntity<Task> reapply(@PathVariable String id, @RequestBody TaskCommands.Reapply request,
                                 @RequestHeader HttpHeaders headers) {
        return saved(commands.reapply(id, request, DemoIdentity.read(headers), eventConfirmed(headers)));
    }

    private static ResponseEntity<Task> saved(TaskStore.Saved result) {
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.task());
    }

    @PostMapping("/tasks/{id}/schedule")
    Task schedule(@PathVariable String id, @RequestBody ScheduleTask request, @RequestHeader HttpHeaders headers) {
        var actor = DemoIdentity.read(headers);
        if (request.scheduledAt() == null) throw new IllegalArgumentException("请选择发送时间");
        try {
            var due = OffsetDateTime.parse(request.scheduledAt()).toInstant();
            return commands.schedule(id, request.version(), due, actor, eventConfirmed(headers));
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("请提供包含时区偏移的 ISO 8601 时间");
        }
    }

    @PostMapping("/tasks/{id}/actions")
    Task act(@PathVariable String id, @RequestBody ChangeTask request, @RequestHeader HttpHeaders headers) {
        return commands.act(id, request.version(), request.action(), request.noteText(),
                DemoIdentity.read(headers), eventConfirmed(headers));
    }

    private static boolean eventConfirmed(HttpHeaders headers) {
        return List.of("true").equals(headers.get("X-Relay-Event-Confirmed"));
    }
}
