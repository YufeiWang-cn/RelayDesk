package io.relaydesk;

import java.time.Clock;
import java.time.Instant;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SchedulerApi {
    record Health(Instant observedAt, long dueChecks, long oldestDelayMillis, long isolatedDueChecks,
                  SchedulerStats.Snapshot worker) {}

    private final TaskStore store;
    private final ScheduledDelivery delivery;
    private final Clock clock;

    SchedulerApi(TaskStore store, ScheduledDelivery delivery, Clock clock) {
        this.store = store;
        this.delivery = delivery;
        this.clock = clock;
    }

    @GetMapping("/api/scheduler")
    Health health() {
        Instant now = clock.instant();
        var queue = store.backlog(now);
        return new Health(now, queue.dueChecks(), queue.oldestDelayMillis(), queue.isolatedDueChecks(), delivery.snapshot());
    }
}
