package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.relaydesk.domain.Action;
import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.Status.COMPLETED;
import static io.relaydesk.domain.Status.EXPIRED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(classes = {RelayDeskApplication.class, SnapshotIsolationTest.ExistingSample.class},
        properties = {"spring.datasource.url=jdbc:h2:mem:isolated;DB_CLOSE_DELAY=-1", "relaydesk.seed=true"})
@AutoConfigureMockMvc
@Transactional
class SnapshotIsolationTest {
    private static final String BROKEN = "{\"title\":\"模拟内容不可出现在诊断中\"";
    private static final String COUNT = "X-Relay-Isolated-Count";
    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;
    @Autowired TaskStore store;

    // Populate the actual H2 table before both startup runners execute.
    @TestConfiguration(proxyBeanMethods = false)
    static class ExistingSample implements ApplicationRunner, Ordered {
        private final JdbcClient jdbc;

        ExistingSample(JdbcClient jdbc) { this.jdbc = jdbc; }
        public int getOrder() { return Ordered.HIGHEST_PRECEDENCE; }

        public void run(ApplicationArguments args) {
            jdbc.sql("""
                    INSERT INTO message_task (task_id, request_key, request_body, revision, snapshot)
                    VALUES ('RD-1005', 'seed:RD-1005', 'RD-1005', 1, ?)
                    """).param(BROKEN).update();
        }
    }

    @Test
    void startupKeepsTheBrokenSampleAndMakesOtherTasksAvailable() throws Exception {
        byte[] report = mvc.perform(get("/api/task-diagnostics")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(json.readTree(report)).isEqualTo(json.readTree("""
                {"isolatedCount":1,"items":[{"id":"RD-1005","code":"UNREADABLE_SNAPSHOT"}]}
                """));
        byte[] body = mvc.perform(get("/api/tasks")).andExpect(status().isOk()).andExpect(header().string(COUNT, "1"))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(json.readValue(body, Task[].class)).extracting(Task::id)
                .containsExactly("RD-1008", "RD-1007", "RD-1006", "RD-1004", "RD-1003", "RD-1002", "RD-1001");
        mvc.perform(get("/api/tasks/RD-1005")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message", containsString("隔离")))
                .andExpect(jsonPath("$.message", not(containsString("模拟内容"))));
        mvc.perform(get("/api/tasks/absent")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message", containsString("未找到")));
        mvc.perform(post("/api/tasks/RD-1008/actions").header("X-Relay-Actor", "REVIEWER")
                .contentType(APPLICATION_JSON).content("{\"version\":2,\"action\":\"APPROVE\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(3));
        assertThat(snapshot("RD-1005")).isEqualTo(BROKEN);
    }

    @Test
    void aCompletedTaskWithWaitingReceiptsCannotBlockItsPageOrExportAnInvalidCsv() throws Exception {
        String original = snapshot("RD-1006");
        String damaged = original.replace("\"FAILED\"", "\"WAITING\"");
        assertThat(damaged).isNotEqualTo(original);
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = 'RD-1006'").param(damaged).update();
        mvc.perform(get("/api/tasks").param("limit", "3")).andExpect(status().isOk())
                .andExpect(header().string(COUNT, "1")).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value("RD-1008")).andExpect(jsonPath("$[1].id").value("RD-1007"));
        mvc.perform(get("/api/tasks/RD-1006/receipts.csv")).andExpect(status().isConflict());
        assertThat(snapshot("RD-1006")).isEqualTo(damaged);
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = 'RD-1006'").param(original).update();
        mvc.perform(get("/api/tasks").param("limit", "3")).andExpect(header().string(COUNT, "0"))
                .andExpect(jsonPath("$[2].id").value("RD-1006"));
    }

    @ParameterizedTest
    @CsvSource({"event,eventDate,deadline", "survey,deadline,eventDate"})
    void datedSnapshotsMustRetainTheirOwnCalendarFieldEvenWhenNotYetScheduled(
            String template, String key, String other) throws Exception {
        Instant start = Instant.parse("2099-01-03T23:59:30Z");
        Task draft = Task.create("dated-" + template, "日期恢复", TemplateCatalog.require(template),
                List.of("demo-010"), start, AUTHOR, Map.of(key, "2099-01-03"));
        store.insert(draft.id(), "{}", draft);
        ObjectNode stored = json.valueToTree(draft);
        for (var variables : List.of(Map.of(), Map.of(other, "2099-01-03"), Map.of(key, "2099-02-29"),
                Map.of(key, "+10000-01-01"), Map.of(key, "2099-01-03", other, "2099-01-04"))) {
            stored.set("variables", json.valueToTree(variables));
            jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = ?").params(stored.toString(), draft.id()).update();
            mvc.perform(get("/api/tasks/{id}", draft.id())).andExpect(status().isConflict());
        }
        // V1 samples with no date are legitimate, including snapshots predating the version field.
        String oldId = template.equals("event") ? "RD-1003" : "RD-1002";
        ObjectNode legacy = (ObjectNode) json.readTree(snapshot(oldId));
        legacy.remove(List.of("templateVersion", "variables"));
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = ?").params(legacy.toString(), oldId).update();
        assertThat(store.checked(oldId).templateVersion()).isOne();
        assertThat(store.checked(oldId).variables()).isEmpty();
    }

    @Test
    void recoveringAMissingV2DateAfterMidnightExpiresTheTaskWithoutDispatching() throws Exception {
        Instant midnight = Instant.parse("2099-01-04T00:00:00Z");
        Instant start = midnight.minusSeconds(30);
        Task task = Task.create("lost-date", "活动确认", TemplateCatalog.require("event"), List.of("demo-001"),
                        start, AUTHOR, Map.of("eventDate", "2099-01-03"))
                .apply(Action.SUBMIT, 1, "", start, AUTHOR)
                .apply(Action.APPROVE, 2, "", start, REVIEWER)
                .apply(Action.CONFIRM, 3, "", start, VERIFIER)
                .schedule(4, midnight.minusSeconds(1), start, AUTHOR);
        store.insert(task.id(), "{}", task);
        ObjectNode damaged = json.valueToTree(task);
        damaged.remove("variables");
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = ?").params(damaged.toString(), task.id()).update();
        var worker = new ScheduledDelivery(store, Clock.fixed(midnight, ZoneOffset.UTC));
        worker.run(null);
        worker.tick();
        worker.tick();
        // A known bad snapshot stays visible to diagnostics without repeatedly entering the dispatch queue.
        assertThat(worker.snapshot().readFailures()).isZero();
        assertThat(store.backlog(midnight)).isEqualTo(new TaskStore.Backlog(0, 0, 1));
        assertThat(snapshot(task.id())).isEqualTo(damaged.toString());
        assertThat(store.diagnostics().items()).contains(
                new SnapshotIsolation.Item(task.id(), SnapshotIsolation.Code.UNREADABLE_SNAPSHOT));
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = ?").params(store.write(task), task.id()).update();
        store.recheckIsolated();
        assertThat(store.backlog(midnight).isolatedDueChecks()).isZero();
        assertThat(store.dueIds(midnight)).contains(task.id());
        worker.tick();
        assertThat(store.checked(task.id()).status()).isEqualTo(EXPIRED);
        assertThat(worker.snapshot().dispatched()).isZero();
        assertThat(worker.snapshot().expired()).isOne();
    }

    @Test
    void indexMismatchesCannotRedirectWritesLeakCsvOrReplayAnotherTask() throws Exception {
        var creation = new TaskCommands.CreateTask("模拟草稿", "arrival", List.of("demo-007"), null);
        Task draft = Task.create("draft", creation.title(), TemplateCatalog.require("arrival"),
                creation.recipients(), Instant.now(), AUTHOR);
        store.insert("isolation-key", store.write(creation), draft);
        String other = snapshot("RD-1008");
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = 'draft'").param(other).update();
        jdbc.sql("UPDATE message_task SET revision = revision + 1 WHERE task_id = 'RD-1006'").update();
        mvc.perform(get("/api/tasks")).andExpect(header().string(COUNT, "3")).andExpect(jsonPath("$.length()").value(6));
        assertThat(store.diagnostics().items()).contains(
                new SnapshotIsolation.Item("draft", SnapshotIsolation.Code.ID_MISMATCH),
                new SnapshotIsolation.Item("RD-1006", SnapshotIsolation.Code.VERSION_MISMATCH));
        for (String path : List.of("draft", "RD-1006", "RD-1006/receipts.csv")) {
            mvc.perform(get("/api/tasks/" + path)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.message", containsString("隔离")));
        }
        mvc.perform(post("/api/tasks/draft/actions").header("X-Relay-Actor", "AUTHOR")
                .contentType(APPLICATION_JSON).content("{\"version\":2,\"action\":\"CANCEL\"}"))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/tasks").header("X-Relay-Actor", "AUTHOR").header("Idempotency-Key", "isolation-key")
                .contentType(APPLICATION_JSON).content(store.write(creation))).andExpect(status().isConflict());
        assertThat(snapshot("RD-1008")).isEqualTo(other);
        assertThat(snapshot("draft")).isEqualTo(other);
    }

    @Test
    void isolatedCreationIsDistinguishableFromKeyConflictAndReplaysAfterRecovery() throws Exception {
        String key = "retained-key";
        String body = store.write(new TaskCommands.CreateTask("待核对草稿", "arrival", List.of("demo-007"), null));
        var saved = mvc.perform(post("/api/tasks").header("X-Relay-Actor", "AUTHOR").header("Idempotency-Key", key)
                        .contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsByteArray();
        Task task = json.readValue(saved, Task.class);
        String original = snapshot(task.id());
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = ?").params(BROKEN, task.id()).update();
        mvc.perform(post("/api/tasks").header("X-Relay-Actor", "AUTHOR").header("Idempotency-Key", key)
                        .contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TASK_ISOLATED"));
        mvc.perform(post("/api/tasks").header("X-Relay-Actor", "AUTHOR").header("Idempotency-Key", key)
                        .contentType(APPLICATION_JSON).content(body.replace("demo-007", "demo-008")))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").doesNotExist());
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = ?").params(original, task.id()).update();
        mvc.perform(post("/api/tasks").header("X-Relay-Actor", "AUTHOR").header("Idempotency-Key", key)
                        .contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(task.id()));
        assertThat(store.list().stream().filter(t -> t.title().equals(task.title())).toList()).containsExactly(task);
    }

    @Test
    void recheckingIsReadOnlyAndTheWorkerRestoresMissingTimersWithoutRewritingHistory() throws Exception {
        Instant due = Instant.parse("2099-01-03T08:30:45Z");
        Instant start = due.minusSeconds(30);
        Task repaired = Task.create("repaired", "已修复的演练", TemplateCatalog.require("arrival"),
                List.of("demo-007"), start, AUTHOR)
                .apply(Action.SUBMIT, 1, "", start, AUTHOR)
                .apply(Action.APPROVE, 2, "", start, REVIEWER)
                .apply(Action.CONFIRM, 3, "", start, VERIFIER)
                .schedule(4, due, start, AUTHOR);
        jdbc.sql("""
                INSERT INTO message_task (task_id, request_key, request_body, revision, snapshot)
                VALUES ('repaired', 'repair-key', '{}', ?, 'null')
                """).param(repaired.version()).update();
        mvc.perform(get("/api/tasks")).andExpect(header().string(COUNT, "2"));
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = 'repaired'")
                .param(store.write(repaired)).update();
        mvc.perform(get("/api/task-diagnostics")).andExpect(jsonPath("$.isolatedCount").value(1))
                .andExpect(jsonPath("$.items[0].id").value("RD-1005"));
        mvc.perform(get("/api/tasks")).andExpect(header().string(COUNT, "1")).andExpect(jsonPath("$.length()").value(8));
        assertThat(store.dueIds(due)).isEmpty();
        store.recheckIsolated();
        assertThat(store.dueIds(due)).containsExactly(repaired.id());
        assertThat(snapshot(repaired.id())).isEqualTo(store.write(repaired));
        new ScheduledDelivery(store, Clock.fixed(due, ZoneOffset.UTC)).tick();
        assertThat(store.checked(repaired.id()).status()).isEqualTo(COMPLETED);
    }

    @Test
    void recoveryRotatesPastAFullBatchOfUnrepairableRows() {
        // Keep this deterministic even if the application's scheduled worker runs during the test.
        var observer = new TaskStore(jdbc, json);
        Instant due = Instant.parse("2099-01-03T08:30:45Z");
        String original = snapshot("RD-1008");
        jdbc.sql("UPDATE message_task SET snapshot = 'null', scheduled_at = ? WHERE task_id = 'RD-1008'")
                .param(due.atOffset(ZoneOffset.UTC)).update();
        for (int i = 0; i < TaskStore.BATCH_SIZE; i++) {
            jdbc.sql("""
                    INSERT INTO message_task (task_id, request_key, request_body, revision, snapshot)
                    VALUES (?, ?, '{}', 1, 'null')
                    """).params("bad-" + i, "bad-" + i).update();
        }
        // Newest rows are discovered first, so RD-1008 falls just outside the first batch.
        assertThat(observer.listing().isolatedCount()).isEqualTo(TaskStore.BATCH_SIZE + 2);
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = 'RD-1008'").param(original).update();
        assertThat(observer.diagnostics().isolatedCount()).isEqualTo(TaskStore.BATCH_SIZE + 1);
        observer.recheckIsolated();
        assertThat(observer.dueIds(due)).containsExactly("RD-1008");
        observer.recheckIsolated();
        assertThat(observer.dueIds(due)).isEmpty();
        assertThat(snapshot("RD-1008")).isEqualTo(original);
    }

    private String snapshot(String id) {
        return jdbc.sql("SELECT snapshot FROM message_task WHERE task_id = ?").param(id)
                .query((rs, i) -> rs.getString(1)).single();
    }
}
