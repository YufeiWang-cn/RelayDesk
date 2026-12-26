package io.relaydesk.domain;

import java.util.List;

public record RecipientGroup(String id, String name, List<String> recipients, long version) {
    public RecipientGroup {
        if (id == null || id.isBlank() || version < 1) {
            throw new IllegalArgumentException("分组信息不完整");
        }
        name = name == null ? "" : name.strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 30
                || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("分组名称须为 1 至 30 个字符，不能包含控制字符");
        }
        recipients = Receipt.prepareAll(recipients).stream().map(Receipt::recipient).toList();
    }

    public static RecipientGroup create(String id, String name, List<String> recipients) {
        return new RecipientGroup(id, UserText.requireVisible(name, "分组名称"), recipients, 1);
    }

    public void requireVersion(long expected) {
        if (expected != version) {
            throw new IllegalStateException("分组已变化，请刷新后核对");
        }
    }

    public RecipientGroup replaceMembers(long expected, List<String> members) {
        requireVersion(expected);
        RecipientGroup next = new RecipientGroup(id, name, members, version + 1);
        return recipients.equals(next.recipients) ? this : next;
    }
}
