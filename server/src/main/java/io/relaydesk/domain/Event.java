package io.relaydesk.domain;

import java.time.Instant;
import java.util.regex.Pattern;

public record Event(Action action, Instant at, String note, Actor actor) {
    // Exclude blank Hangul fillers and blank Braille, which Unicode classifies as letters or symbols.
    private static final Pattern VISIBLE = Pattern.compile(
            "[\\p{L}\\p{N}\\p{P}\\p{S}&&[^\\u115F\\u1160\\u2800\\u3164\\uFFA0]]");

    // Validate new decisions here so older snapshots remain readable with their original notes.
    static Event forAction(Action action, Instant at, String note, Actor actor) {
        if (action == Action.REJECT) {
            if (note == null || !VISIBLE.matcher(note).find()) {
                throw new IllegalArgumentException("请填写可见的驳回意见");
            }
            int start = 0, end = note.length();
            while (start < end && isSpace(note.charAt(start))) start++;
            while (end > start && isSpace(note.charAt(end - 1))) end--;
            note = note.substring(start, end);
        }
        return new Event(action, at, note, actor);
    }

    private static boolean isSpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\uFEFF';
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
