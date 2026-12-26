package io.relaydesk.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Immutable snapshot of a simulated send, including the template content at creation time. */
public record Task(
        String id,
        String title,
        String templateId,
        Channel channel,
        String content,
        Status status,
        long version,
        Instant createdAt,
        Instant updatedAt,
        List<Receipt> receipts,
        List<Event> events
) {
    private static final int MAX_RECIPIENTS = 100;

    public Task {
        if (id == null || id.isBlank() || templateId == null || templateId.isBlank()
                || channel == null || content == null || content.isBlank() || status == null
                || version < 1 || createdAt == null || updatedAt == null) {
            throw new IllegalArgumentException("任务信息不完整");
        }
        title = title == null ? "" : title.strip();
        if (title.isEmpty() || title.codePointCount(0, title.length()) > 60) {
            throw new IllegalArgumentException("任务标题须为 1 至 60 个字符");
        }
        receipts = snapshot(receipts);
        events = snapshot(events);
    }

    public static Task create(String id, String title, Template template, List<String> recipients, Instant now) {
        if (template == null) {
            throw new IllegalArgumentException("请选择模板");
        }
        if (recipients == null || recipients.isEmpty() || recipients.size() > MAX_RECIPIENTS) {
            throw new IllegalArgumentException("收件人须为 1 至 100 项");
        }

        // Normalize before deduplication and retain the first occurrence of each recipient.
        List<Receipt> receipts = recipients.stream().map(Receipt::prepare).distinct().toList();
        if (receipts.stream().noneMatch(r -> r.status() == ReceiptStatus.WAITING)) {
            throw new IllegalArgumentException("全部收件人均被拦截");
        }
        return new Task(id, title, template.id(), template.channel(), template.content(),
                Status.DRAFT, 1, now, now, receipts, List.of(new Event(Action.CREATE, now, "")));
    }

    public Task apply(Action action, long version, String note, Instant now) {
        if (action == null) {
            throw new IllegalArgumentException("请选择操作");
        }
        if (version != this.version) {
            throw new IllegalStateException("任务版本已变化，请刷新后重试");
        }

        Status nextStatus = status.after(action);
        Event event = new Event(action, now, note);
        List<Event> history = new ArrayList<>(events);
        history.add(event);
        List<Receipt> nextReceipts = action == Action.DISPATCH
                ? receipts.stream().map(Receipt::dispatch).toList()
                : receipts;

        return new Task(id, title, templateId, channel, content, nextStatus, this.version + 1,
                createdAt, now, nextReceipts, history);
    }

    private static <T> List<T> snapshot(List<T> values) {
        if (values == null || values.isEmpty() || values.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("回执和操作记录不能为空");
        }
        return List.copyOf(values);
    }
}
