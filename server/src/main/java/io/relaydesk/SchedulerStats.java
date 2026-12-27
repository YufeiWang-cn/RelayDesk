package io.relaydesk;

import io.relaydesk.domain.Task;
import java.time.Duration;
import java.time.Instant;

/** Per-process counters. No task IDs, payloads or exception messages are retained. */
final class SchedulerStats {
    record Snapshot(Instant lastScanAt, Instant lastSuccessfulScanAt,
                    long dispatched, long expired, long held, long maxDispatchDelayMillis,
                    long changed, long conflicts, long readFailures, long processingFailures,
                    long scanFailures, long restoreFailures) {}

    private Instant lastScanAt;
    private Instant lastSuccessfulScanAt;
    private long dispatched, expired, held, maxDispatchDelayMillis;
    private long changed, conflicts, readFailures, processingFailures, scanFailures, restoreFailures;

    synchronized void scanned(Instant at, boolean success) {
        lastScanAt = at;
        if (success) lastSuccessfulScanAt = at;
        else scanFailures++;
    }

    synchronized void saved(Task before, Task after) {
        switch (after.status()) {
            case COMPLETED -> {
                dispatched++;
                long delay = Duration.between(before.scheduledAt(), after.updatedAt()).toMillis();
                maxDispatchDelayMillis = Math.max(maxDispatchDelayMillis, delay);
            }
            case EXPIRED -> expired++;
            case ON_HOLD -> held++;
            default -> throw new IllegalStateException("未知的调度结果");
        }
    }

    synchronized void changed() { changed++; }
    synchronized void conflict() { conflicts++; }
    synchronized void readFailed() { readFailures++; }
    synchronized void processingFailed() { processingFailures++; }
    synchronized void restoreFailed() { restoreFailures++; }

    synchronized Snapshot snapshot() {
        return new Snapshot(lastScanAt, lastSuccessfulScanAt, dispatched, expired, held, maxDispatchDelayMillis,
                changed, conflicts, readFailures, processingFailures, scanFailures, restoreFailures);
    }
}
