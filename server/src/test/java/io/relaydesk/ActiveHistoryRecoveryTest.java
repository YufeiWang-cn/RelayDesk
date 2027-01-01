package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.relaydesk.domain.Task;
import io.relaydesk.domain.Actor;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.util.LinkedMultiValueMap;

import static io.relaydesk.SnapshotIsolation.Code.*;
import static io.relaydesk.domain.Action.*;
import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.Status.COMPLETED;
import static org.assertj.core.api.Assertions.*;

class ActiveHistoryRecoveryTest {
    private static final Instant DUE = Instant.parse("2099-12-30T23:59:00Z");
    private static final Instant START = DUE.minusSeconds(30);
    private static final Clock CLOCK = Clock.fixed(DUE, ZoneOffset.UTC);
    private final EmbeddedDatabase db = new EmbeddedDatabaseBuilder().generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2).addScript("classpath:schema.sql").build();
    private final JdbcClient jdbc = JdbcClient.create(db);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final TaskStore store = new TaskStore(jdbc, json);
    private final ScheduledDelivery worker = new ScheduledDelivery(store, CLOCK);

    @AfterEach
    void shutdown() {
        db.shutdown();
    }

    private Task save(Task task) {
        return store.insert(task.id(), "{}", task).task();
    }

    private Task draft(String id, String template) {
        return Task.create(id, "审核记录测试", TemplateCatalog.require(template),
                List.of("demo-007", "demo-010", "demo-020"), START, AUTHOR);
    }

    private Task approve(Task task) {
        return task.apply(SUBMIT, 1, "", START, AUTHOR).apply(APPROVE, 2, "", START, REVIEWER)
                .apply(CONFIRM, 3, "", START, VERIFIER);
    }

    private Task source(String id) {
        return save(approve(draft(id, "arrival")).apply(DISPATCH, 4, "", START, AUTHOR));
    }

    private void restore(Task task, ObjectNode snapshot) {
        jdbc.sql("UPDATE message_task SET snapshot=? WHERE task_id=?").params(store.write(snapshot), task.id()).update();
    }

    @ParameterizedTest
    @ValueSource(strings = {"recipient", "order", "channel", "body", "missing", "self", "cycle", "not-completed"})
    void retryMustMatchTheOriginalBeforeDelivery(String fault) {
        Task source = source("original");
        Task retry = save(approve(source.retryDraft("retry", 5, START, AUTHOR)).schedule(4, DUE, START, AUTHOR));
        ObjectNode data = json.valueToTree(retry);
        var receipts = (ArrayNode) data.get("receipts");
        switch (fault) {
            case "recipient" -> ((ObjectNode) receipts.get(0)).put("recipient", "demo-007");
            case "order" -> receipts.add(receipts.remove(0));
            case "channel" -> data.put("channel", "EMAIL");
            case "body" -> data.put("content", "重试替换了原件正文");
            case "missing" -> data.put("sourceTaskId", "missing");
            case "self" -> data.put("sourceTaskId", retry.id());
            case "cycle" -> restore(source, json.<ObjectNode>valueToTree(source).put("sourceTaskId", retry.id()));
            case "not-completed" -> {
                var other = save(approve(draft("other", "arrival")));
                data.put("sourceTaskId", other.id());
            }
        }
        restore(retry, data);
        worker.run(null);
        worker.tick();
        var reason = fault.equals("missing") ? RETRY_SOURCE_UNAVAILABLE : RETRY_SOURCE_MISMATCH;
        assertThat(store.diagnostics().items()).containsExactly(new SnapshotIsolation.Item("retry", reason));
        assertThat(store.dueIds(DUE)).isEmpty();
        assertThat(worker.snapshot().dispatched()).isZero();
        assertThat(jdbc.sql("SELECT snapshot FROM message_task WHERE task_id='retry'").query(String.class).single())
                .isEqualTo(store.write(data));
    }

    @Test
    void aRepairedSourceMustPassRecheckBeforeItsRetryCanRun() {
        Task source = source("source");
        Task plan = save(approve(source.retryDraft("retry", 5, START, AUTHOR)).schedule(4, DUE, START, AUTHOR));
        jdbc.sql("UPDATE message_task SET snapshot='null' WHERE task_id='source'").update();
        worker.run(null);
        worker.tick();
        assertThat(worker.snapshot().dispatched()).isZero();
        assertThat(store.diagnostics().items()).containsExactlyInAnyOrder(
                new SnapshotIsolation.Item("source", UNREADABLE_SNAPSHOT),
                new SnapshotIsolation.Item("retry", RETRY_SOURCE_UNAVAILABLE));
        restore(source, json.valueToTree(source));
        assertThatThrownBy(() -> store.checked(plan.id())).isInstanceOf(SnapshotIsolation.IsolatedTask.class);
        // The newer child may have been checked before the original's marker was cleared.
        store.recheckIsolated();
        store.recheckIsolated();
        worker.tick();
        worker.tick();
        assertThat(store.diagnostics().items()).isEmpty();
        assertThat(worker.snapshot().dispatched()).isOne();
        assertThat(store.checked(plan.id())).isEqualTo(plan.dispatchDue(DUE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-confirm", "swapped", "same-reviewer", "same-admin", "self-review",
            "legacy-author-submitted-and-approved", "legacy-author-submitted-and-confirmed"})
    void conflictingApprovalEvidenceStopsBothManualAndScheduledDelivery(String fault) throws Exception {
        Task approved = save(approve(draft("approved", "arrival")));
        Task planned = save(approve(draft("planned", "arrival")).schedule(4, DUE, START, AUTHOR));
        for (Task task : List.of(approved, planned)) {
            ObjectNode data = json.valueToTree(task);
            var events = (ArrayNode) data.get("events");
            switch (fault) {
                case "missing-confirm" -> events.remove(3);
                case "swapped" -> events.insert(2, events.remove(3));
                case "same-reviewer" -> ((ObjectNode) events.get(3)).put("actor", "REVIEWER");
                case "same-admin" -> {
                    ((ObjectNode) events.get(2)).put("actor", "ADMIN");
                    ((ObjectNode) events.get(3)).put("actor", "ADMIN");
                }
                case "self-review" -> {
                    for (int i : List.of(0, 1, 2)) ((ObjectNode) events.get(i)).put("actor", "ADMIN");
                }
                case "legacy-author-submitted-and-approved", "legacy-author-submitted-and-confirmed" -> {
                    ((ObjectNode) events.get(0)).remove("actor");
                    ((ObjectNode) events.get(1)).put("actor", "ADMIN");
                    ((ObjectNode) events.get(fault.endsWith("approved") ? 2 : 3)).put("actor", "ADMIN");
                }
            }
            restore(task, data);
            Task restored = json.treeToValue(data, Task.class);
            if (task == planned) assertThatIllegalStateException().isThrownBy(() -> restored.processDue(DUE));
            else assertThatIllegalStateException().isThrownBy(() -> restored.apply(DISPATCH, 4, "", DUE, restored.owner()));
        }
        worker.run(null);
        worker.tick();
        assertThat(worker.snapshot().dispatched()).isZero();
        assertThat(store.diagnostics().items()).containsExactlyInAnyOrder(
                new SnapshotIsolation.Item(approved.id(), INVALID_APPROVAL_HISTORY),
                new SnapshotIsolation.Item(planned.id(), INVALID_APPROVAL_HISTORY));
    }

    @Test
    void aRecordedSubmitterCannotApproveEvenIfTheCreationActorIsMissing() throws Exception {
        Task pending = draft("pending", "arrival").apply(SUBMIT, 1, "", START, AUTHOR);
        ObjectNode data = json.valueToTree(pending);
        ((ObjectNode) data.path("events").get(0)).remove("actor");
        ((ObjectNode) data.path("events").get(1)).put("actor", "ADMIN");
        Task restored = json.treeToValue(data, Task.class);
        assertThatThrownBy(() -> restored.apply(APPROVE, 2, "", START, ADMIN)).isInstanceOf(Actor.Forbidden.class);
        assertThat(restored.apply(APPROVE, 2, "", START, REVIEWER).hasValidApprovalHistory()).isTrue();
    }

    @Test
    void contradictorySelfReferencesAreDiagnosedAndNeverStuckInPendingOrDispatched() {
        Task plan = save(approve(draft("plan", "arrival")).schedule(4, DUE, START, AUTHOR));
        Task source = source("source");
        Task retry = save(approve(source.retryDraft("retry", 5, START, AUTHOR)).apply(DISPATCH, 4, "", START, AUTHOR));
        restore(plan, json.<ObjectNode>valueToTree(plan).put("revisionOf", plan.id()).put("generation", 1));
        restore(retry, json.<ObjectNode>valueToTree(retry).put("sourceTaskId", retry.id()));
        worker.run(null);
        worker.tick();
        store.auditProjections(null);
        store.recheckIsolated();
        var page = TestApis.workbench(store, jdbc, CLOCK).page(new LinkedMultiValueMap<>()).getBody();
        assertThat(page.pending()).isZero();
        assertThat(page.isolated()).isEqualTo(2);
        assertThat(worker.snapshot().dispatched()).isZero();
        assertThat(store.diagnostics().items()).containsExactlyInAnyOrder(
                new SnapshotIsolation.Item(plan.id(), INVALID_ORIGIN),
                new SnapshotIsolation.Item(retry.id(), RETRY_SOURCE_MISMATCH));
        restore(plan, json.valueToTree(plan));
        restore(retry, json.valueToTree(retry));
        store.recheckIsolated();
        assertThat(store.checked(retry.id()).receipts()).isEqualTo(retry.receipts());
        assertThat(store.checked(plan.id())).isEqualTo(plan);
    }

    @Test
    void anEarlierSnapshotTimeCannotOverwriteAnExplicitPlanOrDispatchEarly() throws Exception {
        Task plan = save(approve(draft("planned", "arrival")).schedule(4, DUE.plusSeconds(3600), START, AUTHOR));
        ObjectNode data = json.valueToTree(plan);
        data.put("scheduledAt", DUE.toString());
        restore(plan, data);
        Task restored = json.treeToValue(data, Task.class);
        assertThatIllegalStateException().isThrownBy(() -> restored.processDue(DUE));
        worker.run(null);
        worker.tick();
        assertThat(store.diagnostics().items()).containsExactly(new SnapshotIsolation.Item(plan.id(), SCHEDULE_TIME_MISMATCH));
        assertThat(worker.snapshot().dispatched()).isZero();
        assertThat(jdbc.sql("SELECT scheduled_at FROM message_task").query(java.time.OffsetDateTime.class)
                .single().toInstant()).isEqualTo(plan.scheduledAt());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "历史排期说明", "2099-12-31T07:59:00+08:00"})
    void theLatestPlanCanHaveAnEquivalentOffsetOrAnUndatedLegacyNote(String note) {
        Task plan = save(approve(draft("planned", "arrival")).schedule(4, DUE.plusSeconds(3600), START, AUTHOR)
                .apply(UNSCHEDULE, 5, "", START, AUTHOR).schedule(6, DUE, START, AUTHOR));
        ObjectNode data = json.valueToTree(plan);
        ((ObjectNode) data.path("events").get(6)).put("note", note);
        restore(plan, data);
        worker.run(null);
        worker.tick();
        assertThat(store.checked(plan.id()).status()).isEqualTo(COMPLETED);
    }

    @Test
    void restoringAnEarlierScheduledAttemptCannotRepeatAnAlreadyDeliveredRetry() {
        Task source = source("source");
        Task plan = approve(source.retryDraft("first", 5, START, AUTHOR)).schedule(4, DUE, START, AUTHOR);
        Task cancelled = save(plan.apply(CANCEL, 5, "", START, AUTHOR));
        Task latest = save(approve(cancelled.reapply("second", source, 6, 1, START, AUTHOR)));
        Task completed = store.replace(latest.apply(DISPATCH, 4, "", START, AUTHOR), 4);
        // Simulate an older database without the new claim, then restore just the first attempt.
        jdbc.sql("UPDATE message_task SET retry_sent_for = NULL").update();
        jdbc.sql("UPDATE message_task SET snapshot=?, revision=? WHERE task_id=?")
                .params(store.write(plan), plan.version(), plan.id()).update();
        assertThat(store.replaceIfCurrent(plan.dispatchDue(DUE), plan.version())).isFalse();
        worker.run(null);
        worker.tick();
        assertThat(store.diagnostics().items()).containsExactly(new SnapshotIsolation.Item(plan.id(), RETRY_HISTORY_CONFLICT));
        assertThat(store.checked(completed.id())).isEqualTo(completed);
        var report = TestApis.workbench(store, jdbc, CLOCK).report(null).getBody();
        assertThat(report.retry().tasks).isOne();
        assertThat(report.retry().attempted).isEqualTo(2);
        assertThat(worker.snapshot().dispatched()).isZero();
    }

    @Test
    void simultaneousRetriesEvenWithMissingOriginHintsCannotBothCommit() throws Exception {
        Task source = source("source");
        Task a = save(approve(source.retryDraft("a", 5, START, AUTHOR)));
        Task b = save(approve(source.retryDraft("b", 5, START, AUTHOR)));
        jdbc.sql("UPDATE message_task SET retry_origin = NULL, retry_ref = NULL").update();
        // Both readers see an incomplete legacy index. Force both past the last history check.
        var barrier = new CyclicBarrier(2);
        var concurrent = new TaskStore(jdbc, json) {
            @Override
            String write(Object task) {
                try {
                    barrier.await(10, TimeUnit.SECONDS);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                return super.write(task);
            }
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> concurrent.replaceIfCurrent(a.apply(DISPATCH, 4, "", DUE, AUTHOR), 4));
            var second = pool.submit(() -> concurrent.replaceIfCurrent(b.apply(DISPATCH, 4, "", DUE, AUTHOR), 4));
            assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(true, false);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.sql("SELECT COUNT(*) FROM message_task WHERE retry_sent_for = 'source'")
                .query(Integer.class).single()).isOne();
        worker.run(null);
        assertThat(store.diagnostics().items()).extracting(SnapshotIsolation.Item::code)
                .containsExactly(RETRY_HISTORY_CONFLICT);
    }

    @Test
    void aBrokenPredecessorLinkBlocksAnOtherwiseValidRetry() {
        Task source = source("source");
        Task first = save(source.retryDraft("first", 5, START, AUTHOR).apply(CANCEL, 1, "", START, AUTHOR));
        Task plan = save(approve(first.reapply("plan", source, 2, 1, START, AUTHOR)).schedule(4, DUE, START, AUTHOR));
        restore(plan, json.<ObjectNode>valueToTree(plan).put("previousAttemptId", "missing"));
        worker.run(null);
        worker.tick();
        assertThat(store.diagnostics().items()).containsExactly(new SnapshotIsolation.Item(plan.id(), RETRY_HISTORY_CONFLICT));
        assertThat(worker.snapshot().dispatched()).isZero();
        restore(plan, json.valueToTree(plan));
        store.recheckIsolated();
        worker.tick();
        assertThat(store.checked(plan.id()).status()).isEqualTo(COMPLETED);
        assertThat(jdbc.sql("SELECT retry_sent_for FROM message_task WHERE task_id='plan'").query(String.class).single())
                .isEqualTo(source.id());
    }

    @Test
    void legacyActorsAndAWithdrawnOrHeldSchedulePreserveTheOriginalApprovals() {
        Task legacy = save(approve(draft("legacy", "arrival")).schedule(4, DUE, START, AUTHOR));
        ObjectNode unknown = json.valueToTree(legacy);
        unknown.path("events").forEach(e -> ((ObjectNode) e).remove("actor"));
        restore(legacy, unknown);
        Task held = approve(draft("resumed", "exhibition"))
                .schedule(4, DUE, START, AUTHOR).apply(UNSCHEDULE, 5, "", START, AUTHOR)
                .schedule(6, DUE, START, AUTHOR).processDue(DUE.plusSeconds(1801));
        Instant now = DUE.plusSeconds(1802);
        var resumed = save(held.apply(RELEASE, 8, "", now, AUTHOR).schedule(9, now.plusSeconds(1), now, AUTHOR));
        worker.run(null);
        worker.tick();
        new ScheduledDelivery(store, Clock.fixed(now.plusSeconds(1), ZoneOffset.UTC)).tick();
        assertThat(store.diagnostics().items()).isEmpty();
        assertThat(store.checked(legacy.id()).status()).isEqualTo(COMPLETED);
        assertThat(store.checked(resumed.id()).status()).isEqualTo(COMPLETED);
    }

    @Test
    void terminalEvidenceIsReadableWithoutRequiringACompleteApprovalTrailOrParent() {
        Task source = source("source");
        Task retry = save(approve(source.retryDraft("retry", 5, START, AUTHOR)).apply(DISPATCH, 4, "", START, AUTHOR));
        ObjectNode data = json.valueToTree(retry);
        // Archive the parent, retaining the original retry's independently recorded source.
        jdbc.sql("DELETE FROM message_task WHERE task_id=?").param(source.id()).update();
        ((ArrayNode) data.get("events")).remove(3);
        restore(retry, data);
        worker.run(null);
        assertThat(store.diagnostics().items()).isEmpty();
        assertThat(store.checked(retry.id()).receipts()).isEqualTo(retry.receipts());
    }

    @Test
    void anIndexedReportWithActiveRetriesUsesASingleConnectionOutsideATransaction() {
        for (int i = 1; i <= 20; i++) save(source("source-" + i).retryDraft("retry-" + i, 5, START, AUTHOR));
        var reads = new AtomicInteger();
        var counted = new DelegatingDataSource(db) {
            @Override public Connection getConnection() throws SQLException {
                reads.incrementAndGet();
                return super.getConnection();
            }
        };
        var client = JdbcClient.create(counted);
        var report = TestApis.workbench(new TaskStore(client, json), client, CLOCK).report(null).getBody();
        assertThat(report.total().tasks).isEqualTo(20);
        assertThat(report.isolated()).isZero();
        assertThat(reads).hasValue(1);
    }
}
