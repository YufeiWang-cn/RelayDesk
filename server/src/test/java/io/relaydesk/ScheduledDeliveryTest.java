package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Action;
import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.Status.*;
import static org.assertj.core.api.Assertions.assertThat;

class ScheduledDeliveryTest {
    private static final Instant DUE = Instant.parse("2028-01-03T08:30:45Z");
    private static final String FIRST = "timer-1";
    private static final String LAST = "timer-" + (TaskStore.BATCH_SIZE + 1);
    private final EmbeddedDatabase db = new EmbeddedDatabaseBuilder().generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2).addScript("classpath:schema.sql").build();
    private final JdbcClient jdbc = JdbcClient.create(db);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final TaskStore client = new TaskStore(jdbc, json);
    private Instant now = DUE;
    private final Clock clock = new Clock() {
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        public Instant instant() { return now; }
    };

    @BeforeEach
    void scheduleOneMoreThanAFullBatch() {
        scheduleTimers("timer-", TaskStore.BATCH_SIZE + 1, DUE);
    }

    private void scheduleTimers(String prefix, int count, Instant due) {
        Instant start = due.minusSeconds(30);
        for (int i = 1; i <= count; i++) {
            String id = prefix + i;
            Task task = Task.create(id, "到站提醒", TemplateCatalog.require("arrival"), List.of("demo-007"), start, AUTHOR)
                    .apply(Action.SUBMIT, 1, "", start, AUTHOR)
                    .apply(Action.APPROVE, 2, "", start, REVIEWER)
                    .apply(Action.CONFIRM, 3, "", start, VERIFIER)
                    .schedule(4, due, start, AUTHOR);
            client.insert(id, "{}", task);
        }
    }

    @AfterEach
    void shutdown() {
        db.shutdown();
    }

    enum CancelAt { BEFORE_READ, BEFORE_CONDITIONAL_WRITE }

    // Simulate a slow first batch without sleeping so other work can interleave at the budget boundary.
    static void runOneBatch(ScheduledDelivery worker) {
        var timer = new AtomicLong();
        worker.drain(() -> timer.getAndAdd(TimeUnit.SECONDS.toNanos(1)));
    }

    @Test
    void backlogNearExpiryCanFinishThreeBatchesWithoutWaitingBetweenPages() {
        scheduleTimers("extra-", TaskStore.BATCH_SIZE, DUE);
        now = DUE.plusSeconds(297);
        var worker = new ScheduledDelivery(client, clock);
        worker.drain(() -> 0L);
        assertThat(worker.snapshot().dispatched()).isEqualTo(2 * TaskStore.BATCH_SIZE + 1);
        assertThat(worker.snapshot().maxDispatchDelayMillis()).isEqualTo(297_000);
        assertThat(client.backlog(now).dueChecks()).isZero();
        now = DUE.plusSeconds(301);
        worker.tick();
        assertThat(worker.snapshot().expired()).isZero();
        assertThat(client.list()).allMatch(task -> task.status() == COMPLETED && task.version() == 6);
    }

    @Test
    void fastBacklogYieldsAfterTheBatchLimitAndResumesPastAConflict() {
        int capacity = TaskStore.BATCH_SIZE * ScheduledDelivery.MAX_BATCHES_PER_TICK;
        scheduleTimers("overflow-", capacity - TaskStore.BATCH_SIZE, DUE);
        Task first = client.get(FIRST);
        jdbc.sql("UPDATE message_task SET revision = revision + 1 WHERE task_id = ?").param(FIRST).update();
        var worker = new ScheduledDelivery(client, clock);
        worker.drain(() -> 0L);
        assertThat(worker.snapshot().dispatched()).isEqualTo(capacity - 1);
        assertThat(worker.snapshot().conflicts()).isOne();
        assertThat(client.backlog(now).dueChecks()).isEqualTo(2);
        jdbc.sql("UPDATE message_task SET revision = ? WHERE task_id = ?").params(first.version(), FIRST).update();
        worker.drain(() -> 0L);
        assertThat(client.get(FIRST)).isEqualTo(first);
        assertThat(client.backlog(now).dueChecks()).isOne();
        worker.drain(() -> 0L);
        assertThat(worker.snapshot().dispatched()).isEqualTo(capacity + 1);
        assertThat(client.backlog(now).dueChecks()).isZero();
    }

    @Test
    void failureOnTheSecondPageStopsTheBurstAndKeepsTheOriginalCursor() {
        var worker = new ScheduledDelivery(new TaskStore(jdbc, json) {
            int scans;
            @Override List<DueTask> dueBatch(Instant through, DueTask after) {
                if (++scans == 2) throw new IllegalStateException("模拟后续扫描中断");
                if (scans == 3) {
                    assertThat(through).isEqualTo(DUE);
                    assertThat(after.id()).isEqualTo("timer-" + BATCH_SIZE);
                }
                return super.dueBatch(through, after);
            }
        }, clock);
        worker.drain(() -> 0L);
        assertThat(worker.snapshot().scanFailures()).isOne();
        assertThat(client.get(LAST).status()).isEqualTo(SCHEDULED);
        now = DUE.plusSeconds(2);
        worker.drain(() -> 0L);
        assertThat(client.get(LAST).status()).isEqualTo(COMPLETED);
        assertThat(worker.snapshot().dispatched()).isEqualTo(TaskStore.BATCH_SIZE + 1);
    }

    @Test
    void exactPageOfBadRowsIsRetriedOnlyOncePerTick() {
        Task last = client.get(LAST);
        client.replace(last.apply(Action.CANCEL, last.version(), "", now, AUTHOR), last.version());
        jdbc.sql("UPDATE message_task SET revision = revision + 1 WHERE task_id <> ?").param(LAST).update();
        var worker = new ScheduledDelivery(client, clock);
        worker.drain(() -> 0L);
        assertThat(worker.snapshot().conflicts()).isEqualTo(TaskStore.BATCH_SIZE);
        worker.drain(() -> 0L);
        assertThat(worker.snapshot().conflicts()).isEqualTo(2 * TaskStore.BATCH_SIZE);
    }

    @ParameterizedTest
    @EnumSource(CancelAt.class)
    void cancellationAfterSelectionCannotPushTheNextTaskPastItsDeadline(CancelAt point) {
        now = DUE.plusSeconds(297);
        Task first = client.get(FIRST);
        Task cancelled = first.apply(Action.CANCEL, first.version(), "", now, AUTHOR);
        Task last = client.get(LAST);
        // A separate store commits the cancellation in the precise gap under test.
        var worker = new ScheduledDelivery(new TaskStore(jdbc, json) {
            @Override Task get(String id) {
                if (FIRST.equals(id) && point == CancelAt.BEFORE_READ) client.replace(cancelled, first.version());
                return super.get(id);
            }

            @Override boolean replaceIfCurrent(Task task, long version) {
                if (FIRST.equals(task.id()) && point == CancelAt.BEFORE_CONDITIONAL_WRITE) {
                    client.replace(cancelled, first.version());
                    boolean written = super.replaceIfCurrent(task, version);
                    assertThat(written).isFalse();
                    return written;
                }
                return super.replaceIfCurrent(task, version);
            }
        }, clock);

        runOneBatch(worker);
        assertThat(client.get(FIRST)).isEqualTo(cancelled);
        assertThat(client.get(LAST)).isEqualTo(last);
        assertThat(client.list()).filteredOn(task -> task.status() == COMPLETED).hasSize(TaskStore.BATCH_SIZE - 1);
        now = DUE.plusSeconds(299);
        worker.tick();
        Task sent = client.get(LAST);
        assertThat(sent.status()).isEqualTo(COMPLETED);
        assertThat(sent).isEqualTo(last.dispatchDue(now));
        var stats = worker.snapshot();
        assertThat(stats.dispatched()).isEqualTo(100);
        assertThat(stats.maxDispatchDelayMillis()).isEqualTo(299_000);
        assertThat(stats.changed()).isEqualTo(point == CancelAt.BEFORE_READ ? 1 : 0);
        assertThat(stats.conflicts()).isEqualTo(point == CancelAt.BEFORE_CONDITIONAL_WRITE ? 1 : 0);
        assertThat(stats.processingFailures()).isZero();
        now = DUE.plusSeconds(301);
        worker.tick();
        assertThat(client.get(LAST)).isEqualTo(sent);
        assertThat(client.get(FIRST)).isEqualTo(cancelled);
    }

    @Test
    void aFailedScanPreservesTheLastSuccessAndCursorUntilTheDatabaseRecovers() {
        var worker = new ScheduledDelivery(new TaskStore(jdbc, json) {
            @Override List<DueTask> dueBatch(Instant through, DueTask after) {
                if (now.equals(DUE.plusSeconds(2))) throw new IllegalStateException("模拟查询中断");
                return super.dueBatch(through, after);
            }
        }, clock);
        var api = new SchedulerApi(client, worker, clock);
        assertThat(api.health().worker().lastScanAt()).isNull();
        assertThat(client.backlog(DUE.minusNanos(1)).dueChecks()).isZero();
        assertThat(api.health().dueChecks()).isEqualTo(101);
        runOneBatch(worker);
        now = DUE.plusSeconds(2);
        worker.tick();
        var delayed = api.health();
        assertThat(delayed.dueChecks()).isOne();
        assertThat(delayed.oldestDelayMillis()).isEqualTo(2000);
        assertThat(delayed.worker().lastScanAt()).isEqualTo(now);
        assertThat(delayed.worker().lastSuccessfulScanAt()).isEqualTo(DUE);
        assertThat(delayed.worker().scanFailures()).isOne();
        now = DUE.plusSeconds(301);
        worker.tick();
        assertThat(api.health().worker().lastSuccessfulScanAt()).isEqualTo(now);
        assertThat(api.health().worker().expired()).isOne();
        assertThat(api.health().worker().dispatched()).isEqualTo(100);
        assertThat(api.health().dueChecks()).isZero();
        assertThat(api.health().oldestDelayMillis()).isZero();
        assertThat(new ScheduledDelivery(client, clock).snapshot().scanFailures()).isZero();
    }

    @Test
    void newlyDueTasksCannotKeepTheScanOpenAndStarveARepairedTask() {
        Task first = client.get(FIRST);
        jdbc.sql("UPDATE message_task SET revision = revision + 1 WHERE task_id = ?").param(FIRST).update();
        var worker = new ScheduledDelivery(client, clock);
        runOneBatch(worker);
        assertThat(client.get(FIRST)).isEqualTo(first);
        assertThat(client.get(LAST).status()).isEqualTo(SCHEDULED);
        jdbc.sql("UPDATE message_task SET revision = ? WHERE task_id = ?").params(first.version(), FIRST).update();

        // Without a fixed cutoff these new timers would fill the rest of the second page.
        now = DUE.plusSeconds(2);
        scheduleTimers("next-", TaskStore.BATCH_SIZE - 1, now);
        worker.tick();
        assertThat(client.get(LAST).status()).isEqualTo(COMPLETED);
        assertThat(client.get("next-1").status()).isEqualTo(SCHEDULED);

        now = DUE.plusSeconds(4);
        scheduleTimers("latest-", 1, now);
        runOneBatch(worker);
        assertThat(client.get(FIRST)).isEqualTo(first.dispatchDue(now));
        assertThat(client.list()).filteredOn(task -> task.status() == SCHEDULED)
                .extracting(Task::id).containsExactly("latest-1");
        now = DUE.plusSeconds(6);
        worker.tick();
        assertThat(client.list()).allMatch(task -> task.status() == COMPLETED);
    }

    @Test
    void anUnreadableSnapshotAndStaleRowsDoNotStarveLaterTasksOrPreventRecovery() {
        Task first = client.get(FIRST);
        Task last = client.get(LAST);
        scheduleTimers("healthy-", 1, DUE);
        // Keep the known issue out of the scan, then damage one more row after startup.
        jdbc.sql("UPDATE message_task SET snapshot = '{' WHERE task_id = ?").param(FIRST).update();
        var worker = new ScheduledDelivery(client, clock);
        worker.run(null);
        assertThat(worker.snapshot().restoreFailures()).isOne();
        jdbc.sql("UPDATE message_task SET snapshot = '{' WHERE task_id = ?").param(LAST).update();
        jdbc.sql("UPDATE message_task SET revision = revision + 1 WHERE seq BETWEEN 2 AND ?")
                .param(TaskStore.BATCH_SIZE).update();
        assertThat(client.backlog(now).dueChecks()).isEqualTo(101);
        assertThat(client.backlog(now).isolatedDueChecks()).isOne();
        runOneBatch(worker);
        assertThat(client.get("healthy-1").status()).isEqualTo(SCHEDULED);
        assertThat(worker.snapshot().readFailures()).isOne();
        assertThat(worker.snapshot().conflicts()).isEqualTo(TaskStore.BATCH_SIZE - 1);
        assertThat(worker.snapshot().dispatched()).isZero();
        now = DUE.plusSeconds(2);
        worker.tick();
        Task sent = client.get("healthy-1");
        assertThat(sent.status()).isEqualTo(COMPLETED);
        assertThat(client.get("timer-2").status()).isEqualTo(SCHEDULED);

        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = ?").params(client.write(first), FIRST).update();
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = ?").params(client.write(last), LAST).update();
        jdbc.sql("UPDATE message_task SET revision = ? WHERE seq BETWEEN 2 AND ?")
                .params(first.version(), TaskStore.BATCH_SIZE).update();
        client.recheckIsolated();
        assertThat(client.backlog(now).isolatedDueChecks()).isZero();
        now = DUE.plusSeconds(4);
        worker.drain(() -> 0L);
        assertThat(client.get(FIRST)).isEqualTo(first.dispatchDue(now));
        assertThat(client.get(LAST)).isEqualTo(last.dispatchDue(now));
        assertThat(client.get("healthy-1")).isEqualTo(sent);
        assertThat(client.list()).allMatch(task -> task.status() == COMPLETED);
    }
}
