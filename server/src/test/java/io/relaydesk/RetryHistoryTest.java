package io.relaydesk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import static io.relaydesk.SnapshotIsolation.Code.*;
import static io.relaydesk.domain.Action.*;
import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.Status.COMPLETED;
import static org.assertj.core.api.Assertions.*;

class RetryHistoryTest {
    private static final Instant START = Instant.parse("2099-12-30T12:00:00Z");
    private static final Instant DUE = START.plusSeconds(60);
    private static final Clock CLOCK = Clock.fixed(DUE.plusSeconds(299), ZoneOffset.UTC);
    private final EmbeddedDatabase db = new EmbeddedDatabaseBuilder().generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2).addScript("classpath:schema.sql").build();
    private final JdbcClient jdbc = JdbcClient.create(db);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final TaskStore store = new TaskStore(jdbc, json);
    private final ScheduledDelivery worker = new ScheduledDelivery(store, CLOCK);
    private final TaskApi api = TestApis.tasks(store, Clock.fixed(START, ZoneOffset.UTC));
    private final HttpHeaders author = new HttpHeaders();

    @AfterEach
    void shutdown() {
        db.shutdown();
    }

    private Task approved(Task task) {
        return task.apply(SUBMIT, 1, "", START, AUTHOR).apply(APPROVE, 2, "", START, REVIEWER)
                .apply(CONFIRM, 3, "", START, VERIFIER);
    }

    private Task source(String id) {
        author.set("X-Relay-Actor", "AUTHOR");
        Task draft = Task.create(id, "重试记录", TemplateCatalog.require("arrival"),
                List.of("demo-010", "demo-020"), START, AUTHOR);
        return store.insert(id, "{}", approved(draft).apply(DISPATCH, 4, "", START, AUTHOR)).task();
    }

    private Task firstPlan(Task source) {
        Task retry = api.retryDraft(source.id(), new TaskCommands.SourceVersion(5L), author).getBody();
        return store.replace(approved(retry).schedule(4, DUE, START, AUTHOR), 1);
    }

    private Task successor(Task first) {
        store.replace(first.apply(CANCEL, 5, "", START, AUTHOR), 5);
        return api.reapply(first.id(), new TaskCommands.Reapply(6L, 1), author).getBody();
    }

    private void legacy() {
        jdbc.sql("UPDATE message_task SET retry_ref=NULL, retry_sent_for=NULL, retry_origin=NULL").update();
    }

    @Test
    void restoreReferencesBeforeCheckingTheLatestPlanEvenAtTheDelayBoundary() {
        Task first = firstPlan(source("original"));
        Task latest = successor(first);
        Task plan = store.replace(approved(latest).schedule(4, DUE, START, AUTHOR), 1);
        legacy();
        worker.dispatchWhenReady();
        assertThat(worker.snapshot().dispatched()).isZero();
        worker.run(null);
        assertThat(store.diagnostics().items()).isEmpty();
        worker.dispatchWhenReady();
        assertThat(store.checked(plan.id())).isEqualTo(plan.dispatchDue(CLOCK.instant()));
        assertThat(worker.snapshot().dispatched()).isOne();
        worker.run(null);
        worker.dispatchWhenReady();
        assertThat(worker.snapshot().dispatched()).isOne();
    }

    @ParameterizedTest
    @ValueSource(strings = {"scheduled", "completed", "version", "unreadable"})
    void aRolledBackPlanCannotHideASuccessorWithMissingProjection(String condition) {
        Task first = firstPlan(source("original"));
        Task latest = approved(successor(first));
        Task next = store.replace(condition.equals("scheduled")
                ? latest.schedule(4, DUE.plusSeconds(600), START, AUTHOR)
                : latest.apply(DISPATCH, 4, "", START, AUTHOR), 1);
        legacy();
        jdbc.sql("UPDATE message_task SET snapshot=?, revision=?, scheduled_at=? WHERE task_id=?")
                .params(store.write(first), first.version(), DUE.atOffset(ZoneOffset.UTC), first.id()).update();
        if (condition.equals("version")) {
            jdbc.sql("UPDATE message_task SET revision=revision+1 WHERE task_id=?").param(next.id()).update();
        } else if (condition.equals("unreadable")) {
            jdbc.sql("UPDATE message_task SET snapshot='null' WHERE task_id=?").param(next.id()).update();
        }
        worker.run(null);
        worker.dispatchWhenReady();
        assertThat(store.diagnostics().items()).contains(new SnapshotIsolation.Item(first.id(), RETRY_HISTORY_CONFLICT));
        assertThat(worker.snapshot().dispatched()).isZero();
        if (!condition.equals("scheduled")) {
            jdbc.sql("UPDATE message_task SET snapshot=?, revision=? WHERE task_id=?")
                    .params(store.write(next), next.version(), next.id()).update();
            store.recheckIsolated();
            worker.dispatchWhenReady();
            assertThat(worker.snapshot().dispatched()).isZero();
            assertThat(store.checked(next.id())).isEqualTo(next);
            assertThat(jdbc.sql("SELECT task_id FROM message_task WHERE retry_sent_for='original'")
                    .query(String.class).single()).isEqualTo(next.id());
            assertThat(TestApis.workbench(store, jdbc, CLOCK).report(null).getBody().retry().tasks).isOne();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrong-source", "cancelled"})
    void recordedRetryCannotBecomeUnsentOrBeAttributedToAnotherOriginal(String fault) {
        Task source = source("original");
        source("other");
        Task approved = approved(source.retryDraft("retry", 5, START, AUTHOR));
        Task done = approved.apply(DISPATCH, 4, "", START, AUTHOR);
        store.insert("retry:original", "{}", done);
        ObjectNode altered = fault.equals("wrong-source")
                ? json.<ObjectNode>valueToTree(done).put("sourceTaskId", "other")
                : json.valueToTree(approved.apply(CANCEL, 4, "", START, AUTHOR));
        jdbc.sql("UPDATE message_task SET snapshot=? WHERE task_id='retry'").param(altered.toString()).update();
        worker.run(null);
        store.auditProjections(null);
        boolean wrongSource = fault.equals("wrong-source");
        assertThat(store.diagnostics().items()).containsExactly(new SnapshotIsolation.Item("retry",
                RETRY_HISTORY_CONFLICT, wrongSource ? List.of("original", "other") : List.of()));
        var report = TestApis.workbench(store, jdbc, CLOCK).report(null).getBody();
        assertThat(report.isolated()).isOne();
        assertThat(report.retry().tasks).isZero();
        assertThat(report.unresolved()).extracting(DeliveryReport.Outstanding::remaining).containsExactly(2, 2);
        assertThat(jdbc.sql("SELECT snapshot FROM message_task WHERE task_id='retry'").query(String.class).single())
                .isEqualTo(altered.toString());
        if (wrongSource) {
            assertThatThrownBy(() -> api.retryDraft("other", new TaskCommands.SourceVersion(5L), author))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("重试历史冲突");
            assertThat(jdbc.sql("SELECT COUNT(*) FROM message_task").query(Integer.class).single()).isEqualTo(3);
            firstPlan(source("unrelated"));
            worker.dispatchWhenReady();
            assertThat(worker.snapshot().dispatched()).isOne();
            jdbc.sql("UPDATE message_task SET snapshot=? WHERE task_id='retry'").param(store.write(done)).update();
            store.recheckIsolated();
            assertThat(store.diagnostics().items()).isEmpty();
            assertThat(api.retryDraft("other", new TaskCommands.SourceVersion(5L), author).getStatusCode().value())
                    .isEqualTo(201);
        }
    }

    @Test
    void aConflictingReceiptAlsoPausesAnExistingPlanOnTheSecondOriginal() {
        Task first = source("original");
        Task plan = firstPlan(source("other"));
        Task done = approved(first.retryDraft("retry", 5, START, AUTHOR)).apply(DISPATCH, 4, "", START, AUTHOR);
        store.insert("retry:original", "{}", done);
        var changed = json.<ObjectNode>valueToTree(done).put("sourceTaskId", "other");
        jdbc.sql("UPDATE message_task SET snapshot=? WHERE task_id='retry'").param(changed.toString()).update();
        worker.run(null);
        worker.dispatchWhenReady();
        assertThat(worker.snapshot().dispatched()).isZero();
        assertThat(store.checked(plan.id())).isEqualTo(plan);
        jdbc.sql("UPDATE message_task SET snapshot=? WHERE task_id='retry'").param(store.write(done)).update();
        store.recheckIsolated();
        worker.dispatchWhenReady();
        assertThat(store.checked(plan.id()).status()).isEqualTo(COMPLETED);
    }

    @Test
    void incompatibleCancelledRetryIsDiagnosedBeforeCreatingItsSuccessor() {
        Task first = firstPlan(source("original"));
        Task prior = store.replace(first.apply(CANCEL, 5, "", START, AUTHOR), 5);
        var changed = json.<ObjectNode>valueToTree(prior).put("content", "与原文不符");
        jdbc.sql("UPDATE message_task SET snapshot=? WHERE task_id=?").params(changed.toString(), prior.id()).update();
        worker.run(null);
        assertThat(store.diagnostics().items()).containsExactly(new SnapshotIsolation.Item(prior.id(), RETRY_SOURCE_MISMATCH));
        assertThat(TestApis.workbench(store, jdbc, CLOCK).report(null).getBody().unresolved().get(0).followUp())
                .isEqualTo("请先核对隔离记录");
        assertThatThrownBy(() -> api.reapply(prior.id(), new TaskCommands.Reapply(6L, 1), author))
                .isInstanceOf(SnapshotIsolation.IsolatedTask.class);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM message_task").query(Integer.class).single()).isEqualTo(2);
        jdbc.sql("UPDATE message_task SET snapshot=? WHERE task_id=?").params(store.write(prior), prior.id()).update();
        store.recheckIsolated();
        var created = api.reapply(prior.id(), new TaskCommands.Reapply(6L, 1), author);
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        assertThat(store.checked(created.getBody().id())).isEqualTo(created.getBody());
        assertThat(api.reapply(prior.id(), new TaskCommands.Reapply(6L, 1), author).getBody()).isEqualTo(created.getBody());
    }

    @Test
    void longHistoryIsDecodedOnceAndRecheckedWhenTheSnapshotChangesWithoutAVersionBump() {
        Task source = source("original");
        Task next = source.retryDraft("first", 5, START, AUTHOR);
        for (int i = 1; i <= 500; i++) {
            Task previous = next.apply(CANCEL, 1, "", START, AUTHOR);
            store.insert(previous.id(), "{}", previous);
            next = previous.reapply("next-" + i, source, 2, i, START, AUTHOR);
        }
        Task latest = store.insert("newest", "{}", approved(next)).task();
        AtomicInteger reads = new AtomicInteger();
        var counted = new ObjectMapper() {
            @Override
            public <T> T readValue(String input, Class<T> type) throws JsonProcessingException {
                if (type == Task.class) reads.incrementAndGet();
                return super.readValue(input, type);
            }
        }.findAndRegisterModules();
        var live = new TaskStore(jdbc, counted);
        assertThat(live.family(latest.id())).hasSize(502);
        assertThat(reads.getAndSet(0)).isLessThanOrEqualTo(502);
        assertThat(live.checked(latest.id())).isEqualTo(latest);
        assertThat(reads.getAndSet(0)).isLessThanOrEqualTo(2);
        String old = jdbc.sql("SELECT snapshot FROM message_task WHERE task_id='first'").query(String.class).single();
        jdbc.sql("UPDATE message_task SET snapshot='null' WHERE task_id='first'").update();
        Task done = latest.apply(DISPATCH, 4, "", START, AUTHOR);
        assertThat(live.replaceIfCurrent(done, 4)).isFalse();
        jdbc.sql("UPDATE message_task SET snapshot=? WHERE task_id='first'").param(old).update();
        reads.set(0);
        assertThat(live.replaceIfCurrent(done, 4)).isTrue();
        assertThat(reads.get()).isLessThanOrEqualTo(2);
        assertThat(live.checked(done.id()).status()).isEqualTo(COMPLETED);
    }
}
