package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.relaydesk.domain.Receipt;
import io.relaydesk.domain.ReceiptStatus;
import io.relaydesk.domain.Task;
import io.relaydesk.domain.Template;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

import static io.relaydesk.SnapshotIsolation.Code.*;
import static io.relaydesk.domain.Action.*;
import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.ReceiptStatus.*;
import static io.relaydesk.domain.Status.COMPLETED;
import static io.relaydesk.domain.Status.EXPIRED;
import static org.assertj.core.api.Assertions.*;

class HistoricalAudienceTest {
    private static final Instant START = Instant.parse("2099-12-30T22:00:00Z");
    private static final Instant DUE = Instant.parse("2099-12-30T23:59:00Z");
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2099-12-31T00:00:01Z"), ZoneOffset.UTC);
    private final EmbeddedDatabase db = new EmbeddedDatabaseBuilder().generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2).addScript("classpath:schema.sql").build();
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final JdbcClient jdbc = JdbcClient.create(db);
    private final TaskStore store = new TaskStore(jdbc, json);
    private final ScheduledDelivery worker = new ScheduledDelivery(store, CLOCK);

    @AfterEach
    void shutdown() {
        db.shutdown();
    }

    private static Task approve(Task task) {
        return task.apply(SUBMIT, 1, "", START, AUTHOR)
                .apply(APPROVE, 2, "", START, REVIEWER)
                .apply(CONFIRM, 3, "", START, VERIFIER);
    }

    private static Task approved(String id) {
        return approve(Task.create(id, "历史名单", TemplateCatalog.require("arrival"), List.of("demo-010"), START, AUTHOR));
    }

    private void save(Task original, ObjectNode snapshot) {
        store.insert(original.id(), "{}", original);
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = ?")
                .params(snapshot.toString(), original.id()).update();
    }

    private void assertUnchanged(Task task, ObjectNode expected) {
        assertThat(jdbc.sql("SELECT snapshot FROM message_task WHERE task_id = ?").param(task.id())
                .query(String.class).single()).isEqualTo(expected.toString());
    }

    @ParameterizedTest
    @CsvSource({"event,调研截止日期", "survey,活动日期"})
    void distinguishTheExplicitV1VersionFromMissingFieldsWithoutRewritingHistory(String id, String otherLabel) {
        Template current = TemplateCatalog.require(id);
        var field = current.dateVariable();
        String suffix = "：2099-12-30。";
        Template v1 = new Template(id, "旧版", current.channel(), "定制正文。" + field.label() + suffix);
        Task explicit = approve(Task.create("explicit", "明确版本", v1, List.of("demo-007"), START, AUTHOR))
                .apply(DISPATCH, 4, "", START, AUTHOR);
        ObjectNode first = json.valueToTree(explicit);
        save(explicit, first);

        Template legacy = new Template(id, "旧版", current.channel(), "其他文案。" + otherLabel + suffix);
        Task inferred = Task.create("inferred", "历史正文", legacy, List.of("demo-007"), START, AUTHOR);
        ObjectNode second = json.valueToTree(inferred);
        second.remove(List.of("templateVersion", "variables"));
        save(inferred, second);

        String preserved = v1.content() + "\r\n\t \u00a0\u3000";
        for (String name : List.of("clean", "lost", "changed")) {
            Task plan = approve(Task.create(name, "定时发送", current, List.of("demo-007"), START, AUTHOR,
                    Map.of(field.key(), "2099-12-30"))).schedule(4, DUE, START, AUTHOR);
            ObjectNode saved = json.valueToTree(plan);
            saved.put("content", preserved);
            if (name.equals("lost")) saved.remove(List.of("templateVersion", "variables"));
            if (name.equals("changed")) saved.putObject("variables").put(field.key(), "2099-12-31");
            save(plan, saved);
        }

        worker.run(null);
        worker.tick();
        assertThat(store.checked(explicit.id())).isEqualTo(explicit);
        assertThat(store.checked(inferred.id())).isEqualTo(inferred);
        assertUnchanged(explicit, first);
        assertUnchanged(inferred, second);
        assertThat(store.checked("clean").status()).isEqualTo(EXPIRED);
        assertThat(store.checked("clean").content()).isEqualTo(preserved);
        assertThat(store.diagnostics().items()).containsExactlyInAnyOrder(
                new SnapshotIsolation.Item("lost", BODY_DATE_MISMATCH),
                new SnapshotIsolation.Item("changed", BODY_DATE_MISMATCH));
        assertThat(worker.snapshot().dispatched()).isZero();
    }

    private static List<Receipt> invalid(String type, ReceiptStatus state) {
        return switch (type) {
            case "blocked" -> List.of(new Receipt("demo-013", state == WAITING ? BLOCKED : state));
            case "duplicates" -> List.of(new Receipt("demo-010", state), new Receipt("demo-010", state));
            case "over-limit" -> IntStream.rangeClosed(101, 201).mapToObj(i -> new Receipt("demo-" + i, state)).toList();
            default -> throw new IllegalArgumentException(type);
        };
    }

    private ObjectNode withReceipts(Task task, List<Receipt> receipts) {
        ObjectNode saved = json.valueToTree(task);
        saved.set("receipts", json.valueToTree(receipts));
        return saved;
    }

    @ParameterizedTest
    @ValueSource(strings = {"blocked", "duplicates", "over-limit"})
    void stopTheWholeListBeforeManualAndAutomaticDispatch(String type) throws Exception {
        Task plan = approved("plan").schedule(4, DUE, START, AUTHOR);
        var list = invalid(type, WAITING);
        var saved = withReceipts(plan, list);
        save(plan, saved);
        Task approved = approved("manual");
        var damaged = withReceipts(approved, list);
        save(approved, damaged);
        worker.run(null);
        worker.tick();
        assertThat(store.diagnostics().items()).containsExactlyInAnyOrder(
                new SnapshotIsolation.Item("plan", INVALID_RECIPIENT_LIST),
                new SnapshotIsolation.Item("manual", INVALID_RECIPIENT_LIST));
        assertThatThrownBy(() -> store.checked("manual")).isInstanceOf(SnapshotIsolation.IsolatedTask.class);
        assertThat(worker.snapshot().dispatched()).isZero();
        assertUnchanged(plan, saved);
        assertUnchanged(approved, damaged);

        Task manual = json.treeToValue(damaged, Task.class);
        Task timer = json.treeToValue(saved, Task.class);
        assertThatIllegalStateException().isThrownBy(() -> manual.apply(DISPATCH, 4, "", DUE, AUTHOR));
        assertThatIllegalStateException().isThrownBy(() -> timer.processDue(DUE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"blocked", "duplicates", "over-limit"})
    void keepCompletedEvidenceButRejectAnInvalidRetryOrReapplication(String type) {
        Task done = approved("original").apply(DISPATCH, 4, "", START, AUTHOR);
        var saved = withReceipts(done, invalid(type, FAILED));
        save(done, saved);
        worker.run(null);
        var headers = new HttpHeaders();
        headers.set("X-Relay-Actor", "AUTHOR");
        var api = TestApis.tasks(store, CLOCK);
        assertThatIllegalStateException().isThrownBy(() -> api.retryDraft("original", new TaskCommands.SourceVersion(5L), headers))
                .withMessageContaining("失败名单");
        Task cancelled = done.retryDraft("cancelled", 5, START, AUTHOR).apply(CANCEL, 1, "", START, AUTHOR);
        assertThatIllegalStateException().isThrownBy(() -> cancelled.reapply("next", store.checked("original"), 2, 1, START, AUTHOR))
                .withMessageContaining("失败名单");
        assertThat(store.list()).hasSize(1);
        assertThat(store.checked("original").status()).isEqualTo(COMPLETED);
        assertUnchanged(done, saved);
        var report = TestApis.workbench(store, jdbc, CLOCK).report(null).getBody();
        assertThat(report.unresolved().get(0).followUp()).isEqualTo("失败名单异常，请核对");
    }

    @Test
    void aCompletedRetryWithNoActualAttemptsIsNotTheLastDelivery() {
        Task first = approved("first").apply(DISPATCH, 4, "", START, AUTHOR);
        Task retry = approve(first.retryDraft("retry", 5, START, AUTHOR)).apply(DISPATCH, 4, "", START, AUTHOR);
        save(first, withReceipts(first, List.of(new Receipt("demo-013", FAILED))));
        var saved = withReceipts(retry, List.of(new Receipt("demo-013", BLOCKED)));
        save(retry, saved);
        worker.run(null);
        var report = TestApis.workbench(store, jdbc, CLOCK).report(null).getBody();
        assertThat(report.retry().attempted).isZero();
        assertThat(report.total().remaining).isOne();
        assertThat(report.unresolved().get(0).lastDeliveryId()).isEqualTo(first.id());
        assertThat(report.unresolved().get(0).followUp()).isEqualTo("重试未实际投递，请核对");
        assertUnchanged(retry, saved);
    }

    @Test
    void aValidHundredPersonScheduleAndMixedRetryStillDispatch() throws Exception {
        var recipients = IntStream.rangeClosed(101, 200).mapToObj(i -> "demo-" + i).toList();
        Task plan = approve(Task.create("large", "上限", TemplateCatalog.require("arrival"), recipients, START, AUTHOR))
                .schedule(4, DUE, START, AUTHOR);
        store.insert(plan.id(), "{}", plan);
        worker.run(null);
        worker.tick();
        assertThat(store.checked("large").status()).isEqualTo(COMPLETED);
        assertThat(store.checked("large").receipts()).hasSize(100);

        Task first = approved("first").apply(DISPATCH, 4, "", START, AUTHOR);
        Task old = json.treeToValue(withReceipts(first,
                List.of(new Receipt("demo-013", FAILED), new Receipt("demo-010", FAILED))), Task.class);
        var retry = approve(old.retryDraft("retry", 5, START, AUTHOR)).apply(DISPATCH, 4, "", START, AUTHOR);
        assertThat(retry.receipts()).containsExactly(new Receipt("demo-013", BLOCKED), new Receipt("demo-010", DELIVERED));
        var report = new DeliveryReport(null, CLOCK.instant());
        report.add(retry);
        report.add(old);
        var summary = report.finish(0);
        assertThat(summary.retry().attempted).isOne();
        var remaining = summary.unresolved().get(0);
        assertThat(remaining.lastDeliveryId()).isEqualTo("retry");
        assertThat(remaining.recipients()).containsExactly("demo-013");
        assertThat(remaining.recipientOverrides()).containsEntry("demo-013",
                new DeliveryReport.RecipientDelivery("first", "RECIPIENT_BLOCKED", "重试被拦截，未实际投递"));
    }

    @Test
    void onlyUnattemptedRecipientsUseTheOriginalDeliveryInAMixedRetry() throws Exception {
        Task first = approved("first").apply(DISPATCH, 4, "", START, AUTHOR);
        Task old = json.treeToValue(withReceipts(first,
                List.of(new Receipt("demo-013", FAILED), new Receipt("demo-010", FAILED), new Receipt("demo-020", FAILED))), Task.class);
        var retry = approve(old.retryDraft("retry", 5, START, AUTHOR)).apply(DISPATCH, 4, "", START, AUTHOR);
        assertThat(retry.receipts()).containsExactly(new Receipt("demo-013", BLOCKED), new Receipt("demo-010", DELIVERED),
                new Receipt("demo-020", FAILED, "手机号码已停用"));
        var report = new DeliveryReport(null, CLOCK.instant());
        report.add(retry);
        report.add(old);
        var summary = report.finish(0);
        assertThat(summary.retry().attempted).isEqualTo(2);
        assertThat(summary.unresolved().get(0).lastDeliveryId()).isEqualTo("retry");
        assertThat(summary.unresolved().get(0).recipients()).containsExactly("demo-013", "demo-020");
        assertThat(summary.unresolved().get(0).recipientOverrides()).hasSize(1)
                .containsEntry("demo-013", new DeliveryReport.RecipientDelivery("first", "RECIPIENT_BLOCKED", "重试被拦截，未实际投递"));
    }
}
