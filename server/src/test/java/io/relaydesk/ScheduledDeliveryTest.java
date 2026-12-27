package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Action;
import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.Status.*;
import static org.assertj.core.api.Assertions.assertThat;

class ScheduledDeliveryTest {
    private static final Instant DUE = Instant.parse("2028-01-03T08:30:45Z");
    private static final String FIRST = "timer-1";
    private static final String LAST = "timer-" + (TaskStore.BATCH_SIZE + 1);
    private final EmbeddedDatabase db = new EmbeddedDatabaseBuilder().generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2).addScript("classpath:schema.sql").build();
    private final JdbcClient jdbc = JdbcClient.create(db);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final TaskStore client = new TaskStore(jdbc, json);
    private Instant now = DUE;
    private final Clock clock = new Clock() {
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        public Instant instant() { return now; }
    };

    @BeforeEach
    void scheduleOneMoreThanAFullBatch() {
        Instant start = DUE.minusSeconds(30);
        for (int i = 1; i <= TaskStore.BATCH_SIZE + 1; i++) {
            String id = "timer-" + i;
            Task task = Task.create(id, "到站提醒", TemplateCatalog.require("arrival"), List.of("demo-007"), start, AUTHOR)
                    .apply(Action.SUBMIT, 1, "", start, AUTHOR)
                    .apply(Action.APPROVE, 2, "", start, REVIEWER)
                    .apply(Action.CONFIRM, 3, "", start, VERIFIER)
                    .schedule(4, DUE, start, AUTHOR);
            client.insert(id, "{}", task);
        }
    }

    @AfterEach
    void shutdown() {
        db.shutdown();
    }

    enum CancelAt { BEFORE_READ, BEFORE_CONDITIONAL_WRITE }

    @ParameterizedTest
    @EnumSource(CancelAt.class)
    void cancellationAfterSelectionCannotPushTheNextTaskPastItsDeadline(CancelAt point) {
        now = DUE.plusSeconds(297);
        Task first = client.get(FIRST);
        Task cancelled = first.apply(Action.CANCEL, first.version(), "", now, AUTHOR);
        Task last = client.get(LAST);
        // A separate store commits the cancellation in the precise gap under test.
        var worker = new ScheduledDelivery(new TaskStore(jdbc, json) {
            @Override Task get(String id) {
                if (FIRST.equals(id) && point == CancelAt.BEFORE_READ) client.replace(cancelled, first.version());
                return super.get(id);
            }

            @Override boolean replaceIfCurrent(Task task, long version) {
                if (FIRST.equals(task.id()) && point == CancelAt.BEFORE_CONDITIONAL_WRITE) {
                    client.replace(cancelled, first.version());
                    boolean written = super.replaceIfCurrent(task, version);
                    assertThat(written).isFalse();
                    return written;
                }
                return super.replaceIfCurrent(task, version);
            }
        }, clock);

        worker.tick();
        assertThat(client.get(FIRST)).isEqualTo(cancelled);
        assertThat(client.get(LAST)).isEqualTo(last);
        assertThat(client.list()).filteredOn(task -> task.status() == COMPLETED).hasSize(TaskStore.BATCH_SIZE - 1);
        now = DUE.plusSeconds(299);
        worker.tick();
        Task sent = client.get(LAST);
        assertThat(sent.status()).isEqualTo(COMPLETED);
        assertThat(sent).isEqualTo(last.dispatchDue(now));
        now = DUE.plusSeconds(301);
        worker.tick();
        assertThat(client.get(LAST)).isEqualTo(sent);
        assertThat(client.get(FIRST)).isEqualTo(cancelled);
    }

    @Test
    void anUnreadableSnapshotAndStaleRowsDoNotStarveLaterTasksOrPreventRecovery() {
        Task first = client.get(FIRST);
        // Leave the entire first batch in the queue, with both a read error and rejected writes.
        jdbc.sql("UPDATE message_task SET snapshot = '{' WHERE task_id = ?").param(FIRST).update();
        jdbc.sql("UPDATE message_task SET revision = revision + 1 WHERE seq BETWEEN 2 AND ?")
                .param(TaskStore.BATCH_SIZE).update();
        var worker = new ScheduledDelivery(client, clock);
        worker.tick();
        assertThat(client.get(LAST).status()).isEqualTo(SCHEDULED);
        now = DUE.plusSeconds(2);
        worker.tick();
        Task sent = client.get(LAST);
        assertThat(sent.status()).isEqualTo(COMPLETED);
        assertThat(client.get("timer-2").status()).isEqualTo(SCHEDULED);

        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = ?").params(client.write(first), FIRST).update();
        jdbc.sql("UPDATE message_task SET revision = ? WHERE seq BETWEEN 2 AND ?")
                .params(first.version(), TaskStore.BATCH_SIZE).update();
        now = DUE.plusSeconds(4);
        worker.tick();
        assertThat(client.get(FIRST)).isEqualTo(first.dispatchDue(now));
        assertThat(client.get(LAST)).isEqualTo(sent);
        assertThat(client.list()).allMatch(task -> task.status() == COMPLETED);
    }
}
