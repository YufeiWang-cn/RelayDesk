package io.relaydesk;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Action;
import io.relaydesk.domain.ReceiptStatus;
import io.relaydesk.domain.Status;
import io.relaydesk.domain.Task;
import io.relaydesk.domain.Template;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;

/** Validates the supplied snapshot and its evidence. No database or scheduler access. */
final class SnapshotIsolation {
    enum Code {
        UNREADABLE_SNAPSHOT, ID_MISMATCH, VERSION_MISMATCH, INVALID_ORIGIN, PROJECTION_FAILED,
        BODY_DATE_MISMATCH, BLOCKED_RECIPIENT_MISMATCH, INVALID_RECIPIENT_LIST, SUMMARY_WRITE_FAILED,
        INVALID_APPROVAL_HISTORY, RETRY_SOURCE_UNAVAILABLE, RETRY_SOURCE_MISMATCH,
        SCHEDULE_TIME_MISMATCH, RETRY_HISTORY_CONFLICT
    }
    // These are the saved V2 suffixes. The rest of the historical prose can differ from today's catalog.
    private static final Pattern DATED_END = Pattern.compile(
            "(活动日期|调研截止日期)：([0-9]{4}-[0-9]{2}-[0-9]{2})。\\s*\\z", Pattern.UNICODE_CHARACTER_CLASS);
    record Item(String id, Code code, @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> relatedIds) {
        Item(String id, Code code) {
            this(id, code, List.of());
        }
    }
    record Report(int isolatedCount, List<Item> items) {}
    record Source(String snapshot, long revision) {
        static Source from(String snapshot, long revision) {
            return snapshot == null ? null : new Source(snapshot, revision);
        }
    }
    record Peer(String id, long revision, String snapshot, boolean unavailable) {}
    record RetryFacts(String retryRef, String sentFor, Source source, List<Peer> peers, boolean claimed) {}

    static final class IsolatedTask extends IllegalStateException {
        IsolatedTask() {
            super("任务快照异常，已隔离。请在任务诊断中核对，修复后重新检查");
        }
    }

    record Check(Task task, Code error) {
        Task required() {
            if (error != null) throw new IsolatedTask();
            return task;
        }
    }

    private final ObjectMapper json;

    SnapshotIsolation(ObjectMapper json) {
        this.json = json;
    }

    Check inspect(Task task, RetryFacts facts) {
        Check result = new Check(task, null);
        String sourceId = task.sourceTaskId();
        if (facts.sentFor() != null && (task.status() != Status.COMPLETED || !facts.sentFor().equals(sourceId))) {
            return new Check(null, Code.RETRY_HISTORY_CONFLICT);
        }
        boolean referenceMismatch = facts.retryRef() != null && !facts.retryRef().isEmpty()
                && !facts.retryRef().equals(sourceId);
        if (sourceId == null || task.status() == Status.COMPLETED || task.status() == Status.EXPIRED) {
            if (referenceMismatch || facts.claimed()) {
                return new Check(null, Code.RETRY_HISTORY_CONFLICT);
            }
            return result;
        }

        Source source = facts.source();
        if (source == null) {
            if (task.status().isTerminal() && !referenceMismatch) return result;
            return new Check(null, Code.RETRY_SOURCE_UNAVAILABLE);
        }
        Check original = decode(sourceId, source.revision(), source.snapshot());
        if (original.error() != null) return new Check(null, Code.RETRY_SOURCE_UNAVAILABLE);
        if (referenceMismatch || !task.matchesRetrySource(original.task())) return new Check(null, Code.RETRY_SOURCE_MISMATCH);
        if (task.status().isTerminal()) {
            return canPrecede(task) ? result : new Check(null, Code.RETRY_HISTORY_CONFLICT);
        }
        if (!latestUnsentRetry(task, facts.peers(), original.task())) return new Check(null, Code.RETRY_HISTORY_CONFLICT);
        return result;
    }

    boolean canInsertRetry(Task task, Task source, List<Peer> peers) {
        return task.matchesRetrySource(source) && latestUnsentRetry(task, peers, source);
    }

    // No ordering by database insertion time. Every peer must belong to this exact predecessor chain.
    private boolean latestUnsentRetry(Task task, List<Peer> peers, Task source) {
        if (peers.size() != task.generation() - 1) return false;
        if (peers.isEmpty()) return true;
        var history = new HashMap<String, Task>();
        for (Peer peer : peers) {
            if (peer.unavailable()) return false;
            var previous = decode(peer.id(), peer.revision(), peer.snapshot());
            if (previous.error() != null) return false;
            Task prior = previous.task();
            if (!canPrecede(prior) || !prior.matchesRetrySource(source)) return false;
            history.put(prior.id(), prior);
        }
        while (task.generation() > 1) {
            Task prior = history.get(task.previousAttemptId());
            if (prior == null || prior.generation() != task.generation() - 1) return false;
            task = prior;
        }
        return true;
    }

    Check decode(String id, long revision, String snapshot) {
        Task cached = find(id, revision, snapshot);
        if (cached != null) return new Check(cached, null);
        Task task;
        try {
            task = json.readValue(snapshot, Task.class);
            if (task == null) return new Check(null, Code.UNREADABLE_SNAPSHOT);
            Code error = dateError(task, snapshot);
            if (error == null) error = receiptError(task);
            if (error != null) return new Check(null, error);
            if (!task.status().isTerminal() && !task.hasValidApprovalHistory()) {
                return new Check(null, Code.INVALID_APPROVAL_HISTORY);
            }
            if (!task.hasConsistentScheduleTime()) return new Check(null, Code.SCHEDULE_TIME_MISMATCH);
            // Some invalid calendar values only surface when deriving the next check.
            task.nextCheckAt();
        } catch (JsonProcessingException | DateTimeException | IllegalArgumentException invalid) {
            return new Check(null, Code.UNREADABLE_SNAPSHOT);
        }
        if (invalidOrigin(task.sourceTaskId()) || invalidOrigin(task.revisionOf())) return new Check(null, Code.INVALID_ORIGIN);
        if (!id.equals(task.id())) return new Check(null, Code.ID_MISMATCH);
        if (id.equals(task.revisionOf())) return new Check(null, Code.INVALID_ORIGIN);
        if (id.equals(task.sourceTaskId())) return new Check(null, Code.RETRY_SOURCE_MISMATCH);
        if (revision != task.version()) return new Check(task, Code.VERSION_MISMATCH);
        remember(snapshot, task);
        return new Check(task, null);
    }

    private static boolean invalidOrigin(String id) {
        return id != null && (id.isBlank() || id.length() > 40);
    }

    private Code dateError(Task task, String snapshot) throws JsonProcessingException {
        Template.DateVariable field = switch (task.templateId()) {
            case "event" -> Template.EVENT_DATE;
            case "survey" -> Template.DEADLINE;
            default -> null;
        };
        if (field == null) return task.variables().isEmpty() ? null : Code.UNREADABLE_SNAPSHOT;
        var ending = DATED_END.matcher(task.content());
        if (task.templateVersion() == 1) {
            if (!task.variables().isEmpty()) return Code.UNREADABLE_SNAPSHOT;
            if (!ending.find() || !ending.group(1).equals(field.label())) return null;
            // Task normalizes a missing version and variables to V1. Only this ambiguous case
            // needs the original metadata. Explicit V1 prose can contain its own date.
            return json.readTree(snapshot).path("templateVersion").asInt() == 1 ? null : Code.BODY_DATE_MISMATCH;
        }
        String date = task.variables().get(field.key());
        if (task.variables().size() != 1 || date == null || !date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            return Code.UNREADABLE_SNAPSHOT;
        }
        LocalDate.parse(date);
        return ending.find() && ending.group(1).equals(field.label()) && ending.group(2).equals(date)
                ? null : Code.BODY_DATE_MISMATCH;
    }

    // Match the workbench's receipt rules after normalizing legacy terminal snapshots.
    private static Code receiptError(Task task) {
        for (var receipt : task.receipts()) {
            if (!task.status().isTerminal() && !receipt.matchesBlockRule()) return Code.BLOCKED_RECIPIENT_MISMATCH;
            ReceiptStatus status = receipt.status();
            if (status == ReceiptStatus.BLOCKED) continue;
            boolean consistent = switch (task.status()) {
                case COMPLETED -> status == ReceiptStatus.DELIVERED || status == ReceiptStatus.FAILED;
                case EXPIRED, CANCELLED, REJECTED -> status == ReceiptStatus.NOT_SENT;
                default -> status == ReceiptStatus.WAITING;
            };
            if (!consistent) return Code.UNREADABLE_SNAPSHOT;
        }
        if (!task.status().isTerminal() && !task.hasDeliverableList()) return Code.INVALID_RECIPIENT_LIST;
        return null;
    }

    // Only decoded, immutable originals and unsent predecessors are reused. The caller still checks current
    // membership, quarantine, claims and source on every read. A restore may reuse a revision, so
    // compare the entire snapshot. Bound both entry count and retained input, including large imports.
    private record Decoded(String snapshot, Task task) {}
    private final LinkedHashMap<String, Decoded> decoded = new LinkedHashMap<>(16, 0.75f, true);
    private int retained;

    private synchronized Task find(String id, long revision, String snapshot) {
        Decoded entry = decoded.get(id);
        return entry != null && entry.task().version() == revision && entry.snapshot().equals(snapshot)
                ? entry.task() : null;
    }

    private synchronized void remember(String snapshot, Task task) {
        if (task.sourceTaskId() == null ? task.status() != Status.COMPLETED : !canPrecede(task)) return;
        var old = decoded.put(task.id(), new Decoded(snapshot, task));
        retained += snapshot.length() - (old == null ? 0 : old.snapshot().length());
        var entries = decoded.values().iterator();
        while (decoded.size() > 1024 || retained > 4_000_000) {
            retained -= entries.next().snapshot().length();
            entries.remove();
        }
    }

    private static boolean canPrecede(Task task) {
        return (task.status() == Status.REJECTED || task.status() == Status.CANCELLED)
                && task.events().stream().noneMatch(event -> event.action() == Action.DISPATCH);
    }
}
