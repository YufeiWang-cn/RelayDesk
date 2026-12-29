package io.relaydesk.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public record Receipt(String recipient, ReceiptStatus status,
                      @JsonInclude(JsonInclude.Include.NON_NULL) String failureReason) {
    private static final Pattern DEMO_ID = Pattern.compile("demo-[0-9]{3}");
    private static final int MAX_RECIPIENTS = 100;
    private static final Set<String> BLOCKED_IDS = Set.of("demo-013", "demo-099");

    public Receipt(String recipient, ReceiptStatus status) {
        this(recipient, status, null);
    }

    public Receipt {
        if (recipient == null || !DEMO_ID.matcher(recipient).matches() || recipient.equals("demo-000")) {
            throw new IllegalArgumentException("收件人须为 demo-001 至 demo-999");
        }
        if (status == null) {
            throw new IllegalArgumentException("回执状态不能为空");
        }
        // Historical failures have no recorded cause. Never infer one when loading a snapshot.
        if (failureReason != null && (status != ReceiptStatus.FAILED || failureReason.isBlank())) {
            throw new IllegalArgumentException("失败原因与回执状态不一致");
        }
    }

    static List<Receipt> prepareAll(List<String> recipients) {
        if (recipients == null || recipients.isEmpty() || recipients.size() > MAX_RECIPIENTS) {
            throw new IllegalArgumentException("收件人须为 1 至 100 项");
        }
        // Validate the input size before deduplication, preserving first occurrence order.
        List<Receipt> receipts = recipients.stream().map(Receipt::prepare).distinct().toList();
        if (receipts.stream().noneMatch(r -> r.status() == ReceiptStatus.WAITING)) {
            throw new IllegalArgumentException("全部收件人均被拦截");
        }
        return receipts;
    }

    static Receipt prepare(String input) {
        String recipient = input == null ? "" : input.strip();
        ReceiptStatus status = BLOCKED_IDS.contains(recipient) ? ReceiptStatus.BLOCKED : ReceiptStatus.WAITING;
        return new Receipt(recipient, status);
    }

    // A saved or derived audience is already normalized. Silently deduplicating it would
    // change a previously reviewed list. The individual IDs have been validated by Receipt.
    public static boolean validTargets(List<String> recipients) {
        return recipients.size() <= MAX_RECIPIENTS
                && recipients.stream().anyMatch(id -> !BLOCKED_IDS.contains(id))
                && new HashSet<>(recipients).size() == recipients.size();
    }

    Receipt markNotSent() {
        return status == ReceiptStatus.WAITING ? new Receipt(recipient, ReceiptStatus.NOT_SENT) : this;
    }

    // Apply today's rule only to live tasks. Final receipts are historical evidence.
    public boolean matchesBlockRule() {
        return BLOCKED_IDS.contains(recipient) == (status == ReceiptStatus.BLOCKED);
    }

    Receipt dispatch(Channel channel, boolean retry) {
        if (!matchesBlockRule()) {
            throw new IllegalStateException("收件人拦截状态与规则不一致，已停止投递");
        }
        if (status != ReceiptStatus.WAITING) {
            return this;
        }
        int number = Integer.parseInt(recipient.substring("demo-".length()));
        String failure = channel.failureReason(number, retry);
        return failure == null ? new Receipt(recipient, ReceiptStatus.DELIVERED)
                : new Receipt(recipient, ReceiptStatus.FAILED, failure);
    }
}
