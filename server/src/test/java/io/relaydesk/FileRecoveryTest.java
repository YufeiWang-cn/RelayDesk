package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.relaydesk.domain.Action;
import io.relaydesk.domain.Event;
import io.relaydesk.domain.RecipientGroup;
import io.relaydesk.domain.Task;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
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
import static io.relaydesk.domain.Status.*;
import static org.assertj.core.api.Assertions.assertThat;

class FileRecoveryTest {
    private static final String LAST_TIMER = "timer-" + TaskStore.BATCH_SIZE;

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
            assertThat(groups.listing()).isEqualTo(new GroupStore.Listing(List.of(group), 0));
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
    void restartAppliesDelayLimitsAndRestoresOldDeadlinesWithoutRewritingHistory(@TempDir Path temp)
            throws Exception {
        String url = databaseUrl(temp);
        Instant start = Instant.parse("2028-01-03T22:00:00Z");
        Instant due = start.plusSeconds(60);
        Instant midnight = Instant.parse("2028-01-04T00:00:00Z");
        var template = TemplateCatalog.require("survey");
        var dates = Map.of("deadline", "2028-01-03");
        List<String> people = List.of("demo-007", "demo-013");
        Task approved = approve(Task.create("legacy", "历史调研", template, people, start, AUTHOR, dates), start);
        try (Connection db = DriverManager.getConnection(url)) {
            ScriptUtils.executeSqlScript(db, new ClassPathResource("schema.sql"));
            TaskStore store = store(db);
            Task survey = approve(Task.create("survey", "调研", template, people, start, AUTHOR, dates), start);
            Task arrival = approve(Task.create("arrival", "到站", TemplateCatalog.require("arrival"),
                    people, start, AUTHOR), start);
            store.insert("survey", "{}", survey.schedule(4, due, start, AUTHOR));
            store.insert("arrival", "{}", arrival.schedule(4, due, start, AUTHOR));
            store.insert("legacy", "{}", approved);
            // Before date expiry was automated, approved tasks had no entry in the due-time index.
            ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
            ObjectNode old = mapper.valueToTree(approved);
            old.remove("deliveryPolicy");
            try (var write = db.prepareStatement(
                    "UPDATE message_task SET scheduled_at = NULL, snapshot = ? WHERE task_id = 'legacy'")) {
                write.setString(1, mapper.writeValueAsString(old));
                write.executeUpdate();
            }
            crash(db);
        }

        try (Connection db = DriverManager.getConnection(url)) {
            TaskStore store = store(db);
            Instant restoredAt = due.plusSeconds(1801);
            var worker = new ScheduledDelivery(store, Clock.fixed(restoredAt, ZoneOffset.UTC));
            worker.run(null);
            worker.tick();
            worker.tick();
            assertThat(store.get("legacy")).isEqualTo(approved);
            assertThat(store.get("survey").status()).isEqualTo(ON_HOLD);
            assertThat(store.get("arrival").status()).isEqualTo(EXPIRED);
            assertThat(store.dueIds(midnight.minusNanos(1))).isEmpty();
            assertThat(store.dueIds(midnight)).containsExactly("survey", "legacy");
            crash(db);
        }

        try (Connection db = DriverManager.getConnection(url)) {
            TaskStore store = store(db);
            var worker = new ScheduledDelivery(store, Clock.fixed(midnight, ZoneOffset.UTC));
            worker.run(null);
            worker.tick();
            worker.tick();
            assertThat(store.get("survey").events()).extracting(Event::action)
                    .endsWith(Action.SCHEDULE, Action.HOLD, Action.EXPIRE);
            assertThat(store.get("legacy").version()).isEqualTo(approved.version() + 1);
            for (Task task : store.list()) {
                assertThat(task.status()).isEqualTo(EXPIRED);
                assertThat(task.events()).extracting(Event::action).doesNotContain(Action.DISPATCH)
                        .containsOnlyOnce(Action.EXPIRE);
            }
            assertThat(store.dueIds(midnight)).isEmpty();
        }
    }

    private static void scheduleOneMoreThanAFullBatch(TaskStore store, Instant due) {
        for (int i = 0; i <= TaskStore.BATCH_SIZE; i++) {
            String id = "timer-" + i;
            Task draft = Task.create(id, "批次测试", TemplateCatalog.require("arrival"),
                    List.of("demo-007"), due.minusSeconds(30), AUTHOR);
            Task task = approve(draft, due.minusSeconds(20)).schedule(4, due, due.minusSeconds(5), AUTHOR);
            store.insert(id, "{}", task);
        }
    }

    @Test
    void aFullPageOfStaleVersionsCannotStarveLaterDueTasks(@TempDir Path temp) throws Exception {
        Instant now = Instant.parse("2028-01-03T08:30:45Z");
        try (Connection db = DriverManager.getConnection(databaseUrl(temp))) {
            ScriptUtils.executeSqlScript(db, new ClassPathResource("schema.sql"));
            TaskStore store = store(db);
            scheduleOneMoreThanAFullBatch(store, now);
            // Simulate a full batch whose conditional writes cannot succeed.
            try (var update = db.prepareStatement("UPDATE message_task SET revision = revision + 1 WHERE seq <= ?")) {
                update.setInt(1, TaskStore.BATCH_SIZE);
                assertThat(update.executeUpdate()).isEqualTo(TaskStore.BATCH_SIZE);
            }
            var worker = new ScheduledDelivery(store, Clock.fixed(now, ZoneOffset.UTC));
            ScheduledDeliveryTest.runOneBatch(worker);
            assertThat(store.get(LAST_TIMER).status()).isEqualTo(SCHEDULED);
            worker.tick();
            assertThat(store.get(LAST_TIMER).status()).isEqualTo(COMPLETED);
            assertThat(store.get("timer-0").status()).isEqualTo(SCHEDULED);
        }
    }

    @Test
    void reopeningBetweenBatchesExpiresOnlyTheUnprocessedTask(@TempDir Path temp) throws Exception {
        String url = databaseUrl(temp);
        Instant due = Instant.parse("2028-01-03T08:30:45Z");
        List<Task> completed;
        Task remaining;
        try (Connection db = DriverManager.getConnection(url)) {
            ScriptUtils.executeSqlScript(db, new ClassPathResource("schema.sql"));
            TaskStore store = store(db);
            scheduleOneMoreThanAFullBatch(store, due);
            ScheduledDeliveryTest.runOneBatch(new ScheduledDelivery(store, Clock.fixed(due, ZoneOffset.UTC)));
            completed = store.list().stream().filter(task -> task.status() == COMPLETED).toList();
            assertThat(completed).hasSize(TaskStore.BATCH_SIZE);
            remaining = store.get(LAST_TIMER);
            assertThat(remaining.status()).isEqualTo(SCHEDULED);
            crash(db);
        }

        try (Connection db = DriverManager.getConnection(url)) {
            TaskStore store = store(db);
            Instant restoredAt = due.plusSeconds(301);
            assertThat(store.dueIds(restoredAt)).containsExactly(LAST_TIMER);
            var worker = new ScheduledDelivery(store, Clock.fixed(restoredAt, ZoneOffset.UTC));
            worker.run(null);
            worker.tick();
            Task expired = store.get(LAST_TIMER);
            assertThat(expired.status()).isEqualTo(EXPIRED);
            assertThat(expired).isEqualTo(remaining.dispatchDue(restoredAt));
            assertThat(expired.events()).extracting(Event::action).containsOnlyOnce(Action.EXPIRE)
                    .doesNotContain(Action.DISPATCH);
            worker.tick();
            assertThat(store.list()).hasSize(TaskStore.BATCH_SIZE + 1).containsAll(completed).contains(expired);
            assertThat(store.dueIds(restoredAt)).isEmpty();
        }
    }

    @Test
    void oneBatchCanCrossMidnightWithoutUsingTheEarlierTimeForLaterTasks(@TempDir Path temp) throws Exception {
        Instant midnight = Instant.parse("2028-01-04T00:00:00Z");
        Instant start = midnight.minusSeconds(30);
        try (Connection db = DriverManager.getConnection(databaseUrl(temp))) {
            ScriptUtils.executeSqlScript(db, new ClassPathResource("schema.sql"));
            TaskStore store = store(db);
            for (String id : List.of("early", "late")) {
                Task task = Task.create(id, "报名", TemplateCatalog.require("event"), List.of("demo-001"),
                        start, AUTHOR, Map.of("eventDate", "2028-01-03"));
                store.insert(id, "{}", approve(task, start).schedule(4, midnight.minusSeconds(2), start, AUTHOR));
            }
            Clock clock = new Clock() {
                int reads;
                public ZoneId getZone() { return ZoneOffset.UTC; }
                public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
                public Instant instant() { return ++reads <= 2 ? midnight.minusSeconds(1) : midnight; }
            };
            new ScheduledDelivery(store, clock).tick();
            assertThat(store.get("early").status()).isEqualTo(COMPLETED);
            assertThat(store.get("late").status()).isEqualTo(EXPIRED);
            assertThat(store.get("late").updatedAt()).isEqualTo(midnight);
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
            TaskApi api = TestApis.tasks(store, Clock.fixed(now, ZoneOffset.UTC));
            Task original = Task.create("survey", "调研", TemplateCatalog.require("survey"), List.of("demo-010"),
                    now, AUTHOR, Map.of("deadline", "2028-01-03"));
            Task sent = approve(original, now).apply(Action.DISPATCH, 4, "", now, AUTHOR);
            store.insert("survey", "{}", sent);
            Task first = api.retryDraft(sent.id(), new TaskCommands.SourceVersion(sent.version()), headers).getBody();
            Task scheduled = approve(first, now).schedule(4, due, now, AUTHOR);
            store.replace(scheduled, first.version());
            cancelled = store.replace(scheduled.apply(Action.CANCEL, scheduled.version(), "", now, AUTHOR),
                    scheduled.version());
            var response = api.reapply(cancelled.id(), new TaskCommands.Reapply(cancelled.version(), 1), headers);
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
            var replay = TestApis.tasks(store, clock).reapply(cancelled.id(),
                    new TaskCommands.Reapply(cancelled.version(), cancelled.generation()), headers);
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
