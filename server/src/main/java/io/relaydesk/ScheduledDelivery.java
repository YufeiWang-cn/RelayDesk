package io.relaydesk;

import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class ScheduledDelivery implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(ScheduledDelivery.class);
    static final int MAX_BATCHES_PER_TICK = 5;
    private static final long BUDGET_NANOS = TimeUnit.SECONDS.toNanos(1);
    private final TaskStore store;
    private final Clock clock;
    private final StartupReadiness readiness;
    private final SchedulerStats stats = new SchedulerStats();
    private record Scan(Instant through, TaskStore.DueTask after) {}
    private Scan scan;
    private volatile boolean startupComplete;
    private Long auditBefore;

    ScheduledDelivery(TaskStore store, Clock clock) {
        this(store, clock, () -> true);
    }

    @Autowired
    ScheduledDelivery(TaskStore store, Clock clock, StartupReadiness readiness) {
        this.readiness = readiness;
        this.store = store;
        this.clock = clock;
    }

    SchedulerStats.Snapshot snapshot() {
        return stats.snapshot();
    }

    @Override
    public void run(ApplicationArguments args) {
        startupComplete = false;
        store.restoreRetryReferences();
        store.forEachIndexedTask(entry -> {
            try {
                store.reconcileDueTime(entry);
            } catch (RuntimeException failure) {
                stats.restoreFailed();
                log.warn("Cannot restore task indexes for {} ({})", entry.id(), failure.getClass().getSimpleName());
            }
        });
        startupComplete = true;
    }

    private boolean ready() {
        return startupComplete && readiness.ready();
    }

    @Scheduled(initialDelay = 5000, fixedDelay = 5000)
    void recheckIsolated() {
        if (ready()) store.recheckIsolated();
    }

    // Keep integrity checks separate from the dispatch budget and the isolated-row queue.
    @Scheduled(initialDelay = 5000, fixedDelay = 5000)
    void auditProjections() {
        if (ready()) auditBefore = store.auditProjections(auditBefore);
    }

    @Scheduled(fixedDelay = 2000)
    void dispatchWhenReady() {
        if (ready()) tick();
    }

    void tick() {
        drain(System::nanoTime);
    }

    // Measure elapsed work independently of the UTC clock used for expiry and dispatch.
    // Finish each selected batch before yielding to the other scheduled jobs.
    void drain(LongSupplier nanoTime) {
        long start = nanoTime.getAsLong();
        try {
            store.repairMissingTimers();
        } catch (RuntimeException failure) {
            stats.restoreFailed();
            log.warn("Cannot scan missing task timers ({})", failure.getClass().getSimpleName());
        }
        for (int batch = 0; batch < MAX_BATCHES_PER_TICK; batch++) {
            if (!processBatch(batch == 0) || nanoTime.getAsLong() - start >= BUDGET_NANOS) return;
        }
    }

    private boolean processBatch(boolean firstInTick) {
        Instant nowAtStart = clock.instant();
        // Freeze the horizon so a steady stream of new timers cannot prevent a rescan of failed rows.
        Scan page = scan == null ? new Scan(nowAtStart, null) : scan;
        List<TaskStore.DueTask> batch;
        try {
            batch = store.dueBatch(page.through(), page.after());
            // A carried cursor may already be at the end. Never re-read failures twice in one tick.
            if (batch.isEmpty() && page.after() != null && firstInTick) {
                page = new Scan(nowAtStart, null);
                batch = store.dueBatch(nowAtStart, null);
            }
            stats.scanned(nowAtStart, true);
        } catch (RuntimeException failure) {
            stats.scanned(nowAtStart, false);
            log.warn("Cannot scan task timers ({})", failure.getClass().getSimpleName());
            return false;
        }
        for (TaskStore.DueTask entry : batch) {
            String id = entry.id();
            Task task;
            try {
                task = store.get(id);
                if (!task.id().equals(id)) throw new IllegalStateException("任务编号不一致");
            } catch (RuntimeException failure) {
                stats.readFailed();
                log.warn("Cannot read scheduled task {} ({})", id, failure.getClass().getSimpleName());
                continue;
            }
            try {
                // Read the clock per row. A batch can cross a UTC day or the maximum delay.
                Instant now = clock.instant();
                Instant next = task.nextCheckAt();
                if (next == null || next.isAfter(now)) {
                    stats.changed();
                    continue;
                }
                Task result = task.processDue(now);
                if (store.replaceIfCurrent(result, task.version())) stats.saved(task, result);
                else stats.conflict();
            } catch (RuntimeException failure) {
                stats.processingFailed();
                log.warn("Scheduled delivery skipped for {} ({})", id, failure.getClass().getSimpleName());
            }
        }
        // Use the original index key even if this row was removed, rescheduled or could not be read.
        scan = batch.size() == TaskStore.BATCH_SIZE ? new Scan(page.through(), batch.get(batch.size() - 1)) : null;
        return scan != null;
    }
}
