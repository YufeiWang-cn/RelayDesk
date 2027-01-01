package io.relaydesk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Action;
import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import static io.relaydesk.domain.Actor.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class TaskPageTest {
    private static final int ROWS = 1000;
    private static final Instant DUE = Instant.parse("2099-01-03T08:30:45Z");
    private final EmbeddedDatabase db = new EmbeddedDatabaseBuilder().generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2).addScript("classpath:schema.sql").build();
    private final JdbcTemplate sql = new JdbcTemplate(db);
    private final JdbcClient jdbc = JdbcClient.create(db);
    private final CountingMapper mapper = new CountingMapper();
    private final TaskStore store = new TaskStore(jdbc, mapper);

    private static class CountingMapper extends ObjectMapper {
        int reads;

        CountingMapper() { findAndRegisterModules(); }

        @Override public <T> T readValue(String value, Class<T> type) throws JsonProcessingException {
            if (Task.class.equals(type)) reads++;
            return super.readValue(value, type);
        }
    }

    @AfterEach
    void shutdown() {
        db.shutdown();
    }

    // Sparse identities expose cursors derived from the page size instead of the last row.
    private static long seq(int number) {
        return number * 10L + 7;
    }

    private void seedRange(int first, int last) {
        Instant start = DUE.minusSeconds(30);
        sql.batchUpdate("""
                INSERT INTO message_task (seq, task_id, request_key, request_body, revision, snapshot)
                VALUES (?, ?, ?, '{}', ?, ?)
                """, IntStream.rangeClosed(first, last).boxed().toList(), TaskStore.BATCH_SIZE, (ps, number) -> {
            String id = "timer-" + number;
            Task task = Task.create(id, "分页检查", TemplateCatalog.require("arrival"), List.of("demo-007"), start, AUTHOR);
            // Omit scheduled_at from the insert to exercise startup recovery across batch boundaries.
            if (number == 1 || number == ROWS / 2 || number >= ROWS) {
                task = task.apply(Action.SUBMIT, 1, "", start, AUTHOR)
                        .apply(Action.APPROVE, 2, "", start, REVIEWER)
                        .apply(Action.CONFIRM, 3, "", start, VERIFIER)
                        .schedule(4, DUE, start, AUTHOR);
            }
            ps.setLong(1, seq(number));
            ps.setString(2, id);
            ps.setString(3, id);
            ps.setLong(4, task.version());
            ps.setString(5, store.write(task));
        });
    }

    @Test
    void aThousandRowsAreDecodedOnceEachDespiteAnInsertBetweenPages() {
        seedRange(1, ROWS);
        Long before = null;
        var seen = new ArrayList<String>();
        do {
            int previous = mapper.reads;
            var page = store.page(100, before);
            assertThat(page.tasks()).hasSize(100);
            assertThat(page.isolatedCount()).isZero();
            assertThat(mapper.reads - previous).isEqualTo(100);
            page.tasks().forEach(task -> seen.add(task.id()));
            if (before == null) seedRange(ROWS + 1, ROWS + 1);
            before = page.nextBefore();
            if (seen.size() == ROWS) assertThat(before).isNull();
            else assertThat(before).isEqualTo(seq(ROWS - seen.size() + 1));
        } while (before != null);

        assertThat(seen).containsExactlyElementsOf(
                IntStream.range(0, ROWS).mapToObj(i -> "timer-" + (ROWS - i)).toList());
        assertThat(mapper.reads).isEqualTo(ROWS);
        assertThat(store.page(1, null).tasks()).extracting(Task::id).containsExactly("timer-1001");
    }

    @Test
    void summaryPagesDoNotDecodeHistoryAndOneFamilyRequestReadsOnlyTheCurrentRecord() {
        seedRange(1, ROWS);
        Clock clock = Clock.fixed(DUE.minusSeconds(1), ZoneOffset.UTC);
        new ScheduledDelivery(store, clock).run(null);
        assertThat(mapper.reads).isEqualTo(ROWS);
        var api = TestApis.workbench(store, jdbc, clock);
        var params = new org.springframework.util.LinkedMultiValueMap<String, String>();
        var first = api.page(params).getBody();
        assertThat(first.total()).isEqualTo(ROWS);
        assertThat(first.rows()).hasSize(8);
        assertThat(first.rows().get(0).id()).isEqualTo("timer-1000");
        params.set("page", "125");
        var last = api.page(params).getBody();
        assertThat(last.rows().get(7).id()).isEqualTo("timer-1");
        assertThat(mapper.reads).isEqualTo(ROWS);
        assertThat(api.family("timer-1").getBody()).extracting(Task::id).containsExactly("timer-1");
        assertThat(mapper.reads).isEqualTo(ROWS + 1);
    }

    @Test
    void isolatedTimersDoNotUseTheFiveBatchBudgetAndRepairedRowsRejoinFromTheirSnapshot() {
        int capacity = TaskStore.BATCH_SIZE * ScheduledDelivery.MAX_BATCHES_PER_TICK;
        sql.batchUpdate("""
                INSERT INTO message_task (task_id, request_key, request_body, revision, snapshot, scheduled_at)
                VALUES (?, ?, '{}', 5, 'null', ?)
                """, IntStream.rangeClosed(1, capacity).boxed().toList(), TaskStore.BATCH_SIZE, (ps, n) -> {
            ps.setString(1, "bad-" + n);
            ps.setString(2, "bad-" + n);
            ps.setObject(3, DUE.minusSeconds(30).atOffset(ZoneOffset.UTC));
        });
        Instant start = DUE.minusSeconds(30);
        Task healthy = Task.create("healthy", "到站提醒", TemplateCatalog.require("arrival"), List.of("demo-007"),
                        start, AUTHOR).apply(Action.SUBMIT, 1, "", start, AUTHOR)
                .apply(Action.APPROVE, 2, "", start, REVIEWER).apply(Action.CONFIRM, 3, "", start, VERIFIER)
                .schedule(4, DUE, start, AUTHOR);
        store.insert(healthy.id(), "{}", healthy);
        Clock clock = Clock.fixed(DUE.plusSeconds(299), ZoneOffset.UTC);
        var worker = new ScheduledDelivery(store, clock);
        var scheduler = new SchedulerApi(store, worker, clock);
        // Discover the bad rows then rotate through them in the recovery queue.
        assertThat(store.listing().isolatedCount()).isEqualTo(capacity);
        for (int i = 0; i < ScheduledDelivery.MAX_BATCHES_PER_TICK; i++) store.recheckIsolated();
        assertThat(scheduler.health().dueChecks()).isOne();
        assertThat(scheduler.health().oldestDelayMillis()).isEqualTo(299_000);
        assertThat(scheduler.health().isolatedDueChecks()).isEqualTo(capacity);
        worker.drain(() -> 0L);
        assertThat(worker.snapshot().readFailures()).isZero();
        assertThat(store.checked("healthy")).isEqualTo(healthy.dispatchDue(clock.instant()));
        assertThat(scheduler.health().dueChecks()).isZero();

        String restored = "bad-" + capacity;
        sql.update("UPDATE message_task SET snapshot = ? WHERE task_id = ?",
                store.write(healthy).replace("healthy", restored), restored);
        store.recheckIsolated();
        assertThat(store.dueIds(DUE.minusNanos(1))).isEmpty();
        assertThat(store.dueIds(DUE)).containsExactly(restored);
        assertThat(scheduler.health().isolatedDueChecks()).isEqualTo(capacity - 1);
        worker.tick();
        assertThat(worker.snapshot().dispatched()).isEqualTo(2);
        assertThat(scheduler.health().dueChecks()).isZero();
    }

    @Test
    void recoveryContinuesPastBothInvalidOriginsAndPersistentWriteFailures() {
        seedRange(2, 4);
        String valid = sql.queryForObject("SELECT snapshot FROM message_task WHERE task_id='timer-2'", String.class);
        sql.update("UPDATE message_task SET snapshot='null' WHERE task_id='timer-2'");
        var bad = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(
                Task.create("timer-3", "旧申请", TemplateCatalog.require("arrival"), List.of("demo-007"), DUE, AUTHOR));
        bad.put("sourceTaskId", "x".repeat(41));
        sql.update("UPDATE message_task SET snapshot=? WHERE task_id='timer-3'", bad.toString());
        sql.execute("ALTER TABLE message_task ADD CONSTRAINT block_one CHECK (task_id <> 'timer-4' OR summary_stage IS NULL)");
        var clock = Clock.fixed(DUE, ZoneOffset.UTC);
        var worker = new ScheduledDelivery(store, clock);
        worker.run(null);
        assertThat(worker.snapshot().restoreFailures()).isEqualTo(3);
        sql.update("UPDATE message_task SET snapshot=? WHERE task_id='timer-2'", valid);
        var api = TestApis.workbench(store, jdbc, clock);
        var params = new org.springframework.util.LinkedMultiValueMap<String, String>();
        for (int attempt = 0; attempt < 3; attempt++) {
            store.recheckIsolated();
            var page = api.page(params).getBody();
            assertThat(page.rows()).extracting(WorkbenchQueries.Summary::id).containsExactly("timer-2");
            assertThat(page.isolated()).isEqualTo(2);
            assertThat(page.pending()).isZero();
            assertThat(store.diagnostics().items()).containsExactlyInAnyOrder(
                    new SnapshotIsolation.Item("timer-4", SnapshotIsolation.Code.PROJECTION_FAILED),
                    new SnapshotIsolation.Item("timer-3", SnapshotIsolation.Code.INVALID_ORIGIN));
        }
        sql.execute("ALTER TABLE message_task DROP CONSTRAINT block_one");
        store.recheckIsolated();
        assertThat(api.page(params).getBody().all()).isEqualTo(2);
        assertThat(store.diagnostics().isolatedCount()).isOne();
    }

    @Test
    void aFailedSummaryBackfillIsRetriedEvenWhenThereIsNoTimerToRepair() {
        seedRange(2, 2);
        sql.execute("ALTER TABLE message_task ADD CONSTRAINT block_backfill CHECK (summary_stage IS NULL)");
        Clock clock = Clock.fixed(DUE, ZoneOffset.UTC);
        var worker = new ScheduledDelivery(store, clock);
        worker.run(null);
        assertThat(worker.snapshot().restoreFailures()).isOne();
        var api = TestApis.workbench(store, jdbc, clock);
        var params = new org.springframework.util.LinkedMultiValueMap<String, String>();
        var before = api.page(params).getBody();
        assertThat(before.rows()).isEmpty();
        assertThat(before.isolated()).isOne();

        sql.execute("ALTER TABLE message_task DROP CONSTRAINT block_backfill");
        store.recheckIsolated();
        var after = api.page(params).getBody();
        assertThat(after.token()).isNotEqualTo(before.token());
        assertThat(after.isolated()).isZero();
        assertThat(after.rows()).extracting(WorkbenchQueries.Summary::id).containsExactly("timer-2");
        assertThat(store.checked("timer-2").version()).isOne();
        int reads = mapper.reads;
        store.recheckIsolated();
        assertThat(mapper.reads).isEqualTo(reads);
    }

    @Test
    void deliveryReportDoesNotDecodeUnrelatedDraftsAndSchedules() {
        seedRange(1, ROWS);
        Clock clock = Clock.fixed(DUE.minusSeconds(1), ZoneOffset.UTC);
        new ScheduledDelivery(store, clock).run(null);
        int restored = mapper.reads;
        var report = TestApis.workbench(store, jdbc, clock).report(null).getBody();
        assertThat(report.total().tasks).isZero();
        assertThat(report.isolated()).isZero();
        assertThat(mapper.reads).isEqualTo(restored);
    }

    @Test
    void fullyIsolatedAndPartiallyIsolatedPagesAdvanceByPhysicalRow() {
        seedRange(1, 6);
        sql.update("UPDATE message_task SET snapshot = 'null' WHERE seq >= ?", seq(5));
        sql.update("UPDATE message_task SET revision = revision + 1 WHERE seq = ?", seq(3));
        var first = store.page(2, null);
        assertThat(first.tasks()).isEmpty();
        assertThat(first.isolatedCount()).isEqualTo(2);
        assertThat(first.nextBefore()).isEqualTo(seq(5));
        assertThat(mapper.reads).isEqualTo(2);

        var middle = store.page(2, first.nextBefore());
        assertThat(middle.tasks()).extracting(Task::id).containsExactly("timer-4");
        assertThat(middle.isolatedCount()).isOne();
        assertThat(middle.nextBefore()).isEqualTo(seq(3));
        var last = store.page(2, middle.nextBefore());
        assertThat(last.tasks()).extracting(Task::id).containsExactly("timer-2", "timer-1");
        assertThat(last.nextBefore()).isNull();
        assertThat(mapper.reads).isEqualTo(6);
        assertThat(store.diagnostics().isolatedCount()).isEqualTo(3);
        var legacy = store.listing();
        assertThat(legacy.tasks()).extracting(Task::id).containsExactly("timer-4", "timer-2", "timer-1");
        assertThat(legacy.isolatedCount()).isEqualTo(3);
    }

    @Test
    void startupReadsOneBatchAtATimeAndRestoresTimersBeyondABadRow() {
        seedRange(1, ROWS);
        var startup = new TaskStore(jdbc, mapper) {
            int visited;

            @Override void reconcileDueTime(IndexedTask entry) {
                if (++visited == 1) {
                    // The next page must be read after this callback. A new higher key belongs to a later scan.
                    sql.update("UPDATE message_task SET snapshot = 'null' WHERE seq = ?", seq(ROWS - BATCH_SIZE));
                    seedRange(ROWS + 1, ROWS + 1);
                }
                super.reconcileDueTime(entry);
            }
        };
        var worker = new ScheduledDelivery(startup, Clock.fixed(DUE.minusSeconds(1), ZoneOffset.UTC));
        worker.run(null);
        assertThat(startup.visited).isEqualTo(ROWS);
        assertThat(mapper.reads).isEqualTo(ROWS);
        assertThat(worker.snapshot().restoreFailures()).isOne();
        assertThat(startup.dueIds(DUE)).containsExactly("timer-1", "timer-500", "timer-1000");
    }

    @Test
    void invalidBoundsAreRejectedAndAnEmptyRangeEndsTheScan() {
        for (int limit : List.of(-1, 0, 101, Integer.MAX_VALUE)) {
            assertThatIllegalArgumentException().isThrownBy(() -> store.page(limit, null));
        }
        for (long cursor : List.of(0L, -1L, Long.MIN_VALUE)) {
            assertThatIllegalArgumentException().isThrownBy(() -> store.page(1, cursor));
        }
        assertThat(store.page(1, null)).isEqualTo(new TaskStore.Page(List.of(), 0, null));
        seedRange(1, 1);
        assertThat(store.page(100, seq(1))).isEqualTo(new TaskStore.Page(List.of(), 0, null));
        assertThat(mapper.reads).isZero();
        assertThat(store.page(100, Long.MAX_VALUE).tasks()).extracting(Task::id).containsExactly("timer-1");
    }
}
