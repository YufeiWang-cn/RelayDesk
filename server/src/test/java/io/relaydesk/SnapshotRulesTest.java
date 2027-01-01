package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.SnapshotIsolation.Peer;
import io.relaydesk.SnapshotIsolation.RetryFacts;
import io.relaydesk.SnapshotIsolation.Source;
import io.relaydesk.domain.Task;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

import static io.relaydesk.SnapshotIsolation.Code.*;
import static io.relaydesk.domain.Action.*;
import static io.relaydesk.domain.Actor.*;
import static org.assertj.core.api.Assertions.assertThat;

class SnapshotRulesTest {
    @Test
    void theSameDecodedTaskIsValidatedAgainstEachSetOfFactsWithoutDatabaseAccess() throws Exception {
        var json = new ObjectMapper().findAndRegisterModules();
        var rules = new SnapshotIsolation(json);
        var now = Instant.parse("2099-12-30T12:00:00Z");
        var original = Task.create("source", "original", TemplateCatalog.require("arrival"), List.of("demo-010"), now, AUTHOR)
                .apply(SUBMIT, 1, "", now, AUTHOR).apply(APPROVE, 2, "", now, REVIEWER)
                .apply(CONFIRM, 3, "", now, VERIFIER).apply(DISPATCH, 4, "", now, AUTHOR);
        var source = new Source(json.writeValueAsString(original), original.version());
        var first = original.retryDraft("first", 5, now, AUTHOR).apply(CANCEL, 1, "", now, AUTHOR);
        var peer = new Peer(first.id(), first.version(), json.writeValueAsString(first), false);
        var current = first.reapply("second", original, 2, 1, now, AUTHOR);
        var complete = new RetryFacts("source", null, source, List.of(peer), false);
        assertThat(rules.inspect(current, complete).required()).isEqualTo(current);
        assertThat(rules.canInsertRetry(current, original, complete.peers())).isTrue();
        var missing = new RetryFacts("source", null, source, List.of(), false);
        assertThat(rules.inspect(current, missing).error()).isEqualTo(RETRY_HISTORY_CONFLICT);
        assertThat(rules.canInsertRetry(current, original, missing.peers())).isFalse();
        var absent = new RetryFacts("source", null, null, List.of(peer), false);
        assertThat(rules.inspect(current, absent).error()).isEqualTo(RETRY_SOURCE_UNAVAILABLE);
        assertThat(rules.inspect(current, complete).required()).isEqualTo(current);
    }
}
