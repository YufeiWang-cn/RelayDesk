package io.relaydesk;

import io.relaydesk.domain.Action;
import io.relaydesk.domain.Actor;
import io.relaydesk.domain.Task;
import io.relaydesk.domain.Template;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import static io.relaydesk.domain.Action.*;

/** Sample tasks use the same domain rules as user-created drafts. */
@Component
@ConditionalOnProperty(name = "relaydesk.seed", havingValue = "true", matchIfMissing = true)
class DemoTasks implements ApplicationRunner {
    private final TaskStore store;
    private final Clock clock;

    DemoTasks(TaskStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments args) {
        sample("RD-1001", "新成员入门指南", "welcome", 28, 1960, SUBMIT, APPROVE, CONFIRM, DISPATCH);
        sample("RD-1002", "体验日满意度调研", "survey", 36, 1520, SUBMIT, REJECT);
        sample("RD-1003", "周末市集报名确认", "event", 64, 800, SUBMIT, APPROVE, CONFIRM, DISPATCH);
        sample("RD-1004", "本周精选 · 阅读清单", "weekly", 45, 468, SUBMIT, APPROVE, CONFIRM);
        sample("RD-1005", "影像展第二场预约", "exhibition", 12, 215);
        sample("RD-1006", "自提点到站通知", "arrival", 86, 148, SUBMIT, APPROVE, CONFIRM, DISPATCH);
        sample("RD-1007", "社区新成员欢迎计划", "welcome", 32, 68, SUBMIT, APPROVE);
        sample("RD-1008", "周末影像展 · 首场邀请", "exhibition", 48, 23, SUBMIT);
    }

    private void sample(String id, String title, String template, int count, int age, Action... actions) {
        // The colon reserves a namespace that HTTP request keys cannot use.
        String key = "seed:" + id;
        if (store.replay(key, id).isPresent()) return;
        Instant created = clock.instant().minusSeconds(age * 60L);
        List<String> recipients = IntStream.rangeClosed(1, count)
                .mapToObj(i -> String.format(Locale.ROOT, "demo-%03d", i)).toList();
        // The rejected survey and the completed event predate the date fields.
        Template original = switch (template) {
            case "survey" -> TemplateCatalog.SURVEY_V1;
            case "event" -> TemplateCatalog.EVENT_V1;
            default -> TemplateCatalog.require(template);
        };
        Task task = Task.create(id, title, original, recipients, created, Actor.AUTHOR);
        for (Action action : actions) {
            String note = action == REJECT ? "请在邀请中补充调研截止日期。" : "";
            Actor actor = switch (action) {
                case APPROVE, REJECT -> Actor.REVIEWER;
                case CONFIRM -> Actor.VERIFIER;
                default -> Actor.AUTHOR;
            };
            task = task.apply(action, task.version(), note, created.plusSeconds(task.version() * 180), actor);
        }
        store.insert(key, id, task);
    }
}
