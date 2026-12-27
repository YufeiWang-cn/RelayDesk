package io.relaydesk;

import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class ScheduledDelivery implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(ScheduledDelivery.class);
    private final TaskStore store;
    private final Clock clock;
    private record Scan(Instant through, TaskStore.DueTask after) {}
    private Scan scan;

    ScheduledDelivery(TaskStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    @Override
    public void run(ApplicationArguments args) {
        for (TaskStore.IndexedTask entry : store.indexedTasks()) {
            try {
                store.reconcileDueTime(entry);
            } catch (RuntimeException failure) {
                log.warn("Cannot restore task timer for {} ({})", entry.id(), failure.getClass().getSimpleName());
            }
        }
    }

    @Scheduled(fixedDelay = 2000)
    void tick() {
        Instant nowAtStart = clock.instant();
        // Freeze the horizon so a steady stream of new timers cannot prevent a rescan of failed rows.
        Scan page = scan == null ? new Scan(nowAtStart, null) : scan;
        List<TaskStore.DueTask> batch = store.dueBatch(page.through(), page.after());
        if (batch.isEmpty() && page.after() != null) {
            page = new Scan(nowAtStart, null);
            batch = store.dueBatch(nowAtStart, null);
        }
        for (TaskStore.DueTask entry : batch) {
            String id = entry.id();
            try {
                Task task = store.get(id);
                if (!task.id().equals(id)) throw new IllegalStateException("任务编号不一致");
                // Read the clock per row. A batch can cross a UTC day or the maximum delay.
                Instant now = clock.instant();
                Instant next = task.nextCheckAt();
                if (next != null && !next.isAfter(now)) {
                    store.replaceIfCurrent(task.processDue(now), task.version());
                }
            } catch (RuntimeException failure) {
                log.warn("Scheduled delivery skipped for {} ({})", id, failure.getClass().getSimpleName());
            }
        }
        // Use the original index key even if this row was removed, rescheduled or could not be read.
        scan = batch.size() == TaskStore.BATCH_SIZE ? new Scan(page.through(), batch.get(batch.size() - 1)) : null;
    }
}
