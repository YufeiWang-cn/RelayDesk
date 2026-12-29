package io.relaydesk;

import io.relaydesk.domain.Channel;
import io.relaydesk.domain.Receipt;
import io.relaydesk.domain.ReceiptStatus;
import io.relaydesk.domain.Status;
import io.relaydesk.domain.Task;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;

/** One pass over verified rows and a join by original task, channel and recipient. */
final class DeliveryReport {
    record Ref(String id, String title, Channel channel, String sourceTaskId) {
        Ref(Task t) { this(t.id(), t.title(), t.channel(), t.sourceTaskId()); }
    }
    record RecipientDelivery(String lastDeliveryId, String followUp) {}
    record Outstanding(Ref task, int failed, int recovered, int remaining, List<String> recipients,
                       String lastDeliveryId, String followUp, Map<String, RecipientDelivery> recipientOverrides) {}
    record ExpiredRow(Ref task, int notSent, int blocked) {}
    record Expired(Expiry initial, Expiry retry, List<ExpiredRow> entries) {}
    record Result(Totals total, Collection<Totals> channels, Totals retry, List<Outstanding> unresolved,
                  Expired expired, int isolated, Instant observedAt) {}

    static final class Totals {
        public final Channel channel;
        public int tasks, attempted, delivered, failed, blocked, recovered, remaining;
        Totals(Channel channel) { this.channel = channel; }
        void add(int sent, int failures, int excluded, int restored) {
            tasks++;
            attempted += sent + failures;
            delivered += sent;
            failed += failures;
            blocked += excluded;
            recovered += restored;
            remaining += failures - restored;
        }
    }

    static final class Expiry {
        public int tasks, notSent, blocked;
    }

    private record Key(String id, Channel channel) {}
    private record Original(Ref ref, int delivered, int blocked, List<String> failures, String date) {}
    private record Attempt(int generation, Status status) {}
    private final Map<Key, Set<String>> recovered = new HashMap<>();
    private final Map<Key, String> lastDelivery = new HashMap<>();
    private final Map<Key, Map<String, String>> failedRetries = new HashMap<>();
    private final Map<Key, Set<String>> blockedRetries = new HashMap<>();
    private final Map<Key, Attempt> latest = new HashMap<>();
    private final List<Original> originals = new ArrayList<>();
    private final Expired expired = new Expired(new Expiry(), new Expiry(), new ArrayList<>());
    private final Totals retry = new Totals(null);
    private final Channel filter;
    private final Instant now;

    DeliveryReport(Channel filter, Instant now) {
        this.filter = filter;
        this.now = now;
    }

    void add(Task task) {
        boolean selected = filter == null || filter == task.channel();
        boolean isRetry = task.sourceTaskId() != null;
        var key = new Key(task.sourceTaskId(), task.channel());
        if (isRetry) {
            latest.merge(key, new Attempt(task.generation(), task.status()),
                    (a, b) -> a.generation() > b.generation() ? a : b);
        }
        if (task.status() == Status.EXPIRED && selected) {
            int blocked = (int) task.receipts().stream().filter(r -> r.status() == ReceiptStatus.BLOCKED).count();
            int notSent = task.receipts().size() - blocked;
            Expiry group = isRetry ? expired.retry() : expired.initial();
            group.tasks++;
            group.notSent += notSent;
            group.blocked += blocked;
            expired.entries().add(new ExpiredRow(new Ref(task), notSent, blocked));
        }
        if (task.status() != Status.COMPLETED) return;
        int sent = 0, blocked = 0;
        var failures = new ArrayList<String>();
        for (Receipt receipt : task.receipts()) {
            switch (receipt.status()) {
                case BLOCKED -> {
                    blocked++;
                    if (isRetry && selected) blockedRetries.computeIfAbsent(key, k -> new HashSet<>()).add(receipt.recipient());
                }
                case DELIVERED -> {
                    sent++;
                    if (isRetry) recovered.computeIfAbsent(key, k -> new HashSet<>()).add(receipt.recipient());
                }
                case FAILED -> failures.add(receipt.recipient());
                default -> throw new IllegalStateException("投递结果尚未确认");
            }
        }
        if (isRetry) {
            if (sent > 0 || !failures.isEmpty()) lastDelivery.putIfAbsent(key, task.id());
            if (selected) {
                retry.add(sent, failures.size(), blocked, 0);
                for (String id : failures) failedRetries.computeIfAbsent(key, k -> new HashMap<>()).putIfAbsent(id, task.id());
            }
        } else {
            var date = task.variables().getOrDefault("deadline", task.variables().get("eventDate"));
            originals.add(new Original(new Ref(task), sent, blocked, failures, date));
        }
    }

    Result finish(int isolated) {
        var channels = new EnumMap<Channel, Totals>(Channel.class);
        for (Channel channel : Channel.values()) channels.put(channel, new Totals(channel));
        var total = new Totals(null);
        var unresolved = new ArrayList<Outstanding>();
        for (Original original : originals) {
            Ref ref = original.ref();
            var key = new Key(ref.id(), ref.channel());
            Set<String> matches = recovered.get(key);
            var remaining = original.failures().stream().filter(id -> matches == null || !matches.remove(id)).toList();
            int failed = original.failures().size();
            int restored = failed - remaining.size();
            channels.get(ref.channel()).add(original.delivered(), failed, original.blocked(), restored);
            if (filter != null && filter != ref.channel()) continue;
            total.add(original.delivered(), failed, original.blocked(), restored);
            if (!remaining.isEmpty()) {
                String last = lastDelivery.getOrDefault(key, ref.id());
                String advice = isolated > 0 ? "请先核对隔离记录" : followUp(key, original);
                // A retry can count as a delivery for the task while skipping individual recipients.
                var overrides = new HashMap<String, RecipientDelivery>();
                if (lastDelivery.containsKey(key)) {
                    var attempted = failedRetries.getOrDefault(key, Map.of());
                    var blocked = blockedRetries.getOrDefault(key, Set.of());
                    for (String id : remaining) {
                        String actual = attempted.getOrDefault(id, ref.id());
                        if (actual.equals(last)) continue;
                        String reason = isolated > 0 || attempted.containsKey(id) ? advice
                                : blocked.contains(id) ? "重试被拦截，未实际投递" : "未参与重试，请核对";
                        overrides.put(id, new RecipientDelivery(actual, reason));
                    }
                }
                unresolved.add(new Outstanding(ref, failed, restored, remaining.size(), remaining, last, advice, overrides));
            }
        }
        unresolved.sort(Comparator.comparingInt(Outstanding::remaining).reversed());
        return new Result(total, channels.values(), retry, unresolved, expired, isolated, now);
    }

    private String followUp(Key key, Original original) {
        if (lastDelivery.containsKey(key)) return "已重试，不能再次投递";
        Attempt attempt = latest.get(key);
        if (attempt != null && attempt.status() == Status.COMPLETED) return "重试未实际投递，请核对";
        String date = original.date();
        if (date != null && LocalDate.parse(date).isBefore(LocalDate.ofInstant(now, ZoneOffset.UTC))) return "正文已过期";
        if (!Receipt.validTargets(original.failures())) return "失败名单异常，请核对";
        if (attempt == null) return "可申请重试";
        return switch (attempt.status()) {
            case REJECTED, CANCELLED -> "可重新申请";
            case EXPIRED -> "重试已过期";
            default -> "已有重试申请";
        };
    }
}
