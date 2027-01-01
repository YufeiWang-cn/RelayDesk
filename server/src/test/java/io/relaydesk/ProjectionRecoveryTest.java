package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.LinkedMultiValueMap;

import static io.relaydesk.domain.Action.*;
import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.Status.COMPLETED;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ProjectionRecoveryTest {
    private static final Instant DUE = Instant.parse("2099-12-30T23:59:00Z");
    private static final Clock CLOCK = Clock.fixed(DUE.plusSeconds(299), ZoneOffset.UTC);
    private final EmbeddedDatabase db = new EmbeddedDatabaseBuilder().generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2).addScript("classpath:schema.sql").build();
    private final JdbcTemplate sql = new JdbcTemplate(db);
    private final JdbcClient jdbc = JdbcClient.create(db);
    private final TaskStore store = new TaskStore(jdbc, new ObjectMapper().findAndRegisterModules());
    private final ScheduledDelivery worker = new ScheduledDelivery(store, CLOCK);
    private final WorkbenchApi api = TestApis.workbench(store, jdbc, CLOCK);

    @AfterEach
    void shutdown() {
        db.shutdown();
    }

    private Task draft(String id) {
        return Task.create(id, "提醒", TemplateCatalog.require("arrival"),
                List.of("demo-007", "demo-010", "demo-020"), DUE.minusSeconds(30), AUTHOR);
    }

    private Task approve(Task task) {
        Instant start = task.createdAt();
        return task.apply(SUBMIT, 1, "", start, AUTHOR).apply(APPROVE, 2, "", start, REVIEWER)
                .apply(CONFIRM, 3, "", start, VERIFIER);
    }

    private Task save(Task task) {
        return store.insert(task.id(), "{}", task).task();
    }

    @ParameterizedTest
    @ValueSource(strings = {"TRUE", "NULL"})
    void reportsUseSnapshotEvenIfTheStageIsWrongAndTheCandidateIsMissing(String flag) {
        Task source = save(approve(draft("source")).apply(DISPATCH, 4, "", DUE, AUTHOR));
        save(approve(source.retryDraft("retry", 5, DUE, AUTHOR)).apply(DISPATCH, 4, "", DUE, AUTHOR));
        sql.update("UPDATE message_task SET summary_stage='APPROVED', report_candidate=" + flag + " WHERE task_id='source'");
        String reportBefore = store.reportToken();
        var report = api.report(null).getBody();
        assertThat(report.total().tasks).isOne();
        assertThat(report.retry().tasks).isOne();
        assertThat(report.total().remaining).isOne();
        assertThat(report.unresolved().get(0).recipients()).containsExactly("demo-020");
        store.recheckIsolated();
        assertThat(store.reportToken()).isNotEqualTo(reportBefore);
        assertThat(api.page(new LinkedMultiValueMap<>()).getBody().completed()).isEqualTo(2);
    }

    @Test
    void missingRetryOriginCannotEnableAnotherAttemptAndIsRepairedWithoutAReportRead() {
        Task source = save(approve(draft("source")).apply(DISPATCH, 4, "", DUE, AUTHOR));
        save(source.retryDraft("retry", 5, DUE, AUTHOR));
        worker.run(null);
        sql.update("UPDATE message_task SET retry_origin=NULL WHERE task_id='retry'");
        assertThat(api.report(null).getBody().unresolved().get(0).followUp()).isEqualTo("已有重试申请");
        store.recheckIsolated();
        assertThat(store.family("source")).extracting(Task::id).containsExactly("source", "retry");

        sql.update("UPDATE message_task SET retry_origin=NULL, report_candidate=FALSE WHERE task_id='retry'");
        var old = store.reportToken();
        worker.auditProjections();
        assertThat(store.reportToken()).isNotEqualTo(old);
        assertThat(store.family("source")).extracting(Task::id).containsExactly("source", "retry");
        assertThat(api.report(null).getBody().unresolved().get(0).followUp()).isEqualTo("已有重试申请");
    }

    @Test
    void auditMovesThroughBoundedSlicesEvenWithNewArrivalsAndSkipsKnownIssues() {
        save(draft("old"));
        for (int i = 0; i < TaskStore.BATCH_SIZE; i++) save(draft("recent-" + i));
        worker.run(null);
        var original = store.changeToken();
        worker.auditProjections();
        assertThat(store.changeToken()).isEqualTo(original);
        sql.update("UPDATE message_task SET snapshot='null' WHERE task_id='old'");
        for (int i = 0; i < TaskStore.BATCH_SIZE; i++) save(draft("new-" + i));
        worker.auditProjections();
        assertThat(store.diagnostics().items()).containsExactly(
                new SnapshotIsolation.Item("old", SnapshotIsolation.Code.UNREADABLE_SNAPSHOT));
        var after = store.changeToken();
        worker.auditProjections();
        assertThat(store.changeToken()).isEqualTo(after);
    }

    @Test
    void repairedSnapshotStaysInaccessibleUntilIndexesAreRestoredAcrossAllEndpoints() throws Exception {
        Task source = save(approve(draft("source")).apply(DISPATCH, 4, "", DUE, AUTHOR));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(api, TestApis.tasks(store, CLOCK), new ReceiptExport(store))
                .setControllerAdvice(new ApiErrors()).build();
        sql.update("UPDATE message_task SET snapshot='null' WHERE task_id='source'");
        worker.run(null);
        sql.update("UPDATE message_task SET snapshot=? WHERE task_id='source'", store.write(source));
        assertThat(store.listing().isolatedCount()).isOne();
        assertThat(store.page(10, null).tasks()).isEmpty();
        assertThatThrownBy(() -> store.replay("source", "{}")).isInstanceOf(SnapshotIsolation.IsolatedTask.class);
        for (var request : List.of(get("/api/tasks/source"), get("/api/tasks/source/family"),
                get("/api/tasks/source/receipts.csv"), post("/api/tasks/source/retry-draft")
                        .header("X-Relay-Actor", "AUTHOR").contentType(APPLICATION_JSON).content("{\"version\":5}"))) {
            mvc.perform(request).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("TASK_ISOLATED"));
        }
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM message_task", Integer.class)).isOne();
        mvc.perform(get("/api/tasks").header("X-Relay-View", "summary")).andExpect(jsonPath("$.isolated").value(1));
        mvc.perform(get("/api/delivery-report")).andExpect(jsonPath("$.isolated").value(1))
                .andExpect(jsonPath("$.total.tasks").value(0));
        mvc.perform(get("/api/task-diagnostics")).andExpect(jsonPath("$.isolatedCount").value(1));

        store.recheckIsolated();
        mvc.perform(get("/api/tasks/source/family")).andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value("source"));
        mvc.perform(get("/api/tasks").header("X-Relay-View", "summary")).andExpect(jsonPath("$.isolated").value(0));
        mvc.perform(get("/api/delivery-report")).andExpect(jsonPath("$.total.tasks").value(1));
        mvc.perform(get("/api/task-diagnostics")).andExpect(jsonPath("$.isolatedCount").value(0));
        mvc.perform(post("/api/tasks/source/retry-draft").header("X-Relay-Actor", "AUTHOR")
                .contentType(APPLICATION_JSON).content("{\"version\":5}")).andExpect(status().isCreated());
    }

    @Test
    void aVerifiedTimerCanRunBeforeTheFiveSecondRecheckWhenOnlyTheSummaryFailed() {
        Task plan = save(approve(draft("plan")).schedule(4, DUE, DUE.minusSeconds(30), AUTHOR));
        failBackfill();
        assertThat(store.backlog(CLOCK.instant())).isEqualTo(new TaskStore.Backlog(1, 299_000, 0));
        assertThat(store.diagnostics().items()).containsExactly(
                new SnapshotIsolation.Item("plan", SnapshotIsolation.Code.SUMMARY_WRITE_FAILED));
        assertThatThrownBy(() -> store.checked("plan")).isInstanceOf(SnapshotIsolation.IsolatedTask.class);
        assertThatThrownBy(() -> store.replace(plan.apply(CANCEL, 5, "", DUE, AUTHOR), 5))
                .isInstanceOf(IllegalStateException.class);
        worker.tick();
        worker.tick();
        assertThat(store.checked("plan")).isEqualTo(plan.dispatchDue(CLOCK.instant()));
        assertThat(worker.snapshot().dispatched()).isOne();
        assertThat(store.diagnostics().isolatedCount()).isZero();
        assertThat(store.backlog(CLOCK.instant()).dueChecks()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void mismatchedTimerNeverTakesTheSummaryOnlyPathWhetherChangedBeforeOrAfterValidation(boolean before) {
        save(approve(draft("plan")).schedule(4, DUE, DUE.minusSeconds(30), AUTHOR));
        var earlier = DUE.minusSeconds(20).atOffset(ZoneOffset.UTC);
        if (before) sql.update("UPDATE message_task SET scheduled_at=?", earlier);
        failBackfill();
        if (!before) sql.update("UPDATE message_task SET scheduled_at=?", earlier);
        worker.tick();
        assertThat(worker.snapshot().dispatched()).isZero();
        assertThat(store.backlog(CLOCK.instant()).isolatedDueChecks()).isOne();
        store.recheckIsolated();
        assertThat(store.dueIds(DUE.minusNanos(1))).isEmpty();
        worker.tick();
        assertThat(store.checked("plan").status()).isEqualTo(COMPLETED);
    }

    private void failBackfill() {
        sql.update("UPDATE message_task SET summary_stage=NULL");
        sql.execute("ALTER TABLE message_task ADD CONSTRAINT block_stage CHECK (summary_stage IS NULL)");
        worker.run(null);
        assertThat(worker.snapshot().restoreFailures()).isOne();
        sql.execute("ALTER TABLE message_task DROP CONSTRAINT block_stage");
    }
}
