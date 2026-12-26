package io.relaydesk;

import io.relaydesk.domain.Action;
import io.relaydesk.domain.Actor;
import io.relaydesk.domain.ReceiptStatus;
import io.relaydesk.domain.Status;
import io.relaydesk.domain.Task;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:examples")
class DemoTasksTest {
    @Test
    void startupPreservesExistingDecisionsAndHistory(@Autowired DemoTasks samples,
                                                      @Autowired TaskStore store,
                                                      @Autowired Clock clock) {
        List<Task> initial = store.list();
        assertThat(initial).hasSize(8);
        assertThat(initial.get(0).status()).isEqualTo(Status.PENDING);
        assertThat(initial.get(2).receipts()).extracting(r -> r.status())
                .contains(ReceiptStatus.FAILED, ReceiptStatus.BLOCKED, ReceiptStatus.DELIVERED);
        Task first = initial.get(0);
        Task changed = first.apply(Action.APPROVE, first.version(), null, clock.instant(), Actor.REVIEWER);
        store.replace(changed, first.version());
        List<Task> beforeRestart = store.list();

        samples.run(null);

        assertThat(store.list()).isEqualTo(beforeRestart);
        assertThat(store.get(first.id())).isEqualTo(changed);
    }
}
