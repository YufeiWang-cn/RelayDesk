package io.relaydesk;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.relaydesk.domain.Action;
import io.relaydesk.domain.Actor;
import io.relaydesk.domain.Task;
import io.relaydesk.domain.Template;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/** Coordinates writes. Each insert or revision-checked update commits its own task and receipts. */
@Service
class TaskCommands {
    // Omit absent variables from the stored request so pre-upgrade idempotency keys still match.
    record CreateTask(String title, String templateId, List<String> recipients,
                      @JsonInclude(JsonInclude.Include.NON_NULL) Map<String, Object> variables) {}
    record EditTask(String title, String templateId, List<String> recipients, Long version,
                    Map<String, Object> variables) {}
    record SourceVersion(Long version) {}
    record Reapply(Long version, Integer generation) {}
    private record AttemptRequest(String previousAttemptId, long version, int generation) {}

    private static final String RETRY = RetryHistory.PREFIX;
    private static final String REVISION = "revision:";
    private static final Pattern KEY = Pattern.compile("[a-zA-Z0-9._-]{1,80}");
    private static final Instant SCHEDULE_LIMIT = Instant.parse("+10000-01-01T00:00:00Z");
    private final TaskStore store;
    private final Clock clock;
    private final StartupReadiness readiness;

    TaskCommands(TaskStore store, Clock clock, StartupReadiness readiness) {
        this.store = store;
        this.clock = clock;
        this.readiness = readiness;
    }

    TaskStore.Saved create(String key, CreateTask request, Actor actor) {
        readiness.requireReady();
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
        return result;
    }

    Task edit(String id, EditTask request, Actor actor) {
        readiness.requireReady();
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

    TaskStore.Saved retryDraft(String id, SourceVersion request, Actor actor, boolean confirmed) {
        return derive(id, request, RETRY, actor, source -> source.retryDraft(
                UUID.randomUUID().toString(), request.version(), clock.instant(), actor, confirmed));
    }

    TaskStore.Saved revise(String id, SourceVersion request, Actor actor) {
        return derive(id, request, REVISION, actor, source ->
                source.revise(UUID.randomUUID().toString(), request.version(), clock.instant(), actor));
    }

    TaskStore.Saved reapply(String id, Reapply request, Actor actor, boolean confirmed) {
        readiness.requireReady();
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
        return store.replay(key, body).orElseGet(() -> {
            Task origin = store.checked(originId);
            Task next = previous.reapply(UUID.randomUUID().toString(), origin,
                    request.version(), request.generation(), clock.instant(), actor, confirmed);
            return store.insertApplication(key, body, next, origin);
        });
    }

    private TaskStore.Saved derive(String id, SourceVersion request, String prefix, Actor actor,
                                    Function<Task, Task> create) {
        readiness.requireReady();
        requireVersion(request.version());
        Task source = store.checked(id);
        source.requireOwner(actor);
        // HTTP request keys cannot contain a colon. Preserve the existing retry namespace.
        String key = prefix + source.id();
        String body = store.write(request);
        return store.replay(key, body).orElseGet(() -> store.insertApplication(key, body, create.apply(source), source));
    }

    Task schedule(String id, Long version, Instant due, Actor actor, boolean confirmed) {
        readiness.requireReady();
        requireVersion(version);
        if (!due.isBefore(SCHEDULE_LIMIT)) {
            throw new IllegalArgumentException("计划发送时间的 UTC 年份不能超过 9999");
        }
        Task current = store.checked(id);
        Task scheduled = current.schedule(version, due, clock.instant(), actor, confirmed);
        return store.replace(scheduled, version);
    }

    Task act(String id, Long version, Action action, String note, Actor actor, boolean confirmed) {
        readiness.requireReady();
        requireVersion(version);
        Task current = store.checked(id);
        Task next = current.apply(action, version, note, clock.instant(), actor, confirmed);
        return store.replace(next, version);
    }

    private static void requireVersion(Long version) {
        if (version == null || version < 1) {
            throw new IllegalArgumentException("请提供正确的任务版本");
        }
    }
}
