package io.relaydesk.domain;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public record Receipt(String recipient, ReceiptStatus status) {
    private static final Pattern DEMO_ID = Pattern.compile("demo-[0-9]{3}");
    private static final int MAX_RECIPIENTS = 100;
    private static final Set<String> BLOCKED_IDS = Set.of("demo-013", "demo-099");

    public Receipt {
        if (recipient == null || !DEMO_ID.matcher(recipient).matches() || recipient.equals("demo-000")) {
            throw new IllegalArgumentException("收件人须为 demo-001 至 demo-999");
        }
        if (status == null) {
            throw new IllegalArgumentException("回执状态不能为空");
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

    Receipt markNotSent() {
        return status == ReceiptStatus.WAITING ? new Receipt(recipient, ReceiptStatus.NOT_SENT) : this;
    }

    Receipt dispatch(boolean retry) {
        if (status != ReceiptStatus.WAITING) {
            return this;
        }
        // A multiple of 10 simulates a transient failure, a multiple of 20 a persistent one.
        int number = Integer.parseInt(recipient.substring("demo-".length()));
        ReceiptStatus result = number % (retry ? 20 : 10) == 0 ? ReceiptStatus.FAILED : ReceiptStatus.DELIVERED;
        return new Receipt(recipient, result);
    }
}
