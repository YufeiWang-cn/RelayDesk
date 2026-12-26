package io.relaydesk.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;

/** A task keeps the policy it was approved with, including across restarts. */
public record DeliveryPolicy(int maxDelayMinutes, LateAction onLate) {
    public enum LateAction { EXPIRE, HOLD }

    public DeliveryPolicy {
        if (maxDelayMinutes < 1 || onLate == null) {
            throw new IllegalArgumentException("投递策略不完整");
        }
    }

    public static DeliveryPolicy forTemplate(String id) {
        return switch (id) {
            case "arrival" -> new DeliveryPolicy(5, LateAction.EXPIRE);
            case "event" -> new DeliveryPolicy(15, LateAction.EXPIRE);
            case "survey", "exhibition" -> new DeliveryPolicy(30, LateAction.HOLD);
            case "welcome" -> new DeliveryPolicy(60, LateAction.HOLD);
            case "weekly" -> new DeliveryPolicy(120, LateAction.HOLD);
            default -> new DeliveryPolicy(15, LateAction.HOLD);
        };
    }

    boolean overdue(Instant scheduledAt, Instant now) {
        return now.isAfter(scheduledAt.plusSeconds(maxDelayMinutes * 60L));
    }

    /** The first invalid instant, independent of the host time zone and the schedule's offset. */
    static Instant dateLimit(Map<String, String> variables) {
        String value = variables.get(Template.DEADLINE.key());
        if (value == null) value = variables.get(Template.EVENT_DATE.key());
        return value == null ? null : LocalDate.parse(value).plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC);
    }
}
