package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import static io.relaydesk.domain.Action.*;
import static io.relaydesk.domain.Actor.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:workbench;DB_CLOSE_DELAY=-1", "relaydesk.seed=false"})
@AutoConfigureMockMvc
@Transactional
class WorkbenchApiTest {
    private static final Instant NOW = Instant.parse("2099-01-03T08:30:45.123456789Z");
    private static final List<String> RECIPIENTS = List.of("demo-001", "demo-010", "demo-020", "demo-013",
            "demo-030", "demo-040", "demo-050", "demo-060", "demo-070", "demo-080");

    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;
    @Autowired TaskStore store;

    @Test
    void englishSampleSearchRetainsOriginalTitlesAndDoesNotTranslateUserTasks() throws Exception {
        String title = "自提点到站通知";
        for (var id : List.of("RD-1006", "user")) {
            save(Task.create(id, title, TemplateCatalog.require("arrival"), RECIPIENTS, NOW, AUTHOR));
        }
        mvc.perform(summary().param("q", "  PICKUP  ")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.rows[0].id").value("RD-1006"))
                .andExpect(jsonPath("$.rows[0].title").value(title));
        mvc.perform(summary().param("q", title)).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(2));
        Task renamed = store.checked("RD-1006").edit(1, "Changed", TemplateCatalog.require("arrival"), RECIPIENTS, NOW, AUTHOR);
        store.replace(renamed, 1);
        mvc.perform(summary().param("q", "pickup")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0));
    }

    @Test
    void summaryFiltersBeforePagingAndKeepsCountsGlobalWithoutReturningMessageBodies() throws Exception {
        for (int i = 1; i <= 4; i++) {
            Task pending = draft("RD-S" + i).apply(SUBMIT, 1, "", NOW, AUTHOR);
            save(i % 2 == 0 ? pending.apply(APPROVE, 2, "", NOW, REVIEWER) : pending);
        }
        save(Task.create("mail", "周末活动", TemplateCatalog.require("weekly"), List.of("demo-010"), NOW, AUTHOR)
                .apply(SUBMIT, 1, "", NOW, AUTHOR));
        save(approve(draft("approved")));
        save(deliver(draft("completed")));
        for (int i = 1; i <= 5; i++) save(draft("other-" + i));

        mvc.perform(summary()).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.rows.length()").value(8)).andExpect(jsonPath("$.rows[0].id").value("other-5"))
                .andExpect(jsonPath("$.rows[0].recipientCount").value(10))
                .andExpect(jsonPath("$.rows[0].content").doesNotExist())
                .andExpect(jsonPath("$.rows[0].receipts").doesNotExist())
                .andExpect(jsonPath("$.rows[0].events").doesNotExist())
                .andExpect(jsonPath("$.token").value(token()));
        mvc.perform(summary().param("stage", "AUDIT").param("channel", "SMS").param("q", "  周末活动  ")
                        .param("page", "2").param("size", "2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.total").value(4)).andExpect(jsonPath("$.all").value(12))
                .andExpect(jsonPath("$.audit").value(5)).andExpect(jsonPath("$.approved").value(1))
                .andExpect(jsonPath("$.completed").value(1)).andExpect(jsonPath("$.isolated").value(0))
                .andExpect(jsonPath("$.rows[*].id", contains("RD-S2", "RD-S1")));
        mvc.perform(summary().param("q", "rd-s").param("stage", "REVIEW").param("page", "99"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.rows[*].id", contains("RD-S4", "RD-S2")));
        mvc.perform(summary().param("q", "%")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0)).andExpect(jsonPath("$.rows").isEmpty());
        mvc.perform(get("/api/tasks")).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(12))
                .andExpect(jsonPath("$[0].receipts.length()").value(10));
    }

    @Test
    void malformedSummaryParametersCannotFallBackToAFullList() throws Exception {
        for (var request : List.of(summary().param("size", "101"), summary().param("page", "0"),
                summary().param("page", "2147483648"), summary().param("channel", "VOICE"),
                summary().param("stage", "UNKNOWN"), summary().param("q", "a", "b"), summary().param("limit", "3"))) {
            mvc.perform(request).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").isNotEmpty());
        }
    }

    @Test
    void versionConflictsAndReplaysCannotOverwriteTheProjectionOrAdvanceItsToken() throws Exception {
        String empty = token();
        Task original = save(draft("edited"));
        String created = token();
        assertThat(created).isNotEqualTo(empty);
        Task edited = original.edit(1, "改用邮件", TemplateCatalog.require("weekly"), List.of("demo-007"), NOW, AUTHOR);
        store.replace(edited, 1);
        String updated = token();
        assertThat(updated).isNotEqualTo(created);
        assertThat(store.replaceIfCurrent(original.apply(SUBMIT, 1, "", NOW, AUTHOR), 1)).isFalse();
        assertThat(store.replay(original.id(), "{}").orElseThrow().task()).isEqualTo(edited);
        mvc.perform(summary()).andExpect(status().isOk()).andExpect(jsonPath("$.token").value(updated))
                .andExpect(jsonPath("$.rows[0].version").value(2)).andExpect(jsonPath("$.rows[0].status").value("DRAFT"))
                .andExpect(jsonPath("$.rows[0].title").value("改用邮件")).andExpect(jsonPath("$.rows[0].channel").value("EMAIL"))
                .andExpect(jsonPath("$.rows[0].recipientCount").value(1)).andExpect(jsonPath("$.audit").value(0));
        assertThat(token()).isEqualTo(updated);
        assertThat(new TaskStore(jdbc, json).changeToken()).isNotEqualTo(empty);
    }

    @Test
    void familyFindsTheOriginSiblingsAndDirectSuccessorsWithoutIncludingUnrelatedTasks() throws Exception {
        Task source = save(draft("source").apply(SUBMIT, 1, "", NOW, AUTHOR).apply(REJECT, 2, "核对名单", NOW, REVIEWER));
        Task first = save(source.revise("rev1", 3, NOW, AUTHOR).apply(CANCEL, 1, "", NOW, AUTHOR));
        Task second = save(deliver(first.reapply("rev2", source, 2, 1, NOW, AUTHOR)));
        save(second.retryDraft("retry", second.version(), NOW, AUTHOR));
        save(draft("unrelated"));
        mvc.perform(get("/api/tasks/rev2/family")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Relay-List-Token", store.changeToken()))
                .andExpect(header().string("X-Relay-Report-Token", store.reportToken()))
                .andExpect(jsonPath("$[*].id", contains("rev2", "source", "rev1", "retry")))
                .andExpect(jsonPath("$[0].receipts.length()").value(10))
                .andExpect(jsonPath("$[2].status").value("CANCELLED"))
                .andExpect(jsonPath("$[3].sourceTaskId").value("rev2"));
        mvc.perform(get("/api/tasks/missing/family")).andExpect(status().isNotFound());
        mvc.perform(get("/api/tasks/rev2/family-versions")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$[*].id", org.hamcrest.Matchers.containsInAnyOrder("rev2", "source", "rev1", "retry")))
                .andExpect(jsonPath("$[?(@.id == 'retry')].version", contains(1)))
                .andExpect(jsonPath("$[*].receipts").isEmpty())
                .andExpect(jsonPath("$[*].content").isEmpty());
        jdbc.sql("UPDATE message_task SET summary_issue='PROJECTION_FAILED' WHERE task_id='rev1'").update();
        mvc.perform(get("/api/tasks/rev2/family")).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].id", contains("rev2", "source", "retry")));
        mvc.perform(get("/api/tasks/rev2/family-versions")).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].id", org.hamcrest.Matchers.containsInAnyOrder("source", "rev2", "retry")));
        mvc.perform(get("/api/tasks/rev1/family-versions")).andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
        mvc.perform(get("/api/tasks/missing/family-versions")).andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void reportTokenIgnoresOrdinaryDraftEditsButTracksDeliveryAndChangesToRetryAdvice() throws Exception {
        String initial = store.reportToken();
        String before = token();
        Task t = save(draft("sample"));
        t = store.replace(t.edit(1, "新标题", TemplateCatalog.require("arrival"), RECIPIENTS, NOW, AUTHOR), 1);
        t = store.replace(t.apply(SUBMIT, 2, "", NOW, AUTHOR), 2);
        t = store.replace(t.apply(APPROVE, 3, "", NOW, REVIEWER), 3);
        t = store.replace(t.apply(CONFIRM, 4, "", NOW, VERIFIER), 4);
        assertThat(token()).isNotEqualTo(before);
        mvc.perform(summary()).andExpect(jsonPath("$.reportToken").value(initial));
        Task source = store.replace(t.apply(DISPATCH, 5, "", NOW, AUTHOR), 5);
        String delivered = store.reportToken();
        assertThat(delivered).isNotEqualTo(initial);
        Task retry = save(source.retryDraft("retry-sample", 6, NOW, AUTHOR));
        String applied = store.reportToken();
        assertThat(applied).isNotEqualTo(delivered);
        store.replace(retry.apply(CANCEL, 1, "", NOW, AUTHOR), 1);
        assertThat(store.reportToken()).isNotEqualTo(applied);
        mvc.perform(summary()).andExpect(jsonPath("$.reportToken").value(store.reportToken()));
        mvc.perform(get("/api/delivery-report")).andExpect(jsonPath("$.unresolved[0].followUp").value("可重新申请"))
                .andExpect(header().string("X-Relay-Report-Token", store.reportToken()));
    }

    @Test
    void aReportCannotClaimAChangeThatArrivedAfterReadingItsRows() {
        Task later = deliver(draft("after-scan"));
        var concurrent = new TaskStore(jdbc, json) {
            @Override
            int forReport(Consumer<Task> accept) {
                int isolated = super.forReport(accept);
                insert(later.id(), "{}", later);
                return isolated;
            }
        };
        var response = TestApis.workbench(concurrent, jdbc, Clock.fixed(NOW, ZoneOffset.UTC)).report(null);
        assertThat(response.getBody().total().tasks).isZero();
        assertThat(response.getHeaders().getFirst("X-Relay-Report-Token")).isNull();
        assertThat(store.checked(later.id())).isEqualTo(later);
    }

    @Test
    void reportMatchesEachFailureToItsOwnDeliveredRetryAndKeepsChannelComparisonsGlobal() throws Exception {
        Task source = save(deliver(draft("original")));
        Task first = save(source.retryDraft("withdrawn", source.version(), NOW, AUTHOR).apply(CANCEL, 1, "", NOW, AUTHOR));
        mvc.perform(get("/api/delivery-report")).andExpect(status().isOk())
                .andExpect(jsonPath("$.unresolved[0].followUp").value("可重新申请"));
        save(deliver(first.reapply("sent", source, 2, 1, NOW, AUTHOR)));
        for (String id : List.of("arrival", "weekly")) {
            save(deliver(Task.create(id, "同一收件人", TemplateCatalog.require(id), List.of("demo-010"), NOW, AUTHOR)));
        }
        mvc.perform(get("/api/delivery-report").param("channel", "SMS")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.observedAt").isNotEmpty())
                .andExpect(jsonPath("$.total.tasks").value(2)).andExpect(jsonPath("$.total.attempted").value(10))
                .andExpect(jsonPath("$.total.failed").value(9)).andExpect(jsonPath("$.total.delivered").value(1))
                .andExpect(jsonPath("$.total.blocked").value(1)).andExpect(jsonPath("$.total.recovered").value(4))
                .andExpect(jsonPath("$.total.remaining").value(5)).andExpect(jsonPath("$.retry.tasks").value(1))
                .andExpect(jsonPath("$.retry.attempted").value(8)).andExpect(jsonPath("$.retry.delivered").value(4))
                .andExpect(jsonPath("$.channels[?(@.channel == 'EMAIL')].remaining", contains(1)))
                .andExpect(jsonPath("$.unresolved[*].task.id", contains("original", "arrival")))
                .andExpect(jsonPath("$.unresolved[0].recipients", contains("demo-020", "demo-040", "demo-060", "demo-080")))
                .andExpect(jsonPath("$.unresolved[0].lastDeliveryId").value("sent"))
                .andExpect(jsonPath("$.unresolved[0].followUp").value("已重试，不能再次投递"))
                .andExpect(jsonPath("$.unresolved[1].recipients", contains("demo-010")))
                .andExpect(jsonPath("$.unresolved[1].lastDeliveryId").value("arrival"))
                .andExpect(jsonPath("$.unresolved[1].followUp").value("可申请重试"));
        assertThat(store.checked(source.id())).isEqualTo(source);
    }

    @Test
    void expiredAttemptsAreNotDeliveriesAndKeepTheOriginalFailureList() throws Exception {
        Task source = save(deliver(draft("first")));
        save(expire(source.retryDraft("late-retry", source.version(), NOW, AUTHOR)));
        save(expire(draft("late-initial")));
        mvc.perform(get("/api/delivery-report")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total.tasks").value(1)).andExpect(jsonPath("$.total.remaining").value(8))
                .andExpect(jsonPath("$.retry.attempted").value(0)).andExpect(jsonPath("$.expired.initial.notSent").value(9))
                .andExpect(jsonPath("$.expired.initial.blocked").value(1)).andExpect(jsonPath("$.expired.retry.notSent").value(8))
                .andExpect(jsonPath("$.unresolved[0].lastDeliveryId").value("first"))
                .andExpect(jsonPath("$.unresolved[0].followUp").value("重试已过期"))
                .andExpect(jsonPath("$.unresolved[0].recipients", contains("demo-010", "demo-020", "demo-030", "demo-040",
                        "demo-050", "demo-060", "demo-070", "demo-080")));
    }

    @Test
    void isolationSuppressesRetryAdviceAndRecoveryRestoresTheProjectionAndTotals() throws Exception {
        Task source = save(deliver(draft("initial")));
        Task retry = save(deliver(source.retryDraft("retry", source.version(), NOW, AUTHOR)));
        String before = token();
        jdbc.sql("UPDATE message_task SET snapshot = 'null' WHERE task_id = 'retry'").update();
        mvc.perform(get("/api/delivery-report")).andExpect(status().isOk())
                .andExpect(jsonPath("$.isolated").value(1)).andExpect(jsonPath("$.total.remaining").value(8))
                .andExpect(jsonPath("$.unresolved[0].followUp").value("请先核对隔离记录"));
        mvc.perform(get("/api/tasks/initial/family")).andExpect(status().isOk())
                .andExpect(jsonPath("$[*].id", contains("initial")));
        mvc.perform(get("/api/tasks/retry/family")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("TASK_ISOLATED"));
        store.recheckIsolated();
        String hidden = token();
        assertThat(hidden).isNotEqualTo(before);
        mvc.perform(summary()).andExpect(jsonPath("$.isolated").value(1)).andExpect(jsonPath("$.all").value(1));
        jdbc.sql("UPDATE message_task SET snapshot = ? WHERE task_id = 'retry'").param(store.write(retry)).update();
        store.recheckIsolated();
        assertThat(token()).isNotEqualTo(hidden);
        mvc.perform(summary()).andExpect(jsonPath("$.isolated").value(0)).andExpect(jsonPath("$.all").value(2));
        mvc.perform(get("/api/delivery-report")).andExpect(jsonPath("$.isolated").value(0))
                .andExpect(jsonPath("$.total.remaining").value(4));
    }

    @Test
    void summaryCountsSeparateAwaitingBackfillFromConfirmedIssuesAndKeepLegacyTimersDiscoverable() throws Exception {
        Task plan = approve(draft("legacy")).schedule(4, NOW.plusSeconds(60), NOW, AUTHOR);
        jdbc.sql("""
                INSERT INTO message_task (task_id, request_key, request_body, revision, snapshot, scheduled_at)
                VALUES ('legacy', 'legacy', '{}', 5, ?, ?), ('broken', 'broken', '{}', 1, 'null', NULL)
                """).params(store.write(plan), plan.scheduledAt().atOffset(ZoneOffset.UTC)).update();
        save(draft("available"));
        mvc.perform(summary()).andExpect(status().isOk()).andExpect(jsonPath("$.all").value(1))
                .andExpect(jsonPath("$.pending").value(2)).andExpect(jsonPath("$.isolated").value(0));
        mvc.perform(get("/api/task-diagnostics")).andExpect(jsonPath("$.isolatedCount").value(0));
        assertThat(store.dueIds(plan.scheduledAt())).containsExactly("legacy");
        new ScheduledDelivery(store, Clock.fixed(NOW, ZoneOffset.UTC)).run(null);
        mvc.perform(summary()).andExpect(status().isOk()).andExpect(jsonPath("$.all").value(2))
                .andExpect(jsonPath("$.pending").value(0)).andExpect(jsonPath("$.isolated").value(1));
        mvc.perform(get("/api/task-diagnostics")).andExpect(jsonPath("$.isolatedCount").value(1))
                .andExpect(jsonPath("$.items[0].id").value("broken"));
    }

    @Test
    void startupBackfillsOldRowsWithoutRewritingHistoryOrShowingExpiryAsASendTime() throws Exception {
        Task plan = approve(draft("legacy")).schedule(4, NOW.plusSeconds(60), NOW, AUTHOR);
        ObjectNode old = json.valueToTree(plan);
        old.remove(List.of("templateVersion", "variables", "deliveryPolicy"));
        String snapshot = old.toString();
        jdbc.sql("""
                INSERT INTO message_task (task_id, request_key, request_body, revision, snapshot)
                VALUES ('legacy', 'legacy', '{}', 5, ?)
                """).param(snapshot).update();
        save(Task.create("dated", "截止提醒", TemplateCatalog.require("survey"), List.of("demo-001"),
                NOW, AUTHOR, Map.of("deadline", "2099-01-04")).apply(SUBMIT, 1, "", NOW, AUTHOR));
        var worker = new ScheduledDelivery(store, Clock.fixed(NOW, ZoneOffset.UTC));
        worker.run(null);
        String restored = token();
        mvc.perform(summary()).andExpect(status().isOk()).andExpect(jsonPath("$.isolated").value(0))
                .andExpect(jsonPath("$.rows[*].id", contains("dated", "legacy")))
                .andExpect(jsonPath("$.rows[0].scheduledAt").isEmpty())
                .andExpect(jsonPath("$.rows[1].scheduledAt").value(plan.scheduledAt().toString()))
                .andExpect(jsonPath("$.rows[1].createdAt").value(NOW.toString()));
        assertThat(store.dueIds(plan.scheduledAt())).containsExactly("legacy");
        worker.run(null);
        assertThat(token()).isEqualTo(restored);
        assertThat(jdbc.sql("SELECT snapshot FROM message_task WHERE task_id = 'legacy'")
                .query(String.class).single()).isEqualTo(snapshot);
    }

    private MockHttpServletRequestBuilder summary() {
        return get("/api/tasks").header("X-Relay-View", "summary");
    }

    private String token() throws Exception {
        var response = mvc.perform(get("/api/task-changes")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray()).get("token").asText();
    }

    private Task save(Task task) {
        return store.insert(task.id(), "{}", task).task();
    }

    private Task draft(String id) {
        return Task.create(id, "周末活动", TemplateCatalog.require("arrival"), RECIPIENTS, NOW, AUTHOR);
    }

    private Task approve(Task task) {
        return task.apply(SUBMIT, 1, "", NOW, AUTHOR).apply(APPROVE, 2, "", NOW, REVIEWER)
                .apply(CONFIRM, 3, "", NOW, VERIFIER);
    }

    private Task deliver(Task draft) {
        return approve(draft).apply(DISPATCH, 4, "", NOW, AUTHOR);
    }

    private Task expire(Task draft) {
        return approve(draft).schedule(4, NOW.plusSeconds(60), NOW, AUTHOR).processDue(NOW.plusSeconds(361));
    }
}
