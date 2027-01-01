package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.util.LinkedMultiValueMap;

import static io.relaydesk.domain.Action.*;
import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.Status.*;
import static org.assertj.core.api.Assertions.*;

class IndexRepairTest {
    private static final Instant DUE = Instant.parse("2099-12-30T23:59:00Z");
    private static final Instant START = DUE.minusSeconds(30);
    private static final Clock CLOCK = Clock.fixed(DUE.plusSeconds(299), ZoneOffset.UTC);
    private final EmbeddedDatabase db = new EmbeddedDatabaseBuilder().generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2).addScript("classpath:schema.sql").build();
    private final JdbcTemplate sql = new JdbcTemplate(db);
    private final JdbcClient jdbc = JdbcClient.create(db);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final TaskStore store = new TaskStore(jdbc, json);
    private final WorkbenchApi api = TestApis.workbench(store, jdbc, CLOCK);
    private final ScheduledDelivery worker = new ScheduledDelivery(store, CLOCK);

    @AfterEach
    void shutdown() {
        db.shutdown();
    }

    private Task draft(String id, String template) {
        return Task.create(id, id, TemplateCatalog.require(template), List.of("demo-007", "demo-010"), START, AUTHOR);
    }

    private Task approved(String id, String template) {
        return draft(id, template).apply(SUBMIT, 1, "", START, AUTHOR).apply(APPROVE, 2, "", START, REVIEWER)
                .apply(CONFIRM, 3, "", START, VERIFIER);
    }

    private Task save(Task task) {
        return store.insert(task.id(), "{}", task).task();
    }

    private WorkbenchQueries.Page page() {
        return api.page(new LinkedMultiValueMap<>()).getBody();
    }

    @Test
    void lateStartupFailureCannotUndoTheSuccessfulRecheckAtTheSameBusinessRevision() {
        Task original = save(draft("draft", "arrival"));
        sql.update("UPDATE message_task SET summary_stage=NULL");
        // Interleave on this thread at the exact write boundary, with no sleeps or worker timing assumptions.
        var interruptOnce = new AtomicBoolean(true);
        var shared = new AtomicReference<TaskStore>();
        JdbcClient delayed = statement -> {
            if (statement.startsWith("UPDATE message_task SET scheduled_at") && interruptOnce.getAndSet(false)) {
                shared.get().recheckIsolated();
                assertThat(page().all()).isOne();
                throw new TransientDataAccessResourceException("delayed startup failure");
            }
            return jdbc.sql(statement);
        };
        shared.set(new TaskStore(delayed, json));
        var startup = new ScheduledDelivery(shared.get(), CLOCK);
        startup.run(null);
        assertThat(startup.snapshot().restoreFailures()).isOne();
        assertThat(page().all()).isOne();
        assertThat(page().isolated()).isZero();
        assertThat(shared.get().checked(original.id())).isEqualTo(original);
    }

    @Test
    void staleProjectionCannotUndoMoreRecentRepairOrRestoreAChangedSnapshot() {
        Task first = save(approved("scheduled", "arrival").schedule(4, DUE, START, AUTHOR));
        sql.update("UPDATE message_task SET scheduled_at=NULL");
        var prior = new ArrayList<TaskStore.IndexedTask>();
        store.forEachIndexedTask(prior::add);
        Task later = approved("scheduled", "arrival").schedule(4, DUE.plusSeconds(600), START, AUTHOR);
        sql.update("UPDATE message_task SET snapshot=?", store.write(later));
        store.reconcileDueTime(prior.get(0));
        assertThat(store.dueIds(DUE)).isEmpty();
        store.recheckIsolated();
        String repaired = store.changeToken();
        store.reconcileDueTime(prior.get(0));
        assertThat(store.changeToken()).isEqualTo(repaired);
        assertThat(store.dueIds(DUE)).isEmpty();
        assertThat(store.dueIds(later.scheduledAt())).containsExactly(first.id());
        assertThat(store.checked(later.id())).isEqualTo(later);
    }

    @Test
    void aFreshQueueFindsPersistedIssuesPastAFullPageOfPermanentFailures() {
        Task original = save(draft("recoverable", "arrival"));
        sql.update("UPDATE message_task SET summary_issue='PROJECTION_FAILED', summary_stage=NULL");
        for (int i = 0; i < TaskStore.BATCH_SIZE; i++) {
            sql.update("""
                    INSERT INTO message_task(task_id, request_key, request_body, revision, snapshot, summary_issue)
                    VALUES (?, ?, '{}', 1, 'null', 'UNREADABLE_SNAPSHOT')
                    """, "bad-" + i, "bad-" + i);
        }
        // No startup scan, diagnostics or request for the ID to feed the process-local queue.
        for (int i = 0; i < 3; i++) store.recheckIsolated();
        assertThat(page().rows()).extracting(WorkbenchQueries.Summary::id).containsExactly(original.id());
        assertThat(page().isolated()).isEqualTo(TaskStore.BATCH_SIZE);
        assertThat(store.checked(original.id())).isEqualTo(original);
    }

    @Test
    void missingTimerKeepsPageUsableAndDispatchesInTheSameTickJustBeforeExpiry() {
        Task healthy = save(draft("good", "arrival"));
        Task due = save(approved("due", "arrival").schedule(4, DUE, START, AUTHOR));
        worker.run(null);
        sql.update("UPDATE message_task SET scheduled_at=NULL WHERE task_id='due'");
        var before = page();
        assertThat(before.rows()).extracting(WorkbenchQueries.Summary::id).containsExactly(healthy.id());
        assertThat(before.all()).isOne();
        assertThat(before.pending()).isOne();
        var params = new LinkedMultiValueMap<String, String>();
        params.set("stage", "SCHEDULED");
        assertThat(api.page(params).getBody().total()).isZero();
        worker.tick();
        worker.tick();
        assertThat(store.checked(due.id())).isEqualTo(due.dispatchDue(CLOCK.instant()));
        assertThat(worker.snapshot().dispatched()).isOne();
        assertThat(page().completed()).isOne();
        assertThat(page().pending()).isZero();
        assertThat(page().all()).isEqualTo(2);
    }

    @Test
    void missingTimersAreVerifiedWithoutUiReadsAndNeverForceAnEarlyOrInvalidSend() {
        Task future = save(approved("future", "arrival").schedule(4, DUE.plusSeconds(600), START, AUTHOR));
        save(approved("broken", "arrival").schedule(4, DUE, START, AUTHOR));
        Task late = save(approved("late", "arrival").schedule(4, DUE.minusSeconds(5), START, AUTHOR));
        sql.update("UPDATE message_task SET scheduled_at=NULL");
        sql.update("UPDATE message_task SET snapshot='null' WHERE task_id='broken'");
        worker.tick();
        assertThat(worker.snapshot().dispatched()).isZero();
        assertThat(store.checked(late.id()).status()).isEqualTo(EXPIRED);
        assertThat(store.checked(future.id())).isEqualTo(future);
        assertThat(store.dueIds(future.scheduledAt())).containsExactly(future.id());
        assertThat(page().isolated()).isOne();
        assertThat(page().pending()).isZero();
        assertThat(store.diagnostics().items()).containsExactly(
                new SnapshotIsolation.Item("broken", SnapshotIsolation.Code.UNREADABLE_SNAPSHOT));
    }

    @Test
    void holdingARecoveredTimerInvalidatesReportIsolationWithoutMakingItADelivery() {
        save(approved("hold", "weekly").schedule(4, DUE, START, AUTHOR));
        var delayed = new ScheduledDelivery(store, Clock.fixed(DUE.plusSeconds(7201), ZoneOffset.UTC));
        sql.update("UPDATE message_task SET summary_stage=NULL");
        sql.execute("ALTER TABLE message_task ADD CONSTRAINT block_stage CHECK (summary_stage IS NULL)");
        delayed.run(null);
        sql.execute("ALTER TABLE message_task DROP CONSTRAINT block_stage");
        var before = page();
        assertThat(api.report(null).getBody().isolated()).isOne();
        delayed.tick();
        var after = page();
        assertThat(after.rows()).extracting(WorkbenchQueries.Summary::status).containsExactly(ON_HOLD);
        assertThat(after.reportToken()).isNotEqualTo(before.reportToken());
        assertThat(api.report(null).getBody().isolated()).isZero();
        assertThat(api.report(null).getBody().total().tasks).isZero();
        assertThat(sql.queryForObject("SELECT report_candidate FROM message_task", Boolean.class)).isFalse();
    }

    @Test
    void malformedOriginHintsCannotInvalidateAHealthyPage() {
        Task healthy = save(draft("healthy", "arrival"));
        Task broken = save(draft("broken", "arrival"));
        sql.update("UPDATE message_task SET retry_origin = task_id WHERE task_id = ?", broken.id());
        assertThat(page().rows()).extracting(WorkbenchQueries.Summary::id).containsExactly(healthy.id());
        assertThat(page().pending()).isOne();
        store.auditProjections(null);
        assertThat(page().pending()).isZero();
        assertThat(page().all()).isEqualTo(2);
    }

    @Test
    void summariesIdentifyRetryAndRevisionOriginsIndependently() {
        Task source = save(approved("source", "arrival").apply(DISPATCH, 4, "", DUE, AUTHOR));
        save(source.retryDraft("retry", 5, DUE, AUTHOR));
        Task rejected = save(draft("rejected", "arrival").apply(SUBMIT, 1, "", START, AUTHOR)
                .apply(REJECT, 2, "核对名单", START, REVIEWER));
        save(rejected.revise("revision", 3, DUE, AUTHOR));
        assertThat(page().rows())
                .extracting(WorkbenchQueries.Summary::sourceTaskId, WorkbenchQueries.Summary::revisionOf)
                .containsExactly(tuple(null, rejected.id()),
                        tuple(null, null),
                        tuple(source.id(), null),
                        tuple(null, null));
    }
}
