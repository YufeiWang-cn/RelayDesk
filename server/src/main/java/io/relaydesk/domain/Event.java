package io.relaydesk.domain;

import java.time.Instant;

public record Event(Action action, Instant at, String note, Actor actor) {
    // Validate new decisions here so older snapshots remain readable with their original notes.
    static Event forAction(Action action, Instant at, String note, Actor actor) {
        if (action == Action.REJECT) {
            note = UserText.requireVisible(note, "驳回意见");
        }
        return new Event(action, at, note, actor);
    }

    public Event {
        if (actor == null) actor = Actor.LEGACY;
        if (action == null || at == null) {
            throw new IllegalArgumentException("操作和时间不能为空");
        }
        note = note == null ? "" : note.strip();
        if (action == Action.REJECT && note.isEmpty()) {
            throw new IllegalArgumentException("请填写驳回意见");
        }
        if (note.codePointCount(0, note.length()) > 200) {
            throw new IllegalArgumentException("操作意见不能超过 200 个字符");
        }
    }
}
