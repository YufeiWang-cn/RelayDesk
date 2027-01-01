package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Status;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FollowUpPolicyTest {
    private record Case(String expected, boolean isolated, boolean sent, Status latest,
                        boolean bodyExpired, boolean invalidRecipients, String member) {}

    @Test
    void agreesWithTheLegacyBrowserForEveryStatusAndCompetingReasons() throws IOException {
        var mapper = new ObjectMapper();
        Set<String> covered = new HashSet<>();
        Set<Status> stages = new HashSet<>();
        try (var input = getClass().getResourceAsStream("/delivery-follow-up-cases.json")) {
            for (var c : mapper.readValue(input, Case[].class)) {
                var policy = new FollowUpPolicy(c.isolated(), c.sent(), c.latest(), c.bodyExpired(), c.invalidRecipients());
                var advice = c.member() == null ? policy.forTask()
                        : policy.forRecipient(false, c.member().equals("memberBlocked"));
                assertThat(advice.code()).as(c.toString()).isEqualTo(c.expected());
                covered.add(advice.code());
                if (c.latest() != null) stages.add(c.latest());
            }
        }
        assertThat(stages).containsExactlyInAnyOrder(Status.values());
        try (var input = getClass().getResourceAsStream("/delivery-follow-up.json")) {
            var rules = mapper.readValue(input, FollowUpPolicy.Advice[].class);
            assertThat(rules).extracting(FollowUpPolicy.Advice::code).containsExactlyInAnyOrderElementsOf(covered);
            assertThat(rules).extracting(FollowUpPolicy.Advice::label).doesNotHaveDuplicates();
            for (var rule : rules) {
                assertThat(rule.code()).matches("[A-Z_]+");
                assertThat(rule.label()).isNotBlank().doesNotContain(",", "\n", "\r", "\"");
            }
        }
    }
}
