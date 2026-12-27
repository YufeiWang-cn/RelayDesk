package io.relaydesk.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.relaydesk.domain.Action.*;
import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.ReceiptStatus.*;
import static io.relaydesk.domain.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class TaskTest {
    private static final Instant START = Instant.parse("2025-01-01T00:00:00Z");
    private static final Template TEMPLATE = new Template("t1", "模拟通知", Channel.SMS, "演示消息");
    private static final Template ARRIVAL = new Template("arrival", "到站", Channel.SMS, "包裹已到。");
    private static final Template WEEKLY = new Template("weekly", "周报", Channel.EMAIL, "新一期周报。");
    private static final List<String> TARGETS = List.of(
            "demo-999", "demo-013", "demo-010", "demo-001", "demo-099", " demo-999 ", "demo-013");

    private static Task draft() {
        return Task.create("job1", " 模拟任务 ", TEMPLATE, TARGETS, START, AUTHOR);
    }

    private static Actor actorFor(Task task, Action action) {
        return switch (action) {
            case APPROVE -> REVIEWER;
            case CONFIRM -> VERIFIER;
            case REJECT -> task.status() == REVIEW ? VERIFIER : REVIEWER;
            default -> AUTHOR;
        };
    }

    private static Task advance(Task task, Action action) {
        return task.apply(action, task.version(), " 测试意见 ", task.updatedAt().plusSeconds(1), actorFor(task, action));
    }

    private static Task scheduled(Template template) {
        Task draft = Task.create("scheduled", "排期测试", template, TARGETS, START, AUTHOR);
        Task approved = advance(advance(advance(draft, SUBMIT), APPROVE), CONFIRM);
        return approved.schedule(approved.version(), START.plusSeconds(60), START.plusSeconds(4), AUTHOR);
    }

    @Test
    void createsDraftWithTemplateSnapshotAndDistinctRecipientsInInputOrder() {
        Task task = draft();
        assertEquals("job1", task.id());
        assertEquals("模拟任务", task.title());
        assertEquals(TEMPLATE.id(), task.templateId());
        assertEquals(TEMPLATE.channel(), task.channel());
        assertEquals(TEMPLATE.content(), task.content());
        assertEquals(DRAFT, task.status());
        assertEquals(1L, task.version());
        assertEquals(START, task.createdAt());
        assertEquals(START, task.updatedAt());
        assertEquals(List.of(new Event(CREATE, START, "", AUTHOR)), task.events());
        assertEquals(List.of(
                new Receipt("demo-999", WAITING),
                new Receipt("demo-013", BLOCKED),
                new Receipt("demo-010", WAITING),
                new Receipt("demo-001", WAITING),
                new Receipt("demo-099", BLOCKED)), task.receipts());
    }

    @Test
    void checksEveryActionInEveryStatus() {
        Task draft = draft();
        Task pending = advance(draft, SUBMIT);
        Task review = advance(pending, APPROVE);
        Task approved = advance(review, CONFIRM);
        checkTransitions(draft, Map.of(SUBMIT, PENDING, CANCEL, CANCELLED));
        checkTransitions(pending, Map.of(APPROVE, REVIEW, REJECT, REJECTED, CANCEL, CANCELLED));
        checkTransitions(review, Map.of(CONFIRM, APPROVED, REJECT, REJECTED, CANCEL, CANCELLED));
        checkTransitions(approved, Map.of(DISPATCH, COMPLETED, CANCEL, CANCELLED));
        checkTransitions(approved.schedule(4, START.plusSeconds(60), START.plusSeconds(4), AUTHOR),
                Map.of(UNSCHEDULE, APPROVED, CANCEL, CANCELLED));
        Instant late = START.plusSeconds(86400);
        checkTransitions(scheduled(WEEKLY).dispatchDue(late), Map.of(RELEASE, APPROVED, CANCEL, CANCELLED));
        checkTransitions(scheduled(ARRIVAL).dispatchDue(late), Map.of());
        checkTransitions(advance(approved, DISPATCH), Map.of());
        checkTransitions(advance(pending, REJECT), Map.of());
        checkTransitions(advance(draft, CANCEL), Map.of());
    }

    private static void checkTransitions(Task before, Map<Action, Status> allowed) {
        for (Action action : Action.values()) {
            String transition = before.status() + " / " + action;
            if (action == CREATE || action == EDIT || action == SCHEDULE || action == HOLD || action == EXPIRE) {
                assertThrows(IllegalArgumentException.class, () -> advance(before, action), transition);
            } else if (!allowed.containsKey(action)) {
                assertThrows(IllegalStateException.class, () -> advance(before, action), transition);
            } else {
                Task after = advance(before, action);
                assertEquals(allowed.get(action), after.status(), transition);
                assertEquals(before.version() + 1, after.version(), transition);
                assertEquals(START, after.createdAt(), transition);
                assertEquals(before.updatedAt().plusSeconds(1), after.updatedAt(), transition);
                var history = new ArrayList<>(before.events());
                history.add(new Event(action, after.updatedAt(), "测试意见", actorFor(before, action)));
                assertEquals(history, after.events(), transition);
                if (action == REJECT || action == CANCEL) {
                    assertEquals(List.of(
                            new Receipt("demo-999", NOT_SENT),
                            new Receipt("demo-013", BLOCKED),
                            new Receipt("demo-010", NOT_SENT),
                            new Receipt("demo-001", NOT_SENT),
                            new Receipt("demo-099", BLOCKED)), after.receipts(), transition);
                } else if (action != DISPATCH) {
                    assertEquals(before.receipts(), after.receipts(), transition);
                }
            }
        }
    }

    @Test
    void editingTitleDoesNotRefreshTheStoredTemplateOrChangeTheOriginal() {
        Task original = draft();
        Template renamed = new Template(TEMPLATE.id(), "新版", Channel.EMAIL, "新正文");
        Instant saved = START.plusSeconds(5);
        Task edited = original.edit(1, " 更新的标题 ", renamed, TARGETS, saved, AUTHOR);
        assertEquals("更新的标题", edited.title());
        assertEquals("模拟任务", original.title());
        assertEquals(TEMPLATE.channel(), edited.channel());
        assertEquals(TEMPLATE.content(), edited.content());
        assertEquals(List.of(original.events().get(0), new Event(EDIT, saved, "已修改任务名称", AUTHOR)), edited.events());
        assertEquals(saved, edited.updatedAt());
        assertSame(edited, edited.edit(2, edited.title(), renamed, TARGETS, saved.plusSeconds(5), AUTHOR));
        assertThrows(IllegalStateException.class, () -> edited.edit(1, edited.title(), renamed, TARGETS, saved, AUTHOR));
    }

    @Test
    void editsEnforceDraftAndRecipientRulesEvenWhenTheTitleIsUnchanged() {
        Task original = draft();
        assertThrows(IllegalArgumentException.class,
                () -> original.edit(1, original.title(), TEMPLATE, List.of("demo-099"), START, AUTHOR));
        assertThrows(IllegalArgumentException.class,
                () -> original.edit(1, original.title(), TEMPLATE, List.of("demo-000"), START, AUTHOR));
        Task cancelled = advance(original, CANCEL);
        assertThrows(IllegalStateException.class,
                () -> cancelled.edit(cancelled.version(), "新的标题", TEMPLATE, TARGETS, START, AUTHOR));
    }

    @Test
    void dispatchOnlyChangesWaitingReceiptsAndRecordsOneEventPerStep() {
        Task approved = advance(advance(advance(draft(), SUBMIT), APPROVE), CONFIRM);
        Task completed = approved.apply(DISPATCH, 4L, null, START.plusSeconds(4), AUTHOR);
        assertEquals(COMPLETED, completed.status());
        assertEquals(5L, completed.version());
        assertEquals(List.of(CREATE, SUBMIT, APPROVE, CONFIRM, DISPATCH),
                completed.events().stream().map(Event::action).toList());
        assertEquals(List.of(AUTHOR, AUTHOR, REVIEWER, VERIFIER, AUTHOR),
                completed.events().stream().map(Event::actor).toList());
        assertEquals("", completed.events().get(4).note());
        assertEquals(List.of(
                new Receipt("demo-999", DELIVERED),
                new Receipt("demo-013", BLOCKED),
                new Receipt("demo-010", FAILED, "短信网关暂时繁忙"),
                new Receipt("demo-001", DELIVERED),
                new Receipt("demo-099", BLOCKED)), completed.receipts());
        assertEquals(draft().receipts(), approved.receipts());
        assertEquals(4, approved.events().size());
        assertEquals(APPROVED, approved.status());
    }

    @Test
    void approvalAndRejectionBothRequireAnIndependentReviewerForEachStage() {
        Task pending = advance(draft(), SUBMIT);
        Instant first = START.plusSeconds(2);
        Instant second = START.plusSeconds(3);
        for (Actor actor : List.of(AUTHOR, VERIFIER)) {
            assertThrows(Actor.Forbidden.class, () -> pending.apply(APPROVE, 2, null, first, actor));
            assertThrows(Actor.Forbidden.class, () -> pending.apply(REJECT, 2, "核对名单", first, actor));
        }
        assertEquals(REJECTED, pending.apply(REJECT, 2, "核对名单", first, ADMIN).status());
        Task reviewedByAdmin = pending.apply(APPROVE, 2, null, first, ADMIN);
        assertThrows(Actor.Forbidden.class, () -> reviewedByAdmin.apply(CONFIRM, 3, null, second, ADMIN));
        assertThrows(Actor.Forbidden.class, () -> reviewedByAdmin.apply(REJECT, 3, "核对名单", second, ADMIN));
        Task reviewedByReviewer = advance(pending, APPROVE);
        assertEquals(APPROVED, reviewedByReviewer.apply(CONFIRM, 3, null, second, ADMIN).status());
        assertEquals(REJECTED, reviewedByReviewer.apply(REJECT, 3, "核对名单", second, ADMIN).status());
    }

    @Test
    void rejectsBothStaleAndFutureVersionsWithoutChangingTask() {
        Task pending = advance(draft(), SUBMIT);
        assertThrows(IllegalStateException.class, () -> pending.apply(APPROVE, 1, null, START, REVIEWER));
        assertThrows(IllegalStateException.class, () -> pending.apply(CANCEL, 3, null, START, AUTHOR));
        assertEquals(advance(draft(), SUBMIT), pending);
        assertEquals(REVIEW, advance(pending, APPROVE).status());
    }

    @Test
    void snapshotsAreImmutableEvenWhenReconstructedWithMutableLists() {
        Task original = draft();
        var receipts = new ArrayList<>(original.receipts());
        var events = new ArrayList<>(original.events());
        Task restored = new Task(original.id(), original.title(), original.templateId(), original.channel(),
                original.content(), original.status(), original.version(), START, START, receipts, events,
                null, null, null, original.templateVersion(), original.variables(),
                original.generation(), original.previousAttemptId(), original.deliveryPolicy());
        receipts.clear();
        events.clear();
        assertEquals(original, restored);
        assertThrows(UnsupportedOperationException.class, () -> restored.events().clear());
        assertThrows(UnsupportedOperationException.class, () -> restored.receipts().clear());
        assertThrows(UnsupportedOperationException.class, () -> restored.variables().put("deadline", "2099-12-31"));
    }

    @Test
    void aDateAppliesThroughItsUtcDayAndAnUnchangedDateDoesNotReplaceTheSavedText() {
        Template survey = new Template("survey", "调研", Channel.RCS, "旧正文。", 2, Template.DEADLINE);
        Template future = new Template("survey", "调研", Channel.RCS, "新版正文。", 3, Template.DEADLINE);
        var date = Map.of("deadline", "2025-01-01");
        Task first = Task.create("v2", "反馈", survey, TARGETS, START, AUTHOR, date);
        assertSame(first, first.edit(1, first.title(), future, TARGETS, START.plusSeconds(5), AUTHOR, date));
        Task renamed = first.edit(1, "新标题", future, TARGETS, START.plusSeconds(10), AUTHOR, date);
        assertEquals(2, renamed.templateVersion());
        assertEquals("旧正文。调研截止日期：2025-01-01。", renamed.content());
        Instant nextDay = START.plusSeconds(86400);
        assertEquals(PENDING, renamed.apply(SUBMIT, 2, "", nextDay.minusNanos(1), AUTHOR).status());
        assertThrows(IllegalStateException.class, () -> renamed.apply(SUBMIT, 2, "", nextDay, AUTHOR));
        Task updated = renamed.edit(2, renamed.title(), future, TARGETS, nextDay, AUTHOR,
                Map.of("deadline", "2025-01-02"));
        assertEquals(3, updated.templateVersion());
        assertEquals("新版正文。调研截止日期：2025-01-02。", updated.content());
        assertEquals(PENDING, updated.apply(SUBMIT, 3, "", nextDay, AUTHOR).status());
    }

    @Test
    void expiredDateCannotCreateAnUneditableRetryOrSubmitAnExistingOne() {
        Template template = new Template("event", "活动", Channel.SMS, "报名成功。", 2, Template.EVENT_DATE);
        Task task = Task.create("event1", "报名", template, TARGETS, START, AUTHOR,
                Map.of("eventDate", "2025-01-01"));
        for (Action action : List.of(SUBMIT, APPROVE, CONFIRM, DISPATCH)) task = advance(task, action);
        Task sent = task;
        Instant nextDay = START.plusSeconds(86400);
        Task retry = sent.retryDraft("retry1", sent.version(), nextDay.minusSeconds(1), AUTHOR);
        assertThrows(IllegalStateException.class, () -> retry.apply(SUBMIT, 1, "", nextDay, AUTHOR));
        assertEquals(CANCELLED, retry.apply(CANCEL, 1, "", nextDay, AUTHOR).status());
        assertThrows(IllegalStateException.class, () -> sent.retryDraft("retry2", sent.version(), nextDay, AUTHOR));
        assertEquals(COMPLETED, sent.status());
        assertEquals(DRAFT, retry.status());
    }

    @Test
    void revisionAfterSecondReviewRetainsAttributionButCannotInheritApproval() {
        Task rejected = advance(advance(advance(draft(), SUBMIT), APPROVE), REJECT);
        Task revision = rejected.revise("rev1", rejected.version(), START.plusSeconds(5), AUTHOR);
        assertEquals(rejected.id(), revision.revisionOf());
        assertEquals(draft().receipts(), revision.receipts());
        assertEquals(NOT_SENT, rejected.receipts().get(0).status());
        assertEquals(REJECTED, rejected.status());
        assertEquals(List.of(CREATE), revision.events().stream().map(Event::action).toList());
        assertThrows(IllegalStateException.class, () -> advance(revision, APPROVE));
        assertThrows(IllegalStateException.class, () -> advance(revision, DISPATCH));
        Task edited = revision.edit(1, "补充截止时间", TEMPLATE, TARGETS, START.plusSeconds(6), AUTHOR);
        Task pending = advance(edited, SUBMIT);
        assertEquals(PENDING, pending.status());
        assertEquals(rejected.id(), pending.revisionOf());
        assertNotEquals(pending.title(), rejected.title());
        Task done = advance(advance(advance(pending, APPROVE), CONFIRM), DISPATCH);
        Task retry = done.retryDraft("retry1", done.version(), done.updatedAt().plusSeconds(1), AUTHOR);
        assertEquals(done.id(), retry.sourceTaskId());
        assertNull(retry.revisionOf());
    }

    @Test
    void onlyTheSchedulerCanDispatchAnActiveScheduleAtOrAfterTheDeadline() {
        Task approved = advance(advance(advance(draft(), SUBMIT), APPROVE), CONFIRM);
        Instant now = START.plusSeconds(4);
        Instant due = now.plusSeconds(15);
        assertThrows(IllegalArgumentException.class, () -> approved.schedule(4, now, now, AUTHOR));
        assertThrows(IllegalArgumentException.class, () -> approved.schedule(4, null, now, AUTHOR));
        Task scheduled = approved.schedule(4, due, now, AUTHOR);
        assertEquals(approved.receipts(), scheduled.receipts());
        assertThrows(IllegalStateException.class, () -> scheduled.dispatchDue(due.minusNanos(1)));
        assertThrows(IllegalStateException.class, () -> scheduled.apply(DISPATCH, 5, null, due, AUTHOR));
        assertThrows(IllegalStateException.class, () -> advance(scheduled, CANCEL).dispatchDue(due));
        assertThrows(IllegalStateException.class, () -> advance(scheduled, UNSCHEDULE).dispatchDue(due));
        Task completed = scheduled.dispatchDue(due);
        assertEquals(COMPLETED, completed.status());
        assertNull(completed.scheduledAt());
        assertEquals(advance(approved, DISPATCH).receipts(), completed.receipts());
        assertEquals(due, completed.updatedAt());
        assertEquals(due.toString(), completed.events().get(4).note());
        assertEquals(AUTHOR, completed.events().get(4).actor());
        assertEquals(SYSTEM, completed.events().get(5).actor());
        assertThrows(IllegalStateException.class, () -> completed.dispatchDue(due));
    }

    private static void assertAwaitingScheduler(Task task, Action action, Actor actor, Instant now) {
        var conflict = assertThrows(IllegalStateException.class,
                () -> task.apply(action, task.version(), "核对名单", now, actor),
                task.status() + " / " + action + " / " + actor);
        assertTrue(conflict.getMessage().contains("请核对系统处理结果"), conflict.getMessage());
    }

    @Test
    void maximumDelayIsInclusiveAndNeitherWithdrawalNorCancellationCanBypassTheLatePolicy() {
        for (Template template : List.of(ARRIVAL, WEEKLY)) {
            Task scheduled = scheduled(template);
            Instant lastAllowed = scheduled.scheduledAt().plusSeconds(template == ARRIVAL ? 300 : 7200);
            Task onTime = scheduled.dispatchDue(lastAllowed);
            assertEquals(COMPLETED, onTime.status());
            assertEquals(DISPATCH, onTime.events().get(5).action());
            assertEquals(SYSTEM, onTime.events().get(5).actor());
            assertEquals(APPROVED, scheduled.apply(UNSCHEDULE, 5, "", lastAllowed, AUTHOR).status());
            assertEquals(CANCELLED, scheduled.apply(CANCEL, 5, "", lastAllowed, ADMIN).status());
            Instant late = lastAllowed.plusNanos(1);
            assertAwaitingScheduler(scheduled, UNSCHEDULE, AUTHOR, late);
            assertAwaitingScheduler(scheduled, CANCEL, AUTHOR, late);
            assertAwaitingScheduler(scheduled, CANCEL, ADMIN, late);
            Task stopped = scheduled.dispatchDue(late);
            assertEquals(template == ARRIVAL ? EXPIRED : ON_HOLD, stopped.status());
            assertEquals(template == ARRIVAL ? EXPIRE : HOLD, stopped.events().get(5).action());
            assertEquals(SYSTEM, stopped.events().get(5).actor());
            assertEquals(scheduled.version() + 1, stopped.version());
            assertNull(stopped.scheduledAt());
            assertEquals(template == ARRIVAL ? List.of(NOT_SENT, BLOCKED, NOT_SENT, NOT_SENT, BLOCKED)
                            : List.of(WAITING, BLOCKED, WAITING, WAITING, BLOCKED),
                    stopped.receipts().stream().map(Receipt::status).toList());
        }
    }

    @Test
    void heldTasksRequireExplicitReleaseAndASeparateSendOrNewSchedule() {
        Task held = scheduled(WEEKLY).dispatchDue(START.plusSeconds(86400));
        Task released = advance(held, RELEASE);
        assertEquals(APPROVED, released.status());
        assertNull(released.scheduledAt());
        assertEquals(held.receipts(), released.receipts());
        assertThrows(IllegalStateException.class, () -> released.dispatchDue(released.updatedAt().plusSeconds(120)));
        assertEquals(COMPLETED, advance(released, DISPATCH).status());
        Instant next = released.updatedAt().plusSeconds(60);
        Task rescheduled = released.schedule(released.version(), next, released.updatedAt(), AUTHOR);
        assertEquals(COMPLETED, rescheduled.dispatchDue(next).status());
        assertEquals(CANCELLED, held.apply(CANCEL, held.version(), "", released.updatedAt(), ADMIN).status());
    }

    @Test
    void utcDateExpiryBeatsBothLateAndOnTimeDeliveryAtEveryActiveStage() {
        Instant midnight = START.plusSeconds(86400);
        Instant lastValid = midnight.minusNanos(1);
        for (Template template : List.of(
                new Template("survey", "调研", Channel.RCS, "请反馈。", 2, Template.DEADLINE),
                new Template("event", "活动", Channel.SMS, "报名成功。", 2, Template.EVENT_DATE))) {
            String key = template.id().equals("survey") ? "deadline" : "eventDate";
            Task draft = Task.create("dated", "日期边界", template, TARGETS, START, AUTHOR, Map.of(key, "2025-01-01"));
            Task pending = advance(draft, SUBMIT);
            Task review = advance(pending, APPROVE);
            Task approved = advance(review, CONFIRM);
            Task scheduled = approved.schedule(4, lastValid, START.plusSeconds(4), AUTHOR);
            assertEquals(COMPLETED, scheduled.dispatchDue(lastValid).status());
            assertEquals(EXPIRED, scheduled.dispatchDue(midnight).status());
            assertThrows(IllegalArgumentException.class, () -> approved.schedule(4, midnight, lastValid, AUTHOR));
            assertThrows(IllegalStateException.class, () -> draft.apply(SUBMIT, 1, "", midnight, AUTHOR));
            assertEquals(CANCELLED, draft.apply(CANCEL, 1, "", midnight, AUTHOR).status());
            for (Task stage : List.of(pending, review)) {
                Actor reviewer = actorFor(stage, REJECT);
                assertEquals(REJECTED, stage.apply(REJECT, stage.version(), "核对名单", lastValid, reviewer).status());
                assertAwaitingScheduler(stage, REJECT, reviewer, midnight);
                assertAwaitingScheduler(stage, REJECT, ADMIN, midnight);
            }
            assertThrows(IllegalStateException.class, () -> pending.apply(APPROVE, 2, "", midnight, REVIEWER));
            assertThrows(IllegalStateException.class, () -> review.apply(CONFIRM, 3, "", midnight, VERIFIER));
            assertThrows(IllegalStateException.class, () -> approved.apply(DISPATCH, 4, "", midnight, AUTHOR));
            assertThrows(IllegalStateException.class, () -> approved.schedule(4, midnight.plusSeconds(1), midnight, AUTHOR));
            assertThrows(IllegalStateException.class, () -> scheduled.apply(UNSCHEDULE, 5, "", midnight, AUTHOR));

            var expirable = new ArrayList<>(List.of(pending, review, approved, scheduled));
            if (template.id().equals("survey")) {
                Task overdue = approved.schedule(4, START.plusSeconds(60), START.plusSeconds(4), AUTHOR);
                Task held = overdue.dispatchDue(lastValid);
                assertEquals(ON_HOLD, held.status());
                assertEquals(CANCELLED, held.apply(CANCEL, held.version(), "", lastValid, AUTHOR).status());
                assertThrows(IllegalStateException.class, () -> held.apply(RELEASE, held.version(), "", midnight, AUTHOR));
                expirable.add(held);
                expirable.add(overdue);
            }
            for (Task active : expirable) {
                assertAwaitingScheduler(active, CANCEL, AUTHOR, midnight);
                assertAwaitingScheduler(active, CANCEL, ADMIN, midnight);
                Task expired = active.processDue(midnight);
                assertEquals(EXPIRED, expired.status(), active.status().name());
                assertNull(expired.scheduledAt());
                assertEquals(active.version() + 1, expired.version());
                assertEquals(List.of(NOT_SENT, BLOCKED, NOT_SENT, NOT_SENT, BLOCKED),
                        expired.receipts().stream().map(Receipt::status).toList());
                Event last = expired.events().get(expired.events().size() - 1);
                assertEquals(EXPIRE, last.action());
                assertEquals(SYSTEM, last.actor());
            }
        }
    }

    @Test
    void retryKeepsTheOriginalTemplateAndTruncatesOnlyAtCodePointBoundaries() {
        Task task = Task.create("original", "📨".repeat(60), TEMPLATE, TARGETS, START, AUTHOR);
        for (Action action : List.of(SUBMIT, APPROVE, CONFIRM, DISPATCH)) task = advance(task, action);
        Task retry = task.retryDraft("retry", task.version(), START.plusSeconds(5), AUTHOR);
        assertEquals("重试 · " + "📨".repeat(55), retry.title());
        assertEquals(task.content(), retry.content());
        assertEquals(task.channel(), retry.channel());
        assertEquals(task.templateId(), retry.templateId());
        assertEquals(task.id(), retry.sourceTaskId());
        assertEquals(List.of(new Receipt("demo-010", WAITING)), retry.receipts());
        assertEquals(1, retry.events().size());
        assertEquals(1, retry.version());
        assertEquals(DRAFT, retry.status());
        assertThrows(IllegalStateException.class, () -> advance(retry, DISPATCH));
    }
}
