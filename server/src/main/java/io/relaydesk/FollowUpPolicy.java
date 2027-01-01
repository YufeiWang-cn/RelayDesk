package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Status;
import java.io.IOException;
import java.util.List;

/** The first matching row wins. Both the API and legacy browser reports use this table. */
record FollowUpPolicy(boolean isolated, boolean sent, Status latest, boolean bodyExpired, boolean invalidRecipients) {
    record Advice(List<String> when, String code, String label) {}
    private static final List<Advice> RULES = load();

    private static List<Advice> load() {
        try (var input = FollowUpPolicy.class.getResourceAsStream("/delivery-follow-up.json")) {
            return List.of(new ObjectMapper().readValue(input, Advice[].class));
        } catch (IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    Advice forTask() {
        return match(null);
    }

    Advice forRecipient(boolean attempted, boolean blocked) {
        return match(attempted ? null : blocked ? "memberBlocked" : "memberSkipped");
    }

    private Advice match(String member) {
        for (var rule : RULES) {
            for (String fact : rule.when()) {
                boolean applies = switch (fact) {
                    case "isolated" -> isolated;
                    case "sent" -> sent;
                    case "bodyExpired" -> bodyExpired;
                    case "invalidRecipients" -> invalidRecipients;
                    case "noRetry" -> latest == null;
                    case "memberBlocked", "memberSkipped" -> fact.equals(member);
                    default -> latest != null && fact.equals(latest.name());
                };
                if (applies) return rule;
            }
        }
        throw new IllegalStateException("缺少重试跟进规则");
    }
}
