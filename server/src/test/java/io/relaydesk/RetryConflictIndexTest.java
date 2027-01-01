package io.relaydesk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import static io.relaydesk.domain.Action.*;
import static io.relaydesk.domain.Actor.*;
import static org.assertj.core.api.Assertions.*;

class RetryConflictIndexTest {
    private static final Instant NOW = Instant.parse("2099-12-30T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private final EmbeddedDatabase db = new EmbeddedDatabaseBuilder().generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2).addScript("classpath:schema.sql").build();
    private final JdbcClient jdbc = JdbcClient.create(db);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final TaskStore store = new TaskStore(jdbc, json);
    private final RetryHistory history = new RetryHistory(jdbc, json);

    @AfterEach
    void shutdown() {
        db.shutdown();
    }

    private Task approved(Task task) {
        return task.apply(SUBMIT, 1, "", NOW, AUTHOR).apply(APPROVE, 2, "", NOW, REVIEWER)
                .apply(CONFIRM, 3, "", NOW, VERIFIER);
    }

    private Task original(String id) {
        var draft = Task.create(id, id, TemplateCatalog.require("arrival"), List.of("demo-010"), NOW, AUTHOR);
        return store.insert(id, "{}", approved(draft).apply(DISPATCH, 4, "", NOW, AUTHOR)).task();
    }

    @Test
    void startupBackfillsAnExistingConflictAndSameCodeRepairsReplaceItsOrigin() {
        var first = original("first");
        var second = original("second");
        original("third");
        var completed = approved(first.retryDraft("retry", 5, NOW, AUTHOR)).apply(DISPATCH, 4, "", NOW, AUTHOR);
        store.insert("retry:first", "{}", completed);
        var snapshot = json.<ObjectNode>valueToTree(completed).put("sourceTaskId", "second");
        jdbc.sql("""
                UPDATE message_task SET snapshot=?, summary_stage=NULL, summary_issue='RETRY_HISTORY_CONFLICT'
                WHERE task_id='retry'
                """).param(snapshot.toString()).update();

        new ScheduledDelivery(store, CLOCK).run(null);
        assertThat(history.disputed("first")).isTrue();
        assertThat(history.disputed("second")).isTrue();
        assertThat(history.disputed("third")).isFalse();
        var next = second.retryDraft("new", 5, NOW, AUTHOR);
        assertThatThrownBy(() -> store.insertApplication("retry:second", "{}", next, second))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("重试历史冲突");

        var previous = new ArrayList<TaskStore.IndexedTask>();
        store.forEachIndexedTask(previous::add);
        snapshot.put("sourceTaskId", "third");
        jdbc.sql("UPDATE message_task SET snapshot=? WHERE task_id='retry'").param(snapshot.toString()).update();
        store.recheckIsolated();
        assertThat(history.disputed("first")).isTrue();
        assertThat(history.disputed("second")).isFalse();
        assertThat(history.disputed("third")).isTrue();
        assertThat(store.insertApplication("retry:second", "{}", next, second).created()).isTrue();

        jdbc.sql("UPDATE message_task SET snapshot=? WHERE task_id='retry'").param(store.write(completed)).update();
        store.recheckIsolated();
        // A late worker still holding the bad snapshot cannot republish its stale lookup key.
        assertThatThrownBy(() -> store.reconcileDueTime(previous.get(0)))
                .isInstanceOf(SnapshotIsolation.IsolatedTask.class);
        assertThat(history.disputed("first")).isFalse();
        assertThat(history.disputed("second")).isFalse();
        assertThat(history.disputed("third")).isFalse();
        assertThat(jdbc.sql("SELECT COUNT(*) FROM message_task WHERE retry_conflict_source IS NOT NULL")
                .query(Integer.class).single()).isZero();
        assertThat(store.checked(completed.id())).isEqualTo(completed);
    }

    @Test
    void retryWritesSeekEachOriginWithoutDecodingUnrelatedConflicts() {
        jdbc.sql("""
                INSERT INTO message_task(task_id, request_key, request_body, revision, snapshot, summary_issue,
                                         retry_ref, retry_sent_for, retry_conflict_source)
                SELECT 'retry-'||x, 'r-'||x, '{}', 1, '{"sourceTaskId":"payload-'||x||'"}',
                       'RETRY_HISTORY_CONFLICT', 'origin-'||x, 'claim-'||x, 'payload-'||x
                FROM SYSTEM_RANGE(1, 1500)
                """).update();
        jdbc.sql("ANALYZE").update();
        var reads = new AtomicInteger();
        var mapper = new ObjectMapper() {
            @Override
            public JsonNode readTree(String content) throws JsonProcessingException {
                reads.incrementAndGet();
                return super.readTree(content);
            }
        }.findAndRegisterModules();
        var statements = new ArrayList<String>();
        JdbcClient observed = sql -> {
            statements.add(sql);
            return jdbc.sql(sql);
        };
        var monitor = new RetryHistory(observed, mapper);
        assertThat(monitor.disputed("origin-10")).isTrue();
        assertThat(monitor.disputed("claim-20")).isTrue();
        assertThat(monitor.disputed("payload-30")).isTrue();
        String probe = statements.get(0);
        assertThat(probe).doesNotContainIgnoringCase("snapshot");
        for (String id : List.of("healthy", "origin-10", "claim-20", "payload-30")) {
            String plan = jdbc.sql("EXPLAIN ANALYZE " + probe).params(id, id, id).query(String.class).single();
            var scans = Pattern.compile("scanCount: (\\d+)").matcher(plan);
            assertThat(scans.find()).as(plan).isTrue();
            do {
                assertThat(Integer.parseInt(scans.group(1))).as(plan).isLessThanOrEqualTo(2);
            } while (scans.find());
        }

        Task source = original("healthy");
        var live = new TaskStore(observed, mapper);
        statements.clear();
        Task draft = source.retryDraft("new", 5, NOW, AUTHOR);
        assertThat(live.insertApplication("retry:healthy", "{}", draft, source).created()).isTrue();
        Task ready = live.replace(approved(draft), 1);
        assertThat(live.replaceIfCurrent(ready.apply(DISPATCH, 4, "", NOW, AUTHOR), 4)).isTrue();
        assertThat(statements.stream().filter(probe::equals)).hasSize(2);
        assertThat(reads).hasValue(0);
    }

    private Task conflictingReceipt(String first, String other, boolean legacy) {
        Task source = original(first);
        Task done = approved(source.retryDraft("retry-" + first, 5, NOW, AUTHOR))
                .apply(DISPATCH, 4, "", NOW, AUTHOR);
        store.insert("retry:" + first, "{}", done);
        var changed = json.<ObjectNode>valueToTree(done).put("sourceTaskId", other);
        jdbc.sql("UPDATE message_task SET snapshot=? WHERE task_id=?")
                .params(changed.toString(), done.id()).update();
        if (legacy) jdbc.sql("""
                UPDATE message_task SET summary_stage=NULL, summary_issue='RETRY_HISTORY_CONFLICT' WHERE task_id=?
                """).param(done.id()).update();
        return done;
    }

    private void restore(Task done) {
        jdbc.sql("UPDATE message_task SET snapshot=? WHERE task_id=?")
                .params(store.write(done), done.id()).update();
    }

    private void rejectConflictIndexWrites() {
        jdbc.sql("ALTER TABLE message_task ADD CONSTRAINT unavailable CHECK (retry_conflict_source IS NULL)").update();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedConflictWriteBlocksBothOriginsUntilRepairButLeavesOtherWritesAvailable(boolean legacy) {
        Task second = original("second");
        Task normal = original("normal");
        Task done = conflictingReceipt("first", second.id(), legacy);
        rejectConflictIndexWrites();
        var worker = new ScheduledDelivery(store, CLOCK);
        worker.run(null);
        assertThat(worker.snapshot().restoreFailures()).isOne();
        Task retry = second.retryDraft("later", 5, NOW, AUTHOR);
        assertThatThrownBy(() -> store.insertApplication("retry:second", "{}", retry, second))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("重试历史冲突");
        Task healthy = normal.retryDraft("healthy", 5, NOW, AUTHOR);
        assertThat(store.insertApplication("retry:normal", "{}", healthy, normal).created()).isTrue();
        Task ready = store.replace(approved(healthy), 1);
        assertThat(store.replaceIfCurrent(ready.apply(DISPATCH, 4, "", NOW, AUTHOR), 4)).isTrue();

        worker.recheckIsolated();
        assertThatThrownBy(() -> store.insertApplication("retry:second", "{}", retry, second))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("重试历史冲突");
        restore(done);
        worker.recheckIsolated();
        assertThat(store.diagnostics().items()).isEmpty();
        assertThat(store.insertApplication("retry:second", "{}", retry, second).created()).isTrue();
    }

    @Test
    void anExistingPlanStaysBlockedUntilEveryFailedConflictForItsOriginIsResolved() {
        Task second = original("second");
        Task plan = approved(second.retryDraft("plan", 5, NOW, AUTHOR));
        store.insert("retry:second", "{}", plan);
        Task first = conflictingReceipt("first", second.id(), true);
        Task third = conflictingReceipt("third", second.id(), false);
        rejectConflictIndexWrites();
        new ScheduledDelivery(store, CLOCK).run(null);
        Task completed = plan.apply(DISPATCH, 4, "", NOW, AUTHOR);
        assertThat(store.replaceIfCurrent(completed, 4)).isFalse();
        restore(first);
        store.recheckIsolated();
        assertThat(store.replaceIfCurrent(completed, 4)).isFalse();
        jdbc.sql("ALTER TABLE message_task DROP CONSTRAINT unavailable").update();
        store.recheckIsolated();
        assertThat(history.disputed(second.id())).isTrue();
        assertThat(store.replaceIfCurrent(completed, 4)).isFalse();
        restore(third);
        store.recheckIsolated();
        assertThat(history.disputed(second.id())).isFalse();
        assertThat(store.replaceIfCurrent(completed, 4)).isTrue();
    }

    @Test
    void aLateFailureCannotReblockAnOriginAfterAConcurrentRepair() {
        Task second = original("second");
        Task done = conflictingReceipt("first", second.id(), true);
        var shared = new AtomicReference<TaskStore>();
        var attempted = new AtomicBoolean();
        JdbcClient delayed = sql -> {
            if (sql.startsWith("UPDATE message_task SET summary_stage = NULL") && !attempted.getAndSet(true)) {
                restore(done);
                shared.get().recheckIsolated();
                throw new TransientDataAccessResourceException("late failure");
            }
            return jdbc.sql(sql);
        };
        shared.set(new TaskStore(delayed, json));
        new ScheduledDelivery(shared.get(), CLOCK).run(null);
        assertThat(attempted).isTrue();
        var retry = second.retryDraft("later", 5, NOW, AUTHOR);
        assertThat(shared.get().insertApplication("retry:second", "{}", retry, second).created()).isTrue();
    }

    @Test
    void allAutomaticMaintenanceWaitsForStartupAndApplicationReadiness() {
        var ready = new AtomicBoolean(true);
        var calls = new ArrayList<String>();
        var monitored = new TaskStore(jdbc, json) {
            @Override void recheckIsolated() { calls.add("isolated"); }
            @Override Long auditProjections(Long before) { calls.add("audit"); return null; }
            @Override void repairMissingTimers() { calls.add("timers"); }
        };
        var worker = new ScheduledDelivery(monitored, CLOCK, ready::get);
        Runnable run = () -> {
            worker.recheckIsolated();
            worker.auditProjections();
            worker.dispatchWhenReady();
        };
        run.run();
        assertThat(calls).isEmpty();
        ready.set(false);
        worker.run(null);
        run.run();
        assertThat(calls).isEmpty();
        ready.set(true);
        run.run();
        assertThat(calls).containsExactly("isolated", "audit", "timers");
    }
}
