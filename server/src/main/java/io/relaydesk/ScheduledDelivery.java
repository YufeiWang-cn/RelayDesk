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
    private int skipped;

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
        List<String> ids = store.dueIds(clock.instant(), skipped);
        int failures = 0;
        for (String id : ids) {
            try {
                Task task = store.get(id);
                if (!task.id().equals(id)) throw new IllegalStateException("任务编号不一致");
                // Read the clock per row. A batch can cross a UTC day or the maximum delay.
                Instant now = clock.instant();
                Instant next = task.nextCheckAt();
                if (next == null || next.isAfter(now)
                        || !store.replaceIfCurrent(task.processDue(now), task.version())) failures++;
            } catch (RuntimeException failure) {
                failures++;
                log.warn("Scheduled delivery skipped for {} ({})", id, failure.getClass().getSimpleName());
            }
        }
        // Avoid starving later deadlines when an entire batch consists of unreadable snapshots.
        skipped = ids.size() < TaskStore.BATCH_SIZE ? 0 : skipped + failures;
    }
}
