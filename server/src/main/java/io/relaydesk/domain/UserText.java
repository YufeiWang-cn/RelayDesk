package io.relaydesk.domain;

import java.util.regex.Pattern;

/** Check new user input without changing how saved snapshots are read. */
final class UserText {
    // Exclude blank Hangul fillers and blank Braille, classified as letters or symbols.
    private static final Pattern VISIBLE = Pattern.compile(
            "[\\p{L}\\p{N}\\p{P}\\p{S}&&[^\\u115F\\u1160\\u2800\\u3164\\uFFA0]]");

    private UserText() {}

    static String requireVisible(String input, String field) {
        if (input == null || !VISIBLE.matcher(input).find()) {
            throw new IllegalArgumentException("请填写可见的" + field);
        }
        int start = 0, end = input.length();
        while (start < end && isSpace(input.charAt(start))) start++;
        while (end > start && isSpace(input.charAt(end - 1))) end--;
        return input.substring(start, end);
    }

    private static boolean isSpace(char c) {
        return Character.isWhitespace(c) || Character.isSpaceChar(c) || c == '\uFEFF';
    }
}
