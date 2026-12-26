package io.relaydesk;

import io.relaydesk.domain.Status;
import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class ScheduledDelivery {
    private static final Logger log = LoggerFactory.getLogger(ScheduledDelivery.class);
    private final TaskStore store;
    private final Clock clock;

    ScheduledDelivery(TaskStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    @Scheduled(fixedDelay = 2000)
    void tick() {
        Instant now = clock.instant();
        for (String id : store.dueIds(now)) {
            try {
                Task task = store.get(id);
                // The user may have changed the schedule between the query and this read.
                if (task.status() == Status.SCHEDULED && !task.scheduledAt().isAfter(now)) {
                    // Simulation has no side effects. A concurrent cancellation can win this write.
                    store.replaceIfCurrent(task.dispatchDue(now), task.version());
                }
            } catch (RuntimeException failure) {
                log.warn("Scheduled delivery skipped for {} ({})", id, failure.getClass().getSimpleName());
            }
        }
    }
}
