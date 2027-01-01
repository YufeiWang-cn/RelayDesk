package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.relaydesk.domain.Receipt;
import io.relaydesk.domain.Task;
import io.relaydesk.domain.Template;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import static io.relaydesk.SnapshotIsolation.Code.*;
import static io.relaydesk.domain.Action.*;
import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.ReceiptStatus.*;
import static io.relaydesk.domain.Status.EXPIRED;
import static org.assertj.core.api.Assertions.*;

class DeliveryRecoveryTest {
    private static final Instant START = Instant.parse("2099-12-30T22:00:00Z");
    private static final Instant DUE = Instant.parse("2099-12-30T23:59:00Z");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2099-12-31T00:00:05Z"), ZoneOffset.UTC);
    private final EmbeddedDatabase db = new EmbeddedDatabaseBuilder().generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2).addScript("classpath:schema.sql").build();
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final JdbcClient jdbc = JdbcClient.create(db);
    private final TaskStore store = new TaskStore(jdbc, json);
    private final ScheduledDelivery worker = new ScheduledDelivery(store, CLOCK);
    private final Map<String, String> restored = new HashMap<>();

    @AfterEach
    void shutdown() {
        db.shutdown();
    }

    private static Task approve(Task draft) {
        return draft.apply(SUBMIT, 1, "", START, AUTHOR)
                .apply(APPROVE, 2, "", START, REVIEWER)
                .apply(CONFIRM, 3, "", START, VERIFIER);
    }

    private void restore(Task task, ObjectNode snapshot) {
        store.insert(task.id(), "{}", task);
        restored.put(task.id(), snapshot.toString());
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = ?")
                .params(snapshot.toString(), task.id()).update();
    }

    private void assertUnchanged(String... ids) {
        for (String id : ids) {
            assertThat(jdbc.sql("SELECT snapshot FROM message_task WHERE task_id = ?").param(id)
                    .query(String.class).single()).isEqualTo(restored.get(id));
        }
    }

    @ParameterizedTest
    @CsvSource({"event,eventDate", "survey,deadline"})
    void theSavedDateMustMatchTheOriginalRenderedMessage(String templateId, String key) {
        Template current = TemplateCatalog.require(templateId);
        Template historical = new Template(templateId, "历史版本", current.channel(), "保留旧版文案。", 2, current.dateVariable());
        for (String id : List.of("clean", "different", "lost", "missing-suffix")) {
            Task plan = approve(Task.create(id, "日期复验", historical, List.of("demo-007"), START, AUTHOR,
                    Map.of(key, "2099-12-30"))).schedule(4, DUE, START, AUTHOR);
            ObjectNode saved = json.valueToTree(plan);
            switch (id) {
                case "different" -> saved.putObject("variables").put(key, "2099-12-31");
                case "lost" -> saved.remove(List.of("templateVersion", "variables"));
                case "missing-suffix" -> saved.put("content", historical.content());
            }
            restore(plan, saved);
        }
        Template v1 = new Template(templateId, "早期版本", current.channel(), "旧版无日期字段，正文提及 2099-12-30。");
        Task legacy = Task.create("v1", "旧版", v1, List.of("demo-007"), START, AUTHOR);
        ObjectNode old = json.valueToTree(legacy);
        old.remove(List.of("templateVersion", "variables"));
        restore(legacy, old);

        worker.run(null);
        worker.tick();
        assertThat(store.diagnostics().items()).containsExactlyInAnyOrder(
                new SnapshotIsolation.Item("different", BODY_DATE_MISMATCH),
                new SnapshotIsolation.Item("lost", BODY_DATE_MISMATCH),
                new SnapshotIsolation.Item("missing-suffix", BODY_DATE_MISMATCH));
        assertThat(worker.snapshot().dispatched()).isZero();
        assertThat(store.checked("clean").status()).isEqualTo(EXPIRED);
        assertThat(store.checked("clean").content()).startsWith(historical.content());
        assertThat(store.checked("v1")).isEqualTo(legacy);
        assertUnchanged("v1", "different", "lost", "missing-suffix");
    }

    @ParameterizedTest
    @ValueSource(strings = {"demo-013", "demo-099"})
    void damagedBlockFlagsStopManualAndScheduledDispatchButKeepTerminalEvidence(String blocked) throws Exception {
        for (String id : List.of("manual", "timer", "done")) {
            Task approved = approve(Task.create(id, "拦截复验", TemplateCatalog.require("arrival"),
                    List.of("demo-007", blocked), START, AUTHOR));
            Task task = switch (id) {
                case "timer" -> approved.schedule(4, DUE, START, AUTHOR);
                case "done" -> approved.apply(DISPATCH, 4, "", START, AUTHOR);
                default -> approved;
            };
            ObjectNode saved = json.valueToTree(task);
            ((ObjectNode) saved.path("receipts").get(1)).put("status", id.equals("done") ? "DELIVERED" : "WAITING");
            restore(task, saved);
            // Exercise the domain guard independently of the storage checks.
            Task decoded = json.treeToValue(saved, Task.class);
            if (id.equals("manual")) {
                assertThatIllegalStateException().isThrownBy(() -> decoded.apply(DISPATCH, 4, "", DUE, AUTHOR))
                        .withMessageContaining("拦截");
            } else if (id.equals("timer")) {
                assertThatIllegalStateException().isThrownBy(() -> decoded.processDue(DUE)).withMessageContaining("拦截");
            }
        }

        worker.run(null);
        worker.tick();
        var headers = new HttpHeaders();
        headers.set("X-Relay-Actor", "AUTHOR");
        assertThatThrownBy(() -> TestApis.tasks(store, CLOCK).act("manual", new TaskApi.ChangeTask(DISPATCH, 4L, null), headers))
                .isInstanceOf(SnapshotIsolation.IsolatedTask.class);
        assertThat(store.diagnostics().items()).containsExactlyInAnyOrder(
                new SnapshotIsolation.Item("manual", BLOCKED_RECIPIENT_MISMATCH),
                new SnapshotIsolation.Item("timer", BLOCKED_RECIPIENT_MISMATCH));
        assertThat(worker.snapshot().dispatched()).isZero();
        assertThat(store.checked("done").receipts()).containsExactly(
                new Receipt("demo-007", DELIVERED), new Receipt(blocked, DELIVERED));
        assertUnchanged("manual", "timer", "done");
    }
}
