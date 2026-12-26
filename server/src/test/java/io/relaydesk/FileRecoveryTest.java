package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Action;
import io.relaydesk.domain.Event;
import io.relaydesk.domain.RecipientGroup;
import io.relaydesk.domain.Task;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.Status.DRAFT;
import static org.assertj.core.api.Assertions.assertThat;

class FileRecoveryTest {
    private static String databaseUrl(Path temp) throws Exception {
        Properties settings = new Properties();
        try (var input = new ClassPathResource("application.properties").getInputStream()) {
            settings.load(input);
        }
        // Keep all production connection options, replacing only the database location.
        String configured = settings.getProperty("spring.datasource.url");
        assertThat(configured).startsWith("jdbc:h2:file:./data/relaydesk");
        return configured.replace("./data/relaydesk", temp.resolve("recovery").toString());
    }

    @Test
    void groupMembershipSurvivesReopeningAndSchemaInitialization(@TempDir Path temp) throws Exception {
        String url = databaseUrl(temp);
        var group = new RecipientGroup(UUID.randomUUID().toString(), "回执演练",
                List.of("demo-007", "demo-013", "demo-007"), 1);
        try (Connection db = DriverManager.getConnection(url)) {
            ScriptUtils.executeSqlScript(db, new ClassPathResource("schema.sql"));
            new GroupStore(JdbcClient.create(new SingleConnectionDataSource(db, true))).create(group);
            crash(db);
        }
        try (Connection db = DriverManager.getConnection(url)) {
            ScriptUtils.executeSqlScript(db, new ClassPathResource("schema.sql"));
            var groups = new GroupStore(JdbcClient.create(new SingleConnectionDataSource(db, true)));
            assertThat(groups.list()).containsExactly(group);
        }
    }

    @Test
    void dueTimesPersistAndCancelledTasksNeverReturnToTheQueue(@TempDir Path temp) throws Exception {
        String url = databaseUrl(temp);
        Instant due = Instant.parse("2028-01-03T08:30:45.123456789Z");
        try (Connection db = DriverManager.getConnection(url)) {
            ScriptUtils.executeSqlScript(db, new ClassPathResource("schema.sql"));
            TaskStore store = store(db);
            for (String id : List.of("pending", "cancelled", "withdrawn")) {
                Task task = Task.create(id, "排期测试", TemplateCatalog.require("arrival"),
                        List.of("demo-007", "demo-010", "demo-013"), due.minusSeconds(30), AUTHOR);
                task = task.apply(Action.SUBMIT, task.version(), "", due.minusSeconds(20), AUTHOR);
                task = task.apply(Action.APPROVE, task.version(), "", due.minusSeconds(15), REVIEWER);
                task = task.apply(Action.CONFIRM, task.version(), "", due.minusSeconds(10), VERIFIER);
                store.insert(id, id, task);
                Task scheduled = store.replace(task.schedule(task.version(), due, due.minusSeconds(5), AUTHOR), task.version());
                if (!id.equals("pending")) {
                    Action stop = id.equals("cancelled") ? Action.CANCEL : Action.UNSCHEDULE;
                    store.replace(scheduled.apply(stop, scheduled.version(), "", due.minusSeconds(1), AUTHOR), scheduled.version());
                    assertThat(store.replaceIfCurrent(scheduled.dispatchDue(due), scheduled.version())).isFalse();
                }
            }
            assertThat(store.dueIds(due.minusNanos(1))).isEmpty();
            assertThat(store.dueIds(due)).containsExactly("pending");
            crash(db);
        }

        try (Connection db = DriverManager.getConnection(url)) {
            ScriptUtils.executeSqlScript(db, new ClassPathResource("schema.sql"));
            TaskStore store = store(db);
            Instant restoredAt = due.plusSeconds(60);
            ScheduledDelivery worker = new ScheduledDelivery(store, Clock.fixed(restoredAt, ZoneOffset.UTC));
            Task delayed = store.get("pending");
            assertThat(delayed.scheduledAt()).isEqualTo(due);
            worker.tick();
            worker.tick();
            assertThat(store.get("pending")).isEqualTo(delayed.dispatchDue(restoredAt));
            assertThat(store.get("pending").events()).extracting(Event::actor)
                    .containsExactly(AUTHOR, AUTHOR, REVIEWER, VERIFIER, AUTHOR, SYSTEM);
            assertThat(store.dueIds(restoredAt)).isEmpty();
            assertThat(store.get("cancelled").status()).isEqualTo(io.relaydesk.domain.Status.CANCELLED);
            assertThat(store.get("withdrawn").status()).isEqualTo(io.relaydesk.domain.Status.APPROVED);
        }
    }

    @Test
    void reopeningAfterMidnightReplaysTheReplacementWithoutRestoringTheCancelledSchedule(@TempDir Path temp)
            throws Exception {
        String url = databaseUrl(temp);
        Instant now = Instant.parse("2028-01-03T22:00:00Z");
        Instant due = now.plusSeconds(600);
        var headers = new HttpHeaders();
        headers.set("X-Relay-Actor", AUTHOR.name());
        Task cancelled;
        Task replacement;
        try (Connection db = DriverManager.getConnection(url)) {
            ScriptUtils.executeSqlScript(db, new ClassPathResource("schema.sql"));
            TaskStore store = store(db);
            TaskApi api = new TaskApi(store, Clock.fixed(now, ZoneOffset.UTC));
            Task original = Task.create("survey", "调研", TemplateCatalog.require("survey"), List.of("demo-010"),
                    now, AUTHOR, Map.of("deadline", "2028-01-03"));
            Task sent = approve(original, now).apply(Action.DISPATCH, 4, "", now, AUTHOR);
            store.insert("survey", "{}", sent);
            Task first = api.retryDraft(sent.id(), new TaskApi.SourceVersion(sent.version()), headers).getBody();
            Task scheduled = approve(first, now).schedule(4, due, now, AUTHOR);
            store.replace(scheduled, first.version());
            cancelled = store.replace(scheduled.apply(Action.CANCEL, scheduled.version(), "", now, AUTHOR),
                    scheduled.version());
            var response = api.reapply(cancelled.id(), new TaskApi.Reapply(cancelled.version(), 1), headers);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            replacement = response.getBody();
            assertThat(replacement.status()).isEqualTo(DRAFT);
            assertThat(replacement.scheduledAt()).isNull();
            assertThat(replacement.events()).extracting(Event::action).containsExactly(Action.CREATE);
            assertThat(store.replaceIfCurrent(scheduled.dispatchDue(due), scheduled.version())).isFalse();
            crash(db);
        }

        try (Connection db = DriverManager.getConnection(url)) {
            ScriptUtils.executeSqlScript(db, new ClassPathResource("schema.sql"));
            TaskStore store = store(db);
            Clock clock = Clock.fixed(Instant.parse("2028-01-04T00:00:00Z"), ZoneOffset.UTC);
            new ScheduledDelivery(store, clock).tick();
            var replay = new TaskApi(store, clock).reapply(cancelled.id(),
                    new TaskApi.Reapply(cancelled.version(), cancelled.generation()), headers);
            assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(replay.getBody()).isEqualTo(replacement);
            assertThat(store.get(cancelled.id())).isEqualTo(cancelled);
            assertThat(store.dueIds(clock.instant())).isEmpty();
            assertThat(store.list()).hasSize(3);
        }
    }

    private static Task approve(Task draft, Instant now) {
        return draft.apply(Action.SUBMIT, 1, "", now, AUTHOR)
                .apply(Action.APPROVE, 2, "", now, REVIEWER)
                .apply(Action.CONFIRM, 3, "", now, VERIFIER);
    }

    @Test
    void abruptShutdownPreservesTheLastAcknowledgedCreationAndSubmission(@TempDir Path temp) throws Exception {
        String url = databaseUrl(temp);
        String id = UUID.randomUUID().toString();
        Task draft = Task.create(id, "本地恢复验证", TemplateCatalog.require("arrival"),
                List.of("demo-010", "demo-013"), Instant.now(), AUTHOR);

        try (Connection db = DriverManager.getConnection(url)) {
            ScriptUtils.executeSqlScript(db, new ClassPathResource("schema.sql"));
            store(db).insert("draft", "request", draft);
            crash(db);
        }

        Task pending = draft.apply(Action.SUBMIT, 1, null, Instant.now(), AUTHOR);
        try (Connection db = DriverManager.getConnection(url)) {
            TaskStore store = store(db);
            assertThat(store.get(id)).isEqualTo(draft);
            store.replace(pending, draft.version());
            crash(db);
        }

        try (Connection db = DriverManager.getConnection(url)) {
            TaskStore store = store(db);
            assertThat(store.get(id)).isEqualTo(pending);
            assertThat(store.replay("draft", "request")).contains(new TaskStore.Saved(pending, false));
        }
    }

    private static TaskStore store(Connection db) {
        return new TaskStore(JdbcClient.create(new SingleConnectionDataSource(db, true)),
                new ObjectMapper().findAndRegisterModules());
    }

    private static void crash(Connection db) throws Exception {
        // Only this test's temporary file database is stopped, without a normal shutdown flush.
        try (var command = db.createStatement()) {
            command.execute("SHUTDOWN IMMEDIATELY");
        }
    }
}
