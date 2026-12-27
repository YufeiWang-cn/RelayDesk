package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.relaydesk.domain.Action;
import io.relaydesk.domain.Actor;
import io.relaydesk.domain.Channel;
import io.relaydesk.domain.DeliveryPolicy;
import io.relaydesk.domain.Event;
import io.relaydesk.domain.Receipt;
import io.relaydesk.domain.Task;
import io.relaydesk.domain.Template;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.ReceiptStatus.*;
import static io.relaydesk.domain.Status.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.blankOrNullString;
import static org.hamcrest.Matchers.not;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:apitest;DB_CLOSE_DELAY=-1", "relaydesk.seed=false"})
@AutoConfigureMockMvc
class TaskApiTest {
    private static final String TASKS = "/api/tasks";
    private static final String ACTIONS = TASKS + "/{id}/actions";
    private static final String ACTOR = "X-Relay-Actor";
    private static final String EDIT = TASKS + "/{id}/edit";
    private static final String RETRY_DRAFT = TASKS + "/{id}/retry-draft";
    private static final String REVISION = TASKS + "/{id}/revision";
    private static final String REAPPLY = TASKS + "/{id}/reapply";
    private static final String SCHEDULE = TASKS + "/{id}/schedule";
    private static final String RECEIPTS_CSV = TASKS + "/{id}/receipts.csv";
    private static final String CSV_HEADER = "\uFEFF任务编号,任务版本,投递通道,虚拟收件人,回执状态,投递完成时间(UTC)\r\n";
    private static final String EXPIRED_CSV_HEADER =
            "\uFEFF任务编号,任务版本,投递通道,虚拟收件人,回执状态,过期记录时间(UTC),任务类型,重试来源编号\r\n";
    private static final List<String> ONE = List.of("demo-001");
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void dispatchPreservesTemplateAndBlockedRecipientsAndRecordsEveryTransition() throws Exception {
        Template template = Arrays.stream(read(mvc.perform(get("/api/templates")), 200, Template[].class))
                .filter(t -> t.id().equals("arrival")).findFirst().orElseThrow();
        Task draft = read(create("delivery", "  到达提醒  ", "arrival",
                List.of("demo-001", "demo-013", " demo-001 ", "demo-010", "demo-099")), 201, Task.class);
        assertThat(draft.title()).isEqualTo("到达提醒");
        assertThat(draft.templateId()).isEqualTo(template.id());
        assertThat(draft.channel()).isEqualTo(template.channel());
        assertThat(draft.content()).isEqualTo(template.content());
        assertThat(draft.status()).isEqualTo(DRAFT);
        assertThat(draft.version()).isOne();
        assertThat(draft.receipts()).containsExactly(new Receipt("demo-001", WAITING), new Receipt("demo-013", BLOCKED),
                new Receipt("demo-010", WAITING), new Receipt("demo-099", BLOCKED));

        Task pending = read(act(draft, "SUBMIT", ""), 200, Task.class);
        assertThat(pending.status()).isEqualTo(PENDING);
        Task review = read(act(pending, "APPROVE", ""), 200, Task.class);
        assertThat(review.status()).isEqualTo(REVIEW);
        Task approved = read(act(review, "CONFIRM", ""), 200, Task.class);
        assertThat(approved.status()).isEqualTo(APPROVED);
        assertThat(approved.receipts()).isEqualTo(draft.receipts());
        Task done = read(act(approved, "DISPATCH", ""), 200, Task.class);
        assertThat(done.status()).isEqualTo(COMPLETED);
        assertThat(done.version()).isEqualTo(5);
        assertThat(done.events()).extracting(Event::action).containsExactly(
                Action.CREATE, Action.SUBMIT, Action.APPROVE, Action.CONFIRM, Action.DISPATCH);
        assertThat(done.events()).extracting(Event::actor).containsExactly(AUTHOR, AUTHOR, REVIEWER, VERIFIER, AUTHOR);
        assertThat(done.receipts()).containsExactly(new Receipt("demo-001", DELIVERED), new Receipt("demo-013", BLOCKED),
                new Receipt("demo-010", FAILED, "短信网关暂时繁忙"), new Receipt("demo-099", BLOCKED));
        error(act(done, "DISPATCH", ""), 409);
        assertThat(detail(draft.id())).isEqualTo(done);
    }

    @Test
    void creationRequiresOneHumanActorAndAnIdempotencyKeyBoundToItsCreator() throws Exception {
        String key = "actor-create";
        var creation = Map.of("title", "身份校验", "templateId", "arrival", "recipients", ONE);
        for (List<String> headers : List.of(List.<String>of(), List.of("UNKNOWN"), List.of("SYSTEM"),
                List.of("LEGACY"), List.of("AUTHOR", "AUTHOR"), List.of("AUTHOR", "ADMIN"))) {
            var request = post(TASKS).header("Idempotency-Key", key);
            headers.forEach(value -> request.header(ACTOR, value));
            error(mvc.perform(request.contentType(APPLICATION_JSON).content(json.writeValueAsBytes(creation))), 403);
        }
        for (Actor actor : List.of(REVIEWER, VERIFIER)) {
            error(sendAs(actor, post(TASKS).header("Idempotency-Key", key), creation), 403);
        }
        Task created = read(sendAs(ADMIN, post(TASKS).header("Idempotency-Key", key), creation), 201, Task.class);
        assertThat(created.events()).extracting(Event::actor).containsExactly(ADMIN);
        error(sendAs(AUTHOR, post(TASKS).header("Idempotency-Key", key), creation), 409);
        assertThat(read(sendAs(ADMIN, post(TASKS).header("Idempotency-Key", key), creation), 200, Task.class))
                .isEqualTo(created);
        assertThat(detail(created.id())).isEqualTo(created);
    }

    @Test
    void anAdminCannotApproveOrRejectTheirOwnTaskAtEitherStage() throws Exception {
        Task draft = read(sendAs(ADMIN, post(TASKS).header("Idempotency-Key", "actor-admin"),
                Map.of("title", "管理员创建", "templateId", "arrival", "recipients", ONE)), 201, Task.class);
        error(act(AUTHOR, draft, "SUBMIT", ""), 403);
        error(act(AUTHOR, draft, "CANCEL", ""), 403);
        Task pending = read(act(ADMIN, draft, "SUBMIT", ""), 200, Task.class);
        error(act(ADMIN, pending, "APPROVE", ""), 403);
        error(act(ADMIN, pending, "REJECT", "请修正"), 403);
        Task review = read(act(REVIEWER, pending, "APPROVE", ""), 200, Task.class);
        error(act(ADMIN, review, "CONFIRM", ""), 403);
        error(act(ADMIN, review, "REJECT", "请修正"), 403);
        Task approved = read(act(VERIFIER, review, "CONFIRM", ""), 200, Task.class);
        error(act(AUTHOR, approved, "DISPATCH", ""), 403);
        Task done = read(act(ADMIN, approved, "DISPATCH", ""), 200, Task.class);
        assertThat(done.events()).extracting(Event::actor).containsExactly(ADMIN, ADMIN, REVIEWER, VERIFIER, ADMIN);
        assertThat(detail(done.id())).isEqualTo(done);
    }

    @Test
    void anAdminCanReviewOneStageOrCancelButCannotTakeOverTheAuthorsWork() throws Exception {
        Task draft = read(create("actor-separation", "分级审批", "arrival", ONE), 201, Task.class);
        error(sendAs(ADMIN, post(EDIT, draft.id()), Map.of("version", draft.version(), "title", "修改",
                "templateId", "weekly", "recipients", ONE)), 403);
        error(act(ADMIN, draft, "SUBMIT", ""), 403);
        error(act(REVIEWER, draft, "CANCEL", ""), 403);
        Task pending = read(act(AUTHOR, draft, "SUBMIT", ""), 200, Task.class);
        error(act(ADMIN, draft, "SUBMIT", ""), 409);
        error(act(VERIFIER, pending, "DISPATCH", ""), 409);
        error(act(VERIFIER, pending, "APPROVE", ""), 403);
        error(act(VERIFIER, pending, "REJECT", "请更正"), 403);
        Task review = read(act(ADMIN, pending, "APPROVE", ""), 200, Task.class);
        error(act(ADMIN, review, "CONFIRM", ""), 403);
        error(act(ADMIN, review, "REJECT", "不能重复审核"), 403);
        error(act(REVIEWER, review, "CONFIRM", ""), 403);
        Task approved = read(act(VERIFIER, review, "CONFIRM", ""), 200, Task.class);
        error(act(ADMIN, approved, "DISPATCH", ""), 403);
        String due = Instant.now().plusSeconds(3600).toString();
        error(sendAs(ADMIN, post(SCHEDULE, approved.id()),
                Map.of("version", approved.version(), "scheduledAt", due)), 403);
        Task scheduled = read(schedule(approved, due), 200, Task.class);
        error(act(ADMIN, scheduled, "UNSCHEDULE", ""), 403);
        Task cancelled = read(act(ADMIN, scheduled, "CANCEL", ""), 200, Task.class);
        assertThat(cancelled.status()).isEqualTo(CANCELLED);
        assertThat(cancelled.events()).extracting(Event::actor).containsExactly(
                AUTHOR, AUTHOR, ADMIN, VERIFIER, AUTHOR, ADMIN);
        assertThat(detail(draft.id())).isEqualTo(cancelled);
    }

    @Test
    void snapshotsWithoutActorsKeepLegacyHistoryAndAllowTheNextAuthorizedAction() throws Exception {
        Task draft = read(create("actor-legacy", "历史流程", "arrival", ONE), 201, Task.class);
        Task pending = read(act(draft, "SUBMIT", ""), 200, Task.class);
        Task review = read(act(pending, "APPROVE", ""), 200, Task.class);
        ObjectNode old = json.valueToTree(review);
        old.path("events").forEach(event -> ((ObjectNode) event).remove("actor"));
        Task restored = json.treeToValue(old, Task.class);
        assertThat(restored.events()).extracting(Event::actor).containsExactly(LEGACY, LEGACY, LEGACY);
        assertThatThrownBy(() -> restored.apply(Action.CONFIRM, restored.version(), "", Instant.now(), REVIEWER))
                .isInstanceOf(Actor.Forbidden.class);
        Task approved = restored.apply(Action.CONFIRM, restored.version(), "", Instant.now(), ADMIN);
        assertThatThrownBy(() -> approved.apply(Action.DISPATCH, approved.version(), "", Instant.now(), ADMIN))
                .isInstanceOf(Actor.Forbidden.class);
        Task done = approved.apply(Action.DISPATCH, approved.version(), "", Instant.now(), AUTHOR);
        assertThat(done.events()).extracting(Event::actor).containsExactly(LEGACY, LEGACY, LEGACY, ADMIN, AUTHOR);
        assertThat(json.readValue(json.writeValueAsBytes(done), Task.class)).isEqualTo(done);
    }

    @Test
    void invalidRequestsReturnMessagesAndDoNotConsumeTheKey() throws Exception {
        error(create(null, "提醒", "arrival", ONE), 400);
        error(create("bad/key", "提醒", "arrival", ONE), 400);
        error(create("k".repeat(81), "提醒", "arrival", ONE), 400);
        error(create("validation", "  ", "arrival", ONE), 400);
        error(create("validation", "字".repeat(61), "arrival", ONE), 400);
        error(create("validation", "提醒", "unknown", ONE), 400);
        error(create("validation", "提醒", "arrival", List.of()), 400);
        error(create("validation", "提醒", "arrival", Collections.nCopies(101, "demo-001")), 400);
        error(create("validation", "提醒", "arrival", List.of("demo-000")), 400);
        error(create("validation", "提醒", "arrival", List.of("demo-013", "demo-099")), 400);
        Task draft = read(create("validation", "字".repeat(60), "arrival", ONE), 201, Task.class);
        error(act(draft, "UNKNOWN", ""), 400);
        error(act(draft, "CREATE", ""), 400);
        error(act(draft, "DISPATCH", ""), 409);
        assertThat(detail(draft.id())).isEqualTo(draft);
        error(mvc.perform(get(TASKS + "/{id}", "00000000-0000-0000-0000-000000000000")), 404);
    }

    @Test
    void taskTitlesMustBeVisibleStringsOnCreationAndEdit() throws Exception {
        String key = "visible-title";
        List<Object> invalid = List.of(123, false, "\u00A0", "\u200B\u2060\uFEFF", "\u3164");
        for (Object title : invalid) {
            error(send(post(TASKS).header("Idempotency-Key", key),
                    Map.of("title", title, "templateId", "arrival", "recipients", ONE)), 400);
        }
        String title = "周末提醒 👩‍💻";
        Task draft = read(create(key, title, "arrival", ONE), 201, Task.class);
        assertThat(draft.title()).isEqualTo(title);
        for (Object replacement : invalid) {
            error(send(post(EDIT, draft.id()), Map.of("title", replacement, "templateId", "arrival",
                    "recipients", ONE, "version", draft.version())), 400);
        }
        assertThat(detail(draft.id())).isEqualTo(draft);
    }

    @Test
    void multipleJsonRootsCannotExecuteEvenTheFirstAction() throws Exception {
        Task draft = read(create("multiple-roots", "单次操作", "arrival", ONE), 201, Task.class);
        error(mvc.perform(post(ACTIONS, draft.id()).header(ACTOR, AUTHOR.name()).contentType(APPLICATION_JSON)
                .content("""
                        {"action":"SUBMIT","version":1}
                        {"action":"CANCEL","version":2}
                        """)), 400);
        assertThat(detail(draft.id())).isEqualTo(draft);
    }

    @Test
    void rejectionRequiresAReasonAndClosesTheTask() throws Exception {
        Task draft = read(create("rejection", "提醒", "arrival", ONE), 201, Task.class);
        Task pending = read(act(draft, "SUBMIT", ""), 200, Task.class);
        ObjectNode body = json.createObjectNode().put("action", "REJECT").put("version", pending.version());
        error(sendAs(REVIEWER, post(ACTIONS, pending.id()), body), 400);
        for (Object invalid : Arrays.asList(null, 123, false, List.of("原因"), Map.of("内容", "原因"),
                "  ", "\u00A0", "\u200B\u2060\uFEFF", "字".repeat(201))) {
            body.set("note", json.valueToTree(invalid));
            error(sendAs(REVIEWER, post(ACTIONS, pending.id()), body), 400);
        }
        assertThat(detail(draft.id())).isEqualTo(pending);
        Task rejected = read(act(pending, "REJECT", "  请核对模板  "), 200, Task.class);
        assertThat(rejected.status()).isEqualTo(REJECTED);
        assertThat(rejected.receipts()).containsExactly(new Receipt("demo-001", NOT_SENT));
        assertThat(rejected.events()).hasSize(3).last().extracting(Event::note).isEqualTo("请核对模板");
        error(act(rejected, "CANCEL", ""), 409);
        error(mvc.perform(get(RECEIPTS_CSV, rejected.id())), 409);
        assertThat(detail(draft.id())).isEqualTo(rejected);
    }

    @Test
    void legacyTerminalSnapshotsCloseWaitingReceiptsWithoutRevalidatingOldReasons() throws Exception {
        Task draft = read(create("legacy-terminal", "历史任务", "arrival",
                List.of("demo-007", "demo-013")), 201, Task.class);
        Task pending = read(act(draft, "SUBMIT", ""), 200, Task.class);
        for (Action action : List.of(Action.REJECT, Action.CANCEL)) {
            Task terminal = pending.apply(action, pending.version(), "原意见", Instant.now(),
                    action == Action.REJECT ? REVIEWER : AUTHOR);
            ObjectNode old = json.valueToTree(terminal);
            old.set("receipts", json.valueToTree(pending.receipts()));
            ((ObjectNode) old.path("events").get(2)).put("note", "\u00A0");
            Task restored = json.treeToValue(old, Task.class);
            assertThat(restored.events().get(2).note()).isEqualTo("\u00A0");
            assertThat(restored.version()).isEqualTo(terminal.version());
            assertThat(restored.receipts()).containsExactly(new Receipt("demo-007", NOT_SENT), new Receipt("demo-013", BLOCKED));
            if (restored.status() == REJECTED) {
                assertThat(restored.revise("rev", restored.version(), Instant.now(), AUTHOR).receipts())
                        .isEqualTo(draft.receipts());
            }
        }
    }

    @Test
    void concurrentCreationAndLaterReplayReturnOneTaskInItsCurrentState() throws Exception {
        Task earlier = read(create("earlier", "较早任务", "arrival", ONE), 201, Task.class);
        Callable<ResultActions> request = () -> create("retry.v1_1-a", "提醒", "arrival", ONE);
        var responses = race(request, request);
        Task draft = read(responses.get(1), 201, Task.class);
        assertThat(read(responses.get(0), 200, Task.class)).isEqualTo(draft);
        Task cancelled = read(act(draft, "CANCEL", ""), 200, Task.class);
        assertThat(cancelled.status()).isEqualTo(CANCELLED);
        assertThat(read(request.call(), 200, Task.class)).isEqualTo(cancelled);
        error(create("retry.v1_1-a", "不同标题", "arrival", ONE), 409);
        Task[] tasks = read(mvc.perform(get(TASKS)), 200, Task[].class);
        assertThat(tasks).startsWith(cancelled, earlier);
        assertThat(tasks).filteredOn(t -> t.id().equals(draft.id())).hasSize(1);
    }

    @Test
    void onlyOneDecisionCanCommitAgainstTheSameVersion() throws Exception {
        Task draft = read(create("decision", "提醒", "arrival", ONE), 201, Task.class);
        Task pending = read(act(draft, "SUBMIT", ""), 200, Task.class);
        error(act(draft, "CANCEL", ""), 409);
        var responses = race(() -> act(pending, "APPROVE", ""), () -> act(pending, "REJECT", "请修正"));
        Task winner = read(responses.get(0), 200, Task.class);
        error(responses.get(1), 409);
        assertThat(winner.version()).isEqualTo(3);
        assertThat(winner.status()).isIn(REVIEW, REJECTED);
        assertThat(winner.events()).extracting(Event::action).containsExactly(
                Action.CREATE, Action.SUBMIT, winner.status() == REVIEW ? Action.APPROVE : Action.REJECT);
        assertThat(detail(draft.id())).isEqualTo(winner);
    }

    @Test
    void editingRefreshesTheDraftSnapshotAndNormalizedNoOpPreservesIt() throws Exception {
        Callable<ResultActions> original = () -> create("edit-draft", "提醒", "arrival", ONE);
        Task draft = read(original.call(), 201, Task.class);
        Template weekly = Arrays.stream(read(mvc.perform(get("/api/templates")), 200, Template[].class))
                .filter(t -> t.id().equals("weekly")).findFirst().orElseThrow();
        Task edited = read(edit(draft, "  周报  ", "weekly", List.of("demo-007", "demo-013")), 200, Task.class);
        assertThat(edited.id()).isEqualTo(draft.id());
        assertThat(edited.createdAt()).isEqualTo(draft.createdAt());
        assertThat(edited.status()).isEqualTo(DRAFT);
        assertThat(edited.version()).isEqualTo(draft.version() + 1);
        assertThat(edited.events()).extracting(Event::action).containsExactly(Action.CREATE, Action.EDIT);
        assertThat(edited.title()).isEqualTo("周报");
        assertThat(edited.templateId()).isEqualTo("weekly");
        assertThat(edited.channel()).isEqualTo(Channel.EMAIL);
        assertThat(edited.content()).isEqualTo(weekly.content());
        assertThat(edited.receipts()).containsExactly(new Receipt("demo-007", WAITING), new Receipt("demo-013", BLOCKED));

        var same = edit(edited, " 周报 ", "weekly", List.of(" demo-007 ", "demo-013", "demo-007"));
        assertThat(read(same, 200, Task.class)).isEqualTo(edited);
        error(edit(draft, "旧版本覆盖", "arrival", ONE), 409);
        assertThat(read(original.call(), 200, Task.class)).isEqualTo(edited);
        assertThat(detail(draft.id())).isEqualTo(edited);
    }

    @Test
    void invalidEditsAndChangesToSubmittedOrRetryDraftsAreRejected() throws Exception {
        Task draft = read(create("edit-invalid", "提醒", "arrival", List.of("demo-010")), 201, Task.class);
        error(edit(draft, "修改", "weekly", List.of("demo-000")), 400);
        error(send(post(EDIT, draft.id()), Map.of("title", "修改", "templateId", "weekly",
                "recipients", ONE, "version", draft.version(), "status", "APPROVED")), 400);
        assertThat(detail(draft.id())).isEqualTo(draft);
        Task pending = read(act(draft, "SUBMIT", ""), 200, Task.class);
        error(edit(pending, "修改", "weekly", ONE), 409);
        assertThat(detail(pending.id())).isEqualTo(pending);

        Task source = complete(read(create("edit-retry", "通知", "arrival", List.of("demo-010")), 201, Task.class));
        Task retryDraft = read(retry(source), 201, Task.class);
        error(edit(retryDraft, "修改", "weekly", ONE), 409);
        assertThat(detail(retryDraft.id())).isEqualTo(retryDraft);
    }

    @Test
    void concurrentEditAndSubmissionCommitExactlyOneChange() throws Exception {
        Task draft = read(create("edit-submit", "提醒", "arrival", ONE), 201, Task.class);
        var responses = race(() -> edit(draft, "周报", "weekly", ONE), () -> act(draft, "SUBMIT", ""));
        Task winner = read(responses.get(0), 200, Task.class);
        error(responses.get(1), 409);
        assertThat(winner.version()).isEqualTo(2);
        assertThat(winner.status()).isIn(DRAFT, PENDING);
        boolean edited = winner.status() == DRAFT;
        assertThat(winner.title()).isEqualTo(edited ? "周报" : draft.title());
        assertThat(winner.templateId()).isEqualTo(edited ? "weekly" : draft.templateId());
        assertThat(winner.events()).extracting(Event::action).containsExactly(Action.CREATE, edited ? Action.EDIT : Action.SUBMIT);
        assertThat(detail(draft.id())).isEqualTo(winner);
    }

    @Test
    void preRetrySnapshotsStillLoadAsOriginalTasks() throws Exception {
        Task source = read(create("old-snapshot", "提醒", "arrival", ONE), 201, Task.class);
        ObjectNode old = json.valueToTree(source);
        old.remove("sourceTaskId");
        old.remove("revisionOf");
        old.remove("templateVersion");
        old.remove("variables");
        old.remove("generation");
        old.remove("previousAttemptId");
        Task restored = json.treeToValue(old, Task.class);
        assertThat(restored.templateVersion()).isOne();
        assertThat(restored.variables()).isEmpty();
        assertThat(restored.generation()).isZero();
        assertThat(restored.previousAttemptId()).isNull();
        assertThat(restored).isEqualTo(source);
    }

    @Test
    void concurrentRetriesCreateOneDraftForFailedRecipientsAndRequireFreshApproval() throws Exception {
        Task source = complete(read(create("retry-mixed", "到达提醒", "arrival",
                List.of("demo-001", "demo-010", "demo-013", "demo-020")), 201, Task.class));
        error(sendAs(ADMIN, post(RETRY_DRAFT, source.id()), Map.of("version", source.version())), 403);
        var responses = race(() -> retry(source), () -> retry(source));
        Task draft = read(responses.get(1), 201, Task.class);
        assertThat(read(responses.get(0), 200, Task.class)).isEqualTo(draft);
        assertThat(draft.id()).isNotEqualTo(source.id());
        assertThat(draft.sourceTaskId()).isEqualTo(source.id());
        assertThat(draft.events()).extracting(Event::actor).containsExactly(AUTHOR);
        assertThat(draft.templateId()).isEqualTo(source.templateId());
        assertThat(draft.channel()).isEqualTo(source.channel());
        assertThat(draft.content()).isEqualTo(source.content());
        assertThat(draft.status()).isEqualTo(DRAFT);
        assertThat(draft.version()).isOne();
        assertThat(draft.receipts()).containsExactly(new Receipt("demo-010", WAITING), new Receipt("demo-020", WAITING));
        error(act(draft, "DISPATCH", ""), 409);

        Task done = complete(draft);
        assertThat(done.receipts()).containsExactly(new Receipt("demo-010", DELIVERED),
                new Receipt("demo-020", FAILED, "手机号码已停用"));
        error(retry(done), 409);
        error(sendAs(ADMIN, post(RETRY_DRAFT, source.id()), Map.of("version", source.version())), 403);
        assertThat(read(retry(source), 200, Task.class)).isEqualTo(done);
        assertThat(detail(source.id())).isEqualTo(source);
        assertThat(read(mvc.perform(get(TASKS)), 200, Task[].class))
                .filteredOn(t -> source.id().equals(t.sourceTaskId())).containsExactly(done);
    }

    @Test
    void retryRejectsIneligibleSourcesStaleVersionsAndRecipientOverrides() throws Exception {
        Task draft = read(create("retry-invalid", "提醒", "arrival", List.of("demo-010")), 201, Task.class);
        error(retry(draft), 409);
        Task failed = complete(draft);
        error(retry(draft), 409); // Same id, now with an out-of-date version.
        error(send(post(RETRY_DRAFT, failed.id()), Map.of()), 400);
        error(send(post(RETRY_DRAFT, failed.id()), Map.of("version", failed.version(), "recipients", ONE)), 400);
        Task delivered = complete(read(create("retry-delivered", "提醒", "arrival", ONE), 201, Task.class));
        error(retry(delivered), 409);
        assertThat(read(mvc.perform(get(TASKS)), 200, Task[].class))
                .noneMatch(t -> failed.id().equals(t.sourceTaskId()) || delivered.id().equals(t.sourceTaskId()));
    }

    @Test
    void concurrentRevisionCreatesOneEditableDraftAndLinksEachRejectionToItsNextVersion() throws Exception {
        Task original = read(create("revision-chain", "提醒", "arrival", List.of("demo-007", "demo-013")), 201, Task.class);
        Task pending = read(act(original, "SUBMIT", ""), 200, Task.class);
        Task review = read(act(pending, "APPROVE", ""), 200, Task.class);
        Task rejected = read(act(review, "REJECT", "请更换模板")
                .andExpect(jsonPath("$.receipts[0].status").value("NOT_SENT"))
                .andExpect(jsonPath("$.receipts[1].status").value("BLOCKED")), 200, Task.class);
        assertThat(rejected.events()).extracting(Event::actor).containsExactly(AUTHOR, AUTHOR, REVIEWER, VERIFIER);
        error(sendAs(ADMIN, post(REVISION, rejected.id()), Map.of("version", rejected.version())), 403);
        var responses = race(() -> revise(rejected), () -> revise(rejected));
        Task draft = read(responses.get(1), 201, Task.class);
        assertThat(read(responses.get(0), 200, Task.class)).isEqualTo(draft);
        assertThat(draft.id()).isNotEqualTo(rejected.id());
        assertThat(draft.revisionOf()).isEqualTo(rejected.id());
        assertThat(draft.sourceTaskId()).isNull();
        assertThat(draft.status()).isEqualTo(DRAFT);
        assertThat(draft.version()).isOne();
        assertThat(draft.events()).extracting(Event::action).containsExactly(Action.CREATE);
        assertThat(draft.events()).extracting(Event::actor).containsExactly(AUTHOR);
        assertThat(draft.title()).isEqualTo(rejected.title());
        assertThat(draft.templateId()).isEqualTo(rejected.templateId());
        assertThat(draft.channel()).isEqualTo(rejected.channel());
        assertThat(draft.content()).isEqualTo(rejected.content());
        assertThat(draft.receipts()).isEqualTo(original.receipts());
        error(act(draft, "DISPATCH", ""), 409);

        Task edited = read(edit(draft, "周报", "weekly", ONE), 200, Task.class);
        Task resubmitted = read(act(edited, "SUBMIT", ""), 200, Task.class);
        assertThat(resubmitted.status()).isEqualTo(PENDING);
        Task rejectedAgain = read(act(resubmitted, "REJECT", "请核对名单"), 200, Task.class);
        Task next = read(revise(rejectedAgain), 201, Task.class);
        assertThat(next.revisionOf()).isEqualTo(rejectedAgain.id());
        assertThat(next.templateId()).isEqualTo("weekly");
        assertThat(next.receipts()).isEqualTo(edited.receipts());
        assertThat(read(revise(rejected), 200, Task.class)).isEqualTo(rejectedAgain);
        error(sendAs(ADMIN, post(REVISION, rejected.id()), Map.of("version", rejected.version())), 403);
        assertThat(detail(rejected.id())).isEqualTo(rejected);
        assertThat(read(mvc.perform(get(TASKS)), 200, Task[].class))
                .filteredOn(t -> rejected.id().equals(t.revisionOf())).containsExactly(rejectedAgain);
    }

    @Test
    void revisionRejectsInvalidRequestsStaleVersionsAndRejectedRetries() throws Exception {
        Task draft = read(create("revision-invalid", "提醒", "arrival", ONE), 201, Task.class);
        error(revise(draft), 409);
        Task pending = read(act(draft, "SUBMIT", ""), 200, Task.class);
        Task rejected = read(act(pending, "REJECT", "请更正"), 200, Task.class);
        error(revise(pending), 409);
        error(send(post(REVISION, rejected.id()), Map.of()), 400);
        error(send(post(REVISION, rejected.id()), Map.of("version", rejected.version(), "title", "覆盖")), 400);

        Task source = complete(read(create("revision-retry", "通知", "arrival", List.of("demo-010")), 201, Task.class));
        Task retryDraft = read(retry(source), 201, Task.class);
        Task submitted = read(act(retryDraft, "SUBMIT", ""), 200, Task.class);
        Task rejectedRetry = read(act(submitted, "REJECT", "停止重试"), 200, Task.class);
        error(revise(rejectedRetry), 409);
        assertThat(detail(rejectedRetry.id())).isEqualTo(rejectedRetry);
        assertThat(read(mvc.perform(get(TASKS)), 200, Task[].class))
                .noneMatch(t -> rejected.id().equals(t.revisionOf()) || rejectedRetry.id().equals(t.revisionOf()));
    }

    @Test
    void concurrentReapplicationsCreateOneImmediateSuccessorAndOnlyOneRetryCanDispatch() throws Exception {
        Task source = complete(read(send(post(TASKS).header("Idempotency-Key", "reapply-retry"), Map.of(
                "title", "活动", "templateId", "event", "variables", Map.of("eventDate", "2099-12-31"),
                "recipients", List.of("demo-007", "demo-010", "demo-013", "demo-020"))), 201, Task.class));
        Task first = read(retry(source), 201, Task.class);
        assertFirstGeneration(first);
        error(reapply(first), 409);
        Task cancelled = read(act(ADMIN, first, "CANCEL", ""), 200, Task.class);
        var responses = race(() -> reapply(cancelled), () -> reapply(cancelled));
        Task second = read(responses.get(1), 201, Task.class);
        assertThat(read(responses.get(0), 200, Task.class)).isEqualTo(second);
        assertThat(second.generation()).isEqualTo(2);
        assertThat(second.previousAttemptId()).isEqualTo(cancelled.id());
        assertThat(second.sourceTaskId()).isEqualTo(source.id());
        assertThat(second.status()).isEqualTo(DRAFT);
        assertThat(second.version()).isOne();
        assertThat(second.events()).extracting(Event::action).containsExactly(Action.CREATE);
        assertThat(second.events()).extracting(Event::actor).containsExactly(AUTHOR);
        error(edit(second, "换人", "weekly", ONE), 409);
        error(act(second, "DISPATCH", ""), 409);

        Task pending = read(act(second, "SUBMIT", ""), 200, Task.class);
        Task rejected = read(act(pending, "REJECT", "请再次核对"), 200, Task.class);
        Task third = read(reapply(rejected), 201, Task.class);
        assertThat(third.generation()).isEqualTo(3);
        assertThat(third.previousAttemptId()).isEqualTo(rejected.id());
        assertThat(third.sourceTaskId()).isEqualTo(source.id());
        assertThat(third.revisionOf()).isNull();
        assertThat(third.content()).isEqualTo(source.content());
        assertThat(third.templateVersion()).isEqualTo(source.templateVersion());
        assertThat(third.variables()).isEqualTo(source.variables());
        assertThat(third.receipts()).containsExactly(new Receipt("demo-010", WAITING), new Receipt("demo-020", WAITING));
        Task done = complete(third);
        assertThat(done.receipts()).containsExactly(new Receipt("demo-010", DELIVERED),
                new Receipt("demo-020", FAILED, "手机号码已停用"));
        error(reapply(done), 409);
        error(retry(done), 409);
        assertThat(read(retry(source), 200, Task.class)).isEqualTo(cancelled);
        assertThat(read(reapply(cancelled), 200, Task.class)).isEqualTo(rejected);
        assertThat(read(reapply(rejected), 200, Task.class)).isEqualTo(done);
        assertThat(read(mvc.perform(get(TASKS)), 200, Task[].class))
                .filteredOn(t -> source.id().equals(t.sourceTaskId())).containsExactly(done, rejected, cancelled);
        assertThat(detail(source.id())).isEqualTo(source);
    }

    @Test
    void cancelledRevisionKeepsEditsAndTheOriginalRejectionButARejectedRevisionStartsANewBranch() throws Exception {
        Task original = read(create("reapply-revision", "通知", "arrival", ONE), 201, Task.class);
        Task pending = read(act(original, "SUBMIT", ""), 200, Task.class);
        Task rejected = read(act(pending, "REJECT", "请更换模板和名单"), 200, Task.class);
        Task first = read(revise(rejected), 201, Task.class);
        assertFirstGeneration(first);
        Task edited = read(edit(first, "新版周报", "weekly", List.of("demo-013", "demo-027")), 200, Task.class);
        Task cancelled = read(act(edited, "CANCEL", ""), 200, Task.class);
        Task draft = read(reapply(cancelled), 201, Task.class);
        assertThat(draft.generation()).isEqualTo(2);
        assertThat(draft.previousAttemptId()).isEqualTo(cancelled.id());
        assertThat(draft.revisionOf()).isEqualTo(rejected.id());
        assertThat(draft.sourceTaskId()).isNull();
        assertThat(draft.title()).isEqualTo(edited.title());
        assertThat(draft.templateId()).isEqualTo(edited.templateId());
        assertThat(draft.content()).isEqualTo(edited.content());
        assertThat(draft.receipts()).isEqualTo(edited.receipts());
        assertThat(draft.events()).extracting(Event::action).containsExactly(Action.CREATE);
        assertThat(detail(draft.revisionOf())).isEqualTo(rejected);
        assertThat(read(revise(rejected), 200, Task.class)).isEqualTo(cancelled);
        Task updated = read(edit(draft, "新一期周报", "weekly", ONE), 200, Task.class);
        Task submitted = read(act(updated, "SUBMIT", ""), 200, Task.class);
        assertThat(submitted.status()).isEqualTo(PENDING);
        Task declined = read(act(submitted, "REJECT", "请核对本期名单"), 200, Task.class);
        error(reapply(declined), 409);
        Task revision = read(revise(declined), 201, Task.class);
        assertThat(revision.revisionOf()).isEqualTo(declined.id());
        assertThat(read(reapply(cancelled), 200, Task.class)).isEqualTo(declined);
    }

    @Test
    void reapplicationChecksOwnerShapeVersionAndGenerationBeforeCreationOrReplay() throws Exception {
        Task draft = read(create("reapply-invalid", "提醒", "arrival", List.of("demo-010")), 201, Task.class);
        Task ordinary = read(act(draft, "CANCEL", ""), 200, Task.class);
        error(send(post(REAPPLY, ordinary.id()), Map.of("version", ordinary.version(), "generation", 1)), 409);
        Task source = complete(read(create("reapply-guard", "通知", "arrival", List.of("demo-010")), 201, Task.class));
        Task first = read(retry(source), 201, Task.class);
        Task cancelled = read(act(first, "CANCEL", ""), 200, Task.class);
        long version = cancelled.version();
        var valid = Map.of("version", version, "generation", 1);
        for (var body : List.of(Map.of("version", version), Map.of("generation", 1),
                Map.of("version", 0, "generation", 1), Map.of("version", version, "generation", 0),
                Map.of("version", version, "generation", "1"), Map.of("version", version, "generation", 1.5),
                Map.of("version", version, "generation", 1, "recipients", ONE))) {
            error(send(post(REAPPLY, cancelled.id()), body), 400);
        }
        for (Actor actor : List.of(ADMIN, REVIEWER, VERIFIER)) {
            error(sendAs(actor, post(REAPPLY, cancelled.id()), valid), 403);
        }
        error(reapply(first), 409);
        error(send(post(REAPPLY, cancelled.id()), Map.of("version", version, "generation", 2)), 409);
        Task next = read(reapply(cancelled), 201, Task.class);
        error(sendAs(ADMIN, post(REAPPLY, cancelled.id()), valid), 403);
        error(reapply(first), 409);
        error(send(post(REAPPLY, cancelled.id()), Map.of("version", version, "generation", 2)), 409);
        assertThat(read(reapply(cancelled), 200, Task.class)).isEqualTo(next);
    }

    @Test
    void expiredRetryCannotBeReappliedEvenWhenCancelledBeforeExpiry(@Autowired TaskStore store) throws Exception {
        Instant past = Instant.parse("2020-01-01T10:00:00Z");
        var template = new Template("event", "活动", Channel.SMS, "报名成功。", 2, Template.EVENT_DATE);
        Task draft = Task.create("expired-event", "旧活动", template, List.of("demo-010"), past, AUTHOR,
                Map.of("eventDate", "2020-01-01"));
        Task pending = draft.apply(Action.SUBMIT, 1, "", past, AUTHOR);
        Task review = pending.apply(Action.APPROVE, 2, "", past, REVIEWER);
        Task approved = review.apply(Action.CONFIRM, 3, "", past, VERIFIER);
        Task done = approved.apply(Action.DISPATCH, 4, "", past, AUTHOR);
        Task retry = done.retryDraft("expired-attempt", done.version(), past, AUTHOR);
        Task cancelled = retry.apply(Action.CANCEL, 1, "", past, AUTHOR);
        store.insert("expired-event", "{}", done);
        store.insert("retry:" + done.id(), json.writeValueAsString(Map.of("version", done.version())), cancelled);
        error(reapply(cancelled), 409);
        assertThat(read(mvc.perform(get(TASKS)), 200, Task[].class))
                .filteredOn(t -> done.id().equals(t.sourceTaskId())).containsExactly(cancelled);
    }

    private void assertFirstGeneration(Task task) throws Exception {
        assertThat(task.generation()).isOne();
        assertThat(task.previousAttemptId()).isNull();
        ObjectNode old = json.valueToTree(task);
        old.remove("generation");
        old.remove("previousAttemptId");
        assertThat(json.treeToValue(old, Task.class)).isEqualTo(task);
    }

    @Test
    void receiptsCsvPreservesOrderAndFiltersWithoutExposingMessageTextOrChangingTheTask() throws Exception {
        Task done = complete(read(create("csv-mixed", "仅供页面显示的标题", "arrival",
                List.of("demo-020", "demo-013", "demo-007", "demo-010")), 201, Task.class));
        String prefix = done.id() + "," + done.version() + "," + done.channel().name() + ",";
        String suffix = "," + done.updatedAt() + "\r\n";
        String firstFailure = prefix + "demo-020,FAILED" + suffix;
        String blocked = prefix + "demo-013,BLOCKED" + suffix;
        String delivered = prefix + "demo-007,DELIVERED" + suffix;
        String lastFailure = prefix + "demo-010,FAILED" + suffix;
        String all = csv(done, null);
        assertThat(all).isEqualTo(CSV_HEADER + firstFailure + blocked + delivered + lastFailure)
                .doesNotContain(done.title(), done.content());
        assertThat(csv(done, "ALL")).isEqualTo(all);
        assertThat(csv(done, "FAILED")).isEqualTo(CSV_HEADER + firstFailure + lastFailure);
        assertThat(csv(done, "DELIVERED")).isEqualTo(CSV_HEADER + delivered);
        assertThat(csv(done, "BLOCKED")).isEqualTo(CSV_HEADER + blocked);
        assertThat(detail(done.id())).isEqualTo(done);
    }

    @Test
    void receiptsCsvDistinguishesEmptyResultsFromInvalidFiltersAndUnavailableTasks() throws Exception {
        Task draft = read(create("csv-empty", "提醒", "weekly", ONE), 201, Task.class);
        error(mvc.perform(get(RECEIPTS_CSV, draft.id())), 409);
        error(mvc.perform(get(RECEIPTS_CSV, "00000000-0000-0000-0000-000000000000")), 404);
        Task done = complete(draft);
        assertThat(csv(done, "FAILED")).isEqualTo(CSV_HEADER);
        for (String invalid : List.of("", "WAITING", "NOT_SENT", "UNKNOWN")) {
            error(mvc.perform(get(RECEIPTS_CSV, done.id()).param("status", invalid)), 400);
        }
        error(mvc.perform(get(RECEIPTS_CSV, done.id()).param("status", "ALL", "FAILED")), 400);
        error(mvc.perform(get(RECEIPTS_CSV, done.id()).param("stats", "FAILED")), 400);
        error(mvc.perform(get(RECEIPTS_CSV, done.id()).param("status", "ALL").param("extra", "true")), 400);
        assertThat(detail(done.id())).isEqualTo(done);
    }

    @Test
    void expiredInitialCsvPreservesOrderAndTheEmptySourceColumnForEveryFilter(@Autowired TaskStore store) throws Exception {
        Instant start = Instant.parse("2025-01-01T10:00:00Z");
        Instant recorded = Instant.parse("2025-01-01T10:17:23.456789Z");
        Task draft = Task.create("csv-expired-initial", "到站通知", TemplateCatalog.require("arrival"),
                List.of("demo-020", "demo-099", "demo-007", "demo-013"), start, AUTHOR);
        Task scheduled = approveForExport(draft).schedule(4, start.plusSeconds(60), start.plusSeconds(4), AUTHOR);
        Task expired = scheduled.dispatchDue(recorded);
        assertThat(expired.status()).isEqualTo(EXPIRED);
        assertThat(expired.updatedAt()).isEqualTo(recorded);
        store.insert(expired.id(), "{}", expired);

        String prefix = expired.id() + ",6,SMS,";
        String suffix = "," + recorded + ",INITIAL,\r\n";
        String first = prefix + "demo-020,NOT_SENT" + suffix;
        String second = prefix + "demo-099,BLOCKED" + suffix;
        String third = prefix + "demo-007,NOT_SENT" + suffix;
        String fourth = prefix + "demo-013,BLOCKED" + suffix;
        assertExpiredCsv(expired, null, first + second + third + fourth);
        assertExpiredCsv(expired, "ALL", first + second + third + fourth);
        assertExpiredCsv(expired, "NOT_SENT", first + third);
        assertExpiredCsv(expired, "BLOCKED", second + fourth);
        for (String invalid : List.of("DELIVERED", "FAILED", "WAITING", "UNKNOWN", "")) {
            error(mvc.perform(get(RECEIPTS_CSV, expired.id()).param("status", invalid)), 400);
        }
        error(mvc.perform(get(RECEIPTS_CSV, expired.id()).param("status", "ALL", "NOT_SENT")), 400);
        error(mvc.perform(get(RECEIPTS_CSV, expired.id()).param("unknown", "ALL")), 400);
        assertThat(detail(expired.id())).isEqualTo(expired);
    }

    @Test
    void expiredRetryCsvUsesItsOwnExpiryTimeAndOnlyTheOriginalFailedRecipients(@Autowired TaskStore store) throws Exception {
        Instant start = Instant.parse("2025-01-01T10:00:00Z");
        Instant recorded = Instant.parse("2025-01-02T00:02:31Z");
        Task draft = Task.create("csv-survey-source", "调研", TemplateCatalog.require("survey"),
                List.of("demo-020", "demo-013", "demo-007", "demo-010"), start, AUTHOR,
                Map.of("deadline", "2025-01-01"));
        Task source = approveForExport(draft).apply(Action.DISPATCH, 4, "", start.plusSeconds(4), AUTHOR);
        Task retry = source.retryDraft("csv-expired-retry", source.version(), start.plusSeconds(5), AUTHOR);
        Task pending = retry.apply(Action.SUBMIT, 1, "", start.plusSeconds(6), AUTHOR);
        Task expired = pending.processDue(recorded);
        assertThat(expired.status()).isEqualTo(EXPIRED);
        assertThat(expired.updatedAt()).isEqualTo(recorded);
        store.insert(source.id(), "{}", source);
        store.insert("retry:" + source.id(), json.writeValueAsString(Map.of("version", source.version())), expired);

        String suffix = ",NOT_SENT," + recorded + ",RETRY," + source.id() + "\r\n";
        String rows = expired.id() + ",3,RCS,demo-020" + suffix + expired.id() + ",3,RCS,demo-010" + suffix;
        assertExpiredCsv(expired, null, rows);
        assertExpiredCsv(expired, "NOT_SENT", rows);
        assertExpiredCsv(expired, "BLOCKED", "");
        error(mvc.perform(get(RECEIPTS_CSV, source.id()).param("status", "NOT_SENT")), 400);
        assertThat(csv(source, "FAILED")).startsWith(CSV_HEADER).doesNotContain("RETRY", expired.id());
        assertThat(detail(expired.id())).isEqualTo(expired);
        assertThat(detail(source.id())).isEqualTo(source);
    }

    @Test
    void exportRejectsUnsafeSourceIdsAndMismatchedResultsEvenOutsideTheFilter(@Autowired TaskStore store) throws Exception {
        Instant start = Instant.parse("2025-01-01T10:00:00Z");
        Task draft = Task.create("csv-invalid-results", "到站通知", TemplateCatalog.require("arrival"),
                List.of("demo-007", "demo-013"), start, AUTHOR);
        Task expired = approveForExport(draft).schedule(4, start.plusSeconds(60), start.plusSeconds(4), AUTHOR)
                .processDue(start.plusSeconds(400));

        ObjectNode mixed = json.valueToTree(expired);
        ((ObjectNode) mixed.get("receipts").get(0)).put("status", "DELIVERED");
        store.insert(expired.id(), "{}", json.treeToValue(mixed, Task.class));
        error(mvc.perform(get(RECEIPTS_CSV, expired.id()).param("status", "BLOCKED")), 409);

        ObjectNode unsafe = json.valueToTree(expired);
        String id = "csv-invalid-source";
        unsafe.put("id", id).put("sourceTaskId", "extra,column").put("generation", 1);
        store.insert(id, "{}", json.treeToValue(unsafe, Task.class));
        error(mvc.perform(get(RECEIPTS_CSV, id)), 409);
    }

    @Test
    void taskSnapshotsExposeTheTemplatePolicyAndOlderSnapshotsRecoverTheSamePolicy() throws Exception {
        var policies = Map.of(
                "arrival", new DeliveryPolicy(5, DeliveryPolicy.LateAction.EXPIRE),
                "event", new DeliveryPolicy(15, DeliveryPolicy.LateAction.EXPIRE),
                "survey", new DeliveryPolicy(30, DeliveryPolicy.LateAction.HOLD),
                "exhibition", new DeliveryPolicy(30, DeliveryPolicy.LateAction.HOLD),
                "weekly", new DeliveryPolicy(120, DeliveryPolicy.LateAction.HOLD),
                "welcome", new DeliveryPolicy(60, DeliveryPolicy.LateAction.HOLD));
        for (var entry : policies.entrySet()) {
            String template = entry.getKey();
            DeliveryPolicy expected = entry.getValue();
            var body = json.createObjectNode().put("title", "历史策略").put("templateId", template);
            body.set("recipients", json.valueToTree(ONE));
            if (template.equals("event")) body.putObject("variables").put("eventDate", "2099-12-31");
            if (template.equals("survey")) body.putObject("variables").put("deadline", "2099-12-31");
            Task task = read(send(post(TASKS).header("Idempotency-Key", "policy-" + template), body)
                    .andExpect(jsonPath("$.deliveryPolicy.maxDelayMinutes").value(expected.maxDelayMinutes()))
                    .andExpect(jsonPath("$.deliveryPolicy.onLate").value(expected.onLate().name())), 201, Task.class);
            ObjectNode old = json.valueToTree(task);
            old.remove("deliveryPolicy");
            assertThat(json.treeToValue(old, Task.class).deliveryPolicy()).isEqualTo(expected);
            assertThat(detail(task.id())).isEqualTo(task);
        }
    }

    @Test
    void releaseIsReservedForTheOwnerAndDoesNotTriggerImmediateDelivery(@Autowired TaskStore store) throws Exception {
        Instant start = Instant.parse("2025-01-01T10:00:00Z");
        Task draft = Task.create("held-weekly", "周报", TemplateCatalog.require("weekly"),
                List.of("demo-007", "demo-013"), start, AUTHOR);
        Task pending = draft.apply(Action.SUBMIT, 1, "", start, AUTHOR);
        Task review = pending.apply(Action.APPROVE, 2, "", start, REVIEWER);
        Task approved = review.apply(Action.CONFIRM, 3, "", start, VERIFIER);
        Task scheduled = approved.schedule(4, start.plusSeconds(60), start, AUTHOR);
        Task held = scheduled.dispatchDue(start.plusSeconds(7300));
        assertThat(held.status()).isEqualTo(ON_HOLD);
        store.insert(held.id(), "{}", held);
        error(mvc.perform(get(RECEIPTS_CSV, held.id())), 409);
        for (Actor actor : List.of(ADMIN, REVIEWER, VERIFIER)) {
            error(act(actor, held, "RELEASE", ""), 403);
        }
        error(act(held, "DISPATCH", ""), 409);
        error(act(held, "EXPIRE", ""), 400);
        error(act(held, "HOLD", ""), 400);
        assertThat(detail(held.id())).isEqualTo(held);
        Task restored = read(act(held, "RELEASE", ""), 200, Task.class);
        assertThat(restored.status()).isEqualTo(APPROVED);
        assertThat(restored.scheduledAt()).isNull();
        assertThat(restored.receipts()).isEqualTo(draft.receipts());
        assertThat(restored.events()).extracting(Event::action).endsWith(Action.HOLD, Action.RELEASE);
        assertThat(restored.events()).extracting(Event::actor).endsWith(SYSTEM, AUTHOR);
        error(act(held, "RELEASE", ""), 409);
        error(act(restored, "RELEASE", ""), 409);
        Task sent = read(act(restored, "DISPATCH", ""), 200, Task.class);
        assertThat(sent.status()).isEqualTo(COMPLETED);
        assertThat(sent.receipts()).containsExactly(new Receipt("demo-007", DELIVERED), new Receipt("demo-013", BLOCKED));
    }

    @Test
    void dateBoundSchedulesCompareInstantsAgainstMidnightUtc() throws Exception {
        Task draft = read(send(post(TASKS).header("Idempotency-Key", "schedule-expiry"), Map.of(
                "title", "调研", "templateId", "survey", "recipients", ONE,
                "variables", Map.of("deadline", "2099-12-31"))), 201, Task.class);
        Task approved = approve(draft);
        error(schedule(approved, "2100-01-01T08:00:00+08:00"), 400);
        assertThat(detail(approved.id())).isEqualTo(approved);
        Task scheduled = read(schedule(approved, "2100-01-01T07:59:59+08:00"), 200, Task.class);
        assertThat(scheduled.scheduledAt()).isEqualTo(Instant.parse("2099-12-31T23:59:59Z"));
        assertThat(scheduled.status()).isEqualTo(SCHEDULED);
    }

    @Test
    void schedulingHonorsTheOffsetAndUnschedulingRestoresApprovalWithoutSending() throws Exception {
        Task approved = approve(read(create("schedule-offset", "定时提醒", "arrival", ONE), 201, Task.class));
        Instant due = Instant.ofEpochSecond(Instant.now().getEpochSecond() + 3600);
        String offsetTime = due.atOffset(ZoneOffset.ofHours(8)).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        Task scheduled = read(schedule(approved, offsetTime), 200, Task.class);
        assertThat(scheduled.status()).isEqualTo(SCHEDULED);
        assertThat(scheduled.scheduledAt()).isEqualTo(due);
        assertThat(scheduled.version()).isEqualTo(approved.version() + 1);
        assertThat(scheduled.events()).last().extracting(Event::action).isEqualTo(Action.SCHEDULE);
        assertThat(scheduled.receipts()).isEqualTo(approved.receipts());
        error(act(scheduled, "DISPATCH", ""), 409);
        error(schedule(scheduled, due.plusSeconds(60).toString()), 409);
        assertThat(detail(approved.id())).isEqualTo(scheduled);

        Task restored = read(act(scheduled, "UNSCHEDULE", ""), 200, Task.class);
        assertThat(restored.status()).isEqualTo(APPROVED);
        assertThat(restored.scheduledAt()).isNull();
        assertThat(restored.events()).last().extracting(Event::action).isEqualTo(Action.UNSCHEDULE);
        assertThat(restored.receipts()).isEqualTo(approved.receipts());
        assertThat(detail(approved.id())).isEqualTo(restored);
    }

    @Test
    void cancellingAScheduledTaskClearsTheDeadlineAndClosesWaitingReceipts() throws Exception {
        Task approved = approve(read(create("schedule-cancel", "定时周报", "weekly",
                List.of("demo-001", "demo-099")), 201, Task.class));
        ObjectNode oldSnapshot = json.valueToTree(approved);
        oldSnapshot.remove("scheduledAt");
        assertThat(json.treeToValue(oldSnapshot, Task.class)).isEqualTo(approved);

        Task scheduled = read(schedule(approved, Instant.now().plusSeconds(7200).toString()), 200, Task.class);
        Task cancelled = read(act(scheduled, "CANCEL", "")
                .andExpect(jsonPath("$.receipts[0].status").value("NOT_SENT"))
                .andExpect(jsonPath("$.receipts[1].status").value("BLOCKED")), 200, Task.class);
        assertThat(cancelled.status()).isEqualTo(CANCELLED);
        assertThat(cancelled.scheduledAt()).isNull();
        assertThat(cancelled.receipts()).containsExactly(new Receipt("demo-001", NOT_SENT), new Receipt("demo-099", BLOCKED));
        error(act(cancelled, "UNSCHEDULE", ""), 409);
        error(mvc.perform(get(RECEIPTS_CSV, cancelled.id())), 409);
        assertThat(detail(approved.id())).isEqualTo(cancelled);
    }

    @Test
    void schedulingRequiresCurrentApprovalAndAnExplicitFutureInstant() throws Exception {
        Task draft = read(create("schedule-invalid", "提醒", "arrival", ONE), 201, Task.class);
        Instant future = Instant.now().plusSeconds(3600);
        error(schedule(draft, future.toString()), 409);
        Task approved = approve(draft);
        error(schedule(draft, future.toString()), 409);
        error(act(approved, "SCHEDULE", ""), 400);
        error(schedule(approved, "tomorrow"), 400);
        error(schedule(approved, "+999999999-12-31T23:59:59-08:00"), 400);
        error(send(post(SCHEDULE, approved.id()), Map.of("version", approved.version(),
                "scheduledAt", future.getEpochSecond())), 400);
        error(schedule(approved, future.atOffset(ZoneOffset.UTC).toLocalDateTime().toString()), 400);
        error(schedule(approved, Instant.now().minusSeconds(60).toString()), 400);
        error(send(post(SCHEDULE, approved.id()), Map.of("version", approved.version(),
                "scheduledAt", future.toString(), "unexpected", true)), 400);
        assertThat(detail(approved.id())).isEqualTo(approved);
    }

    private Task approve(Task draft) throws Exception {
        Task pending = read(act(draft, "SUBMIT", ""), 200, Task.class);
        Task review = read(act(pending, "APPROVE", ""), 200, Task.class);
        return read(act(review, "CONFIRM", ""), 200, Task.class);
    }

    private ResultActions schedule(Task task, String scheduledAt) throws Exception {
        return send(post(SCHEDULE, task.id()), Map.of("version", task.version(), "scheduledAt", scheduledAt));
    }

    private Task approveForExport(Task draft) {
        Instant start = draft.createdAt();
        Task pending = draft.apply(Action.SUBMIT, 1, "", start.plusSeconds(1), AUTHOR);
        Task review = pending.apply(Action.APPROVE, 2, "", start.plusSeconds(2), REVIEWER);
        return review.apply(Action.CONFIRM, 3, "", start.plusSeconds(3), VERIFIER);
    }

    private void assertExpiredCsv(Task task, String filter, String rows) throws Exception {
        var request = get(RECEIPTS_CSV, task.id());
        if (filter != null) request.param("status", filter);
        String filename = "relaydesk-" + task.id() + "-EXPIRED-" + (filter == null ? "ALL" : filter) + ".csv";
        mvc.perform(request).andExpect(status().isOk())
                .andExpect(content().contentType("text/csv;charset=UTF-8"))
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"" + filename + "\""))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().bytes((EXPIRED_CSV_HEADER + rows).getBytes(UTF_8)));
    }

    private String csv(Task task, String filter) throws Exception {
        var request = get(RECEIPTS_CSV, task.id());
        if (filter != null) request.param("status", filter);
        String filename = "relaydesk-" + task.id() + "-" + (filter == null ? "ALL" : filter) + ".csv";
        var response = mvc.perform(request).andExpect(status().isOk())
                .andExpect(content().contentType("text/csv;charset=UTF-8"))
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"" + filename + "\""))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        return new String(response.getContentAsByteArray(), UTF_8);
    }

    private ResultActions reapply(Task attempt) throws Exception {
        return send(post(REAPPLY, attempt.id()), Map.of("version", attempt.version(), "generation", attempt.generation()));
    }

    private ResultActions revise(Task source) throws Exception {
        return send(post(REVISION, source.id()), Map.of("version", source.version()));
    }

    private ResultActions edit(Task task, String title, String template, List<String> recipients) throws Exception {
        return send(post(EDIT, task.id()), Map.of("title", title, "templateId", template,
                "recipients", recipients, "version", task.version()));
    }

    private ResultActions retry(Task source) throws Exception {
        return send(post(RETRY_DRAFT, source.id()), Map.of("version", source.version()));
    }

    private Task complete(Task task) throws Exception {
        for (String action : List.of("SUBMIT", "APPROVE", "CONFIRM", "DISPATCH")) {
            task = read(act(task, action, ""), 200, Task.class);
        }
        assertThat(task.status()).isEqualTo(COMPLETED);
        return task;
    }

    private ResultActions create(String key, String title, String template, List<String> recipients) throws Exception {
        var request = post(TASKS);
        if (key != null) request.header("Idempotency-Key", key);
        return send(request, Map.of("title", title, "templateId", template, "recipients", recipients));
    }

    private ResultActions act(Task task, String action, String note) throws Exception {
        Actor actor = switch (action) {
            case "APPROVE" -> REVIEWER;
            case "CONFIRM" -> VERIFIER;
            case "REJECT" -> task.status() == REVIEW ? VERIFIER : REVIEWER;
            default -> AUTHOR;
        };
        return act(actor, task, action, note);
    }

    private ResultActions act(Actor actor, Task task, String action, String note) throws Exception {
        return sendAs(actor, post(ACTIONS, task.id()),
                Map.of("version", task.version(), "action", action, "note", note));
    }

    private ResultActions send(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return sendAs(AUTHOR, request, body);
    }

    private ResultActions sendAs(Actor actor, MockHttpServletRequestBuilder request, Object body) throws Exception {
        return mvc.perform(request.header(ACTOR, actor.name()).contentType(APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)));
    }

    private Task detail(String id) throws Exception {
        return read(mvc.perform(get(TASKS + "/{id}", id)), 200, Task.class);
    }

    private <T> T read(ResultActions result, int code, Class<T> type) throws Exception {
        byte[] body = result.andExpect(status().is(code)).andReturn().getResponse().getContentAsByteArray();
        return json.readValue(body, type);
    }

    private void error(ResultActions result, int code) throws Exception {
        result.andExpect(status().is(code)).andExpect(jsonPath("$.message", not(blankOrNullString())));
    }

    private List<ResultActions> race(Callable<ResultActions> first, Callable<ResultActions> second) throws Exception {
        var start = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return first.call(); });
            var b = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return second.call(); });
            return Stream.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS))
                    .sorted(Comparator.comparingInt(r -> r.andReturn().getResponse().getStatus())).toList();
        } finally {
            pool.shutdownNow();
        }
    }
}
