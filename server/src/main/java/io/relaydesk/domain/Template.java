package io.relaydesk.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Map;

/** Only the catalog supplies prose, labels and variable names. */
public record Template(String id, String name, Channel channel, String content,
                       int version, DateVariable dateVariable) {
    public record DateVariable(String key, String label) {}
    record Rendered(String content, Map<String, String> variables) {}

    public static final DateVariable DEADLINE = new DateVariable("deadline", "调研截止日期");
    public static final DateVariable EVENT_DATE = new DateVariable("eventDate", "活动日期");

    public Template(String id, String name, Channel channel, String content) {
        this(id, name, channel, content, 1, null);
    }

    public Template {
        if (id == null || id.isBlank() || name == null || name.isBlank()
                || channel == null || content == null || content.isBlank() || version < 1) {
            throw new IllegalArgumentException("模板信息不完整");
        }
    }

    Rendered render(Map<String, ?> inputs, Instant now) {
        if (now == null) throw new IllegalArgumentException("缺少操作时间");
        if (dateVariable == null) {
            if (inputs != null && !inputs.isEmpty()) {
                throw new IllegalArgumentException("此模板不接受变量");
            }
            return new Rendered(content, Map.of());
        }
        String label = dateVariable.label();
        if (inputs == null || inputs.size() != 1 || !(inputs.get(dateVariable.key()) instanceof String value)) {
            throw new IllegalArgumentException("此模板仅接受一项字符串变量：" + label);
        }
        try {
            if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) throw invalidDate(label);
            if (LocalDate.parse(value).isBefore(LocalDate.ofInstant(now, ZoneOffset.UTC))) {
                throw new IllegalArgumentException(label + "不能早于今天（UTC）");
            }
        } catch (DateTimeParseException e) {
            throw invalidDate(label);
        }
        return new Rendered(content + label + "：" + value + "。", Map.of(dateVariable.key(), value));
    }

    private static IllegalArgumentException invalidDate(String label) {
        return new IllegalArgumentException(label + "必须是有效日期，格式为 YYYY-MM-DD");
    }
}
