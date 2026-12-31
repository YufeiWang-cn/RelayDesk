package io.relaydesk.domain;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Immutable snapshot of a simulated send, including the template content at creation time. */
public record Task(
        String id,
        String title,
        String templateId,
        Channel channel,
        String content,
        Status status,
        long version,
        Instant createdAt,
        Instant updatedAt,
        List<Receipt> receipts,
        List<Event> events,
        String sourceTaskId,
        String revisionOf,
        Instant scheduledAt,
        int templateVersion,
        Map<String, String> variables,
        int generation,
        String previousAttemptId,
        DeliveryPolicy deliveryPolicy
) {
    public Task {
        // Earlier snapshots already contain the complete V1 body. Never rebuild them from the catalog.
        if (templateVersion == 0 && variables == null) templateVersion = 1;
        variables = variables == null ? Map.of() : Map.copyOf(variables);
        if (id == null || id.isBlank() || templateId == null || templateId.isBlank()
                || channel == null || content == null || content.isBlank() || status == null
                || version < 1 || templateVersion < 1 || createdAt == null || updatedAt == null) {
            throw new IllegalArgumentException("任务信息不完整");
        }
        if (deliveryPolicy == null) deliveryPolicy = DeliveryPolicy.forTemplate(templateId);
        if (sourceTaskId != null && revisionOf != null) {
            throw new IllegalArgumentException("任务不能同时是重试和修订");
        }
        boolean derived = sourceTaskId != null || revisionOf != null;
        // Before reapplication existed, each origin had at most one derived task of each kind.
        if (derived && generation == 0) generation = 1;
        if (generation < 0 || derived != (generation > 0) || (generation > 1) != (previousAttemptId != null)
                || previousAttemptId != null && (previousAttemptId.isBlank() || previousAttemptId.equals(id))) {
            throw new IllegalArgumentException("申请代次与历史关联不一致");
        }
        if ((status == Status.SCHEDULED) != (scheduledAt != null)) {
            throw new IllegalArgumentException("排期与任务状态不一致");
        }
        title = normalizeTitle(title);
        receipts = snapshot(receipts);
        // Older terminal snapshots left undelivered recipients in WAITING.
        if (status == Status.REJECTED || status == Status.CANCELLED || status == Status.EXPIRED) {
            receipts = receipts.stream().map(Receipt::markNotSent).toList();
        }
        events = snapshot(events);
    }

    private static String normalizeTitle(String input) {
        String title = input == null ? "" : input.strip();
        if (title.isEmpty() || title.codePointCount(0, title.length()) > 60) {
            throw new IllegalArgumentException("任务标题须为 1 至 60 个字符");
        }
        return title;
    }

    public Actor owner() {
        Actor recorded = events.get(0).actor();
        return recorded == Actor.LEGACY ? Actor.AUTHOR : recorded;
    }

    public void requireOwner(Actor actor) {
        Actor.requireAuthor(actor);
        if (actor != owner()) {
            throw new Actor.Forbidden("仅任务创建人可以执行此操作");
        }
    }

    // A legacy CREATE can omit the actor while later owner-only events still identify them.
    boolean participatedAsOwner(Actor actor) {
        return events.stream().anyMatch(event -> event.actor() == actor && switch (event.action()) {
            case CREATE, EDIT, SUBMIT, SCHEDULE, UNSCHEDULE, RELEASE -> true;
            default -> false;
        });
    }

    /** Only the last active plan matters. Older schedules may have free-text notes. */
    public boolean hasConsistentScheduleTime() {
        if (status != Status.SCHEDULED) return true;
        Event plan = events.get(events.size() - 1);
        if (plan.action() != Action.SCHEDULE) return false;
        try {
            return scheduledAt.equals(OffsetDateTime.parse(plan.note()).toInstant());
        } catch (DateTimeParseException legacyNote) {
            return true;
        }
    }

    /** Check actionable history in append order. Missing actors in old events convey no identity. */
    public boolean hasValidApprovalHistory() {
        Event creation = events.get(0);
        Actor author = creation.actor();
        if (creation.action() != Action.CREATE || author != Actor.AUTHOR && author != Actor.ADMIN && author != Actor.LEGACY) {
            return false;
        }
        Status stage = Status.DRAFT;
        Actor first = null;
        for (int i = 1; i < events.size(); i++) {
            Event event = events.get(i);
            Actor actor = event.actor();
            if (actor != Actor.LEGACY) {
                boolean validActor = switch (event.action()) {
                    case APPROVE -> !participatedAsOwner(actor) && (actor == Actor.REVIEWER || actor == Actor.ADMIN);
                    case CONFIRM -> !participatedAsOwner(actor) && actor != first && (actor == Actor.VERIFIER || actor == Actor.ADMIN);
                    case HOLD -> actor == Actor.SYSTEM;
                    default -> (actor == Actor.AUTHOR || actor == Actor.ADMIN) && (actor == author || author == Actor.LEGACY);
                };
                if (!validActor) return false;
            }
            if (event.action() == Action.APPROVE) first = actor;
            stage = switch (event.action()) {
                case EDIT -> stage == Status.DRAFT && sourceTaskId == null ? Status.DRAFT : null;
                case SUBMIT -> stage == Status.DRAFT ? Status.PENDING : null;
                case APPROVE -> stage == Status.PENDING ? Status.REVIEW : null;
                case CONFIRM -> stage == Status.REVIEW ? Status.APPROVED : null;
                case SCHEDULE -> stage == Status.APPROVED ? Status.SCHEDULED : null;
                case UNSCHEDULE -> stage == Status.SCHEDULED ? Status.APPROVED : null;
                case HOLD -> stage == Status.SCHEDULED ? Status.ON_HOLD : null;
                case RELEASE -> stage == Status.ON_HOLD ? Status.APPROVED : null;
                default -> null;
            };
            if (stage == null) return false;
        }
        return stage == status;
    }

    /** An in-flight retry must still match the completed original, including the order of its failures. */
    public boolean matchesRetrySource(Task original) {
        if (sourceTaskId == null || !sourceTaskId.equals(original.id()) || original.sourceTaskId() != null
                || original.status() != Status.COMPLETED || channel != original.channel()
                || !templateId.equals(original.templateId()) || templateVersion != original.templateVersion()
                || !content.equals(original.content()) || !variables.equals(original.variables())
                || !deliveryPolicy.equals(original.deliveryPolicy())) return false;
        Actor creator = events.get(0).actor();
        Actor originalCreator = original.events().get(0).actor();
        if (creator != Actor.LEGACY && originalCreator != Actor.LEGACY && creator != originalCreator) return false;
        return receipts.stream().map(Receipt::recipient).toList().equals(original.failedRecipients());
    }

    private List<String> failedRecipients() {
        return receipts.stream().filter(r -> r.status() == ReceiptStatus.FAILED).map(Receipt::recipient).toList();
    }

    public static Task create(String id, String title, Template template, List<String> recipients,
                              Instant now, Actor actor) {
        return create(id, title, template, recipients, now, actor, null);
    }

    public static Task create(String id, String title, Template template, List<String> recipients,
                              Instant now, Actor actor, Map<String, ?> inputs) {
        Actor.requireAuthor(actor);
        if (template == null) {
            throw new IllegalArgumentException("请选择模板");
        }
        Template.Rendered message = template.render(inputs, now);
        return new Task(id, UserText.requireVisible(title, "任务名称"), template.id(), template.channel(), message.content(),
                Status.DRAFT, 1, now, now, Receipt.prepareAll(recipients),
                List.of(new Event(Action.CREATE, now, "", actor)), null, null, null,
                template.version(), message.variables(), 0, null, DeliveryPolicy.forTemplate(template.id()));
    }

    public Task edit(long expectedVersion, String newTitle, Template template,
                     List<String> recipients, Instant now, Actor actor) {
        return edit(expectedVersion, newTitle, template, recipients, now, actor, null);
    }

    public Task edit(long expectedVersion, String newTitle, Template template,
                     List<String> recipients, Instant now, Actor actor, Map<String, ?> inputs) {
        requireVersion(expectedVersion);
        if (status != Status.DRAFT || sourceTaskId != null) {
            throw new IllegalStateException("仅未提交的普通草稿可以编辑");
        }
        requireOwner(actor);
        if (template == null) {
            throw new IllegalArgumentException("请选择模板");
        }
        String normalized = normalizeTitle(UserText.requireVisible(newTitle, "任务名称"));
        List<Receipt> nextReceipts = Receipt.prepareAll(recipients);
        boolean templateChanged = !templateId.equals(template.id());
        // Omitted or identical values preserve the exact saved message, even after catalog changes.
        Template.Rendered message = templateChanged || inputs != null
                ? template.render(inputs, now) : new Template.Rendered(content, variables);
        boolean variablesChanged = !variables.equals(message.variables());
        boolean refresh = templateChanged || variablesChanged;
        List<String> changes = new ArrayList<>();
        if (!title.equals(normalized)) changes.add("任务名称");
        if (templateChanged) changes.add("消息模板");
        if (variablesChanged) changes.add("模板变量");
        if (!receipts.equals(nextReceipts)) changes.add("收件人");
        if (changes.isEmpty()) return this;

        Event edit = new Event(Action.EDIT, now, "已修改" + String.join("、", changes), actor);
        return new Task(id, normalized, template.id(), refresh ? template.channel() : channel,
                refresh ? message.content() : content, status, version + 1,
                createdAt, now, nextReceipts, append(edit), null, revisionOf, null,
                refresh ? template.version() : templateVersion, message.variables(), generation, previousAttemptId,
                refresh ? DeliveryPolicy.forTemplate(template.id()) : deliveryPolicy);
    }

    /** A rejection remains final. Its successor has a separate identity and review history. */
    public Task revise(String newId, long expectedVersion, Instant now, Actor actor) {
        requireVersion(expectedVersion);
        if (status != Status.REJECTED || sourceTaskId != null) {
            throw new IllegalStateException("仅被驳回的普通任务可以创建修订草稿");
        }
        requireOwner(actor);
        return revisionDraft(newId, id, 1, null, now, actor);
    }

    private Task revisionDraft(String newId, String rejectedId, int attempt, String previousId, Instant now, Actor actor) {
        List<Receipt> prepared = Receipt.prepareAll(receipts.stream().map(Receipt::recipient).toList());
        String note = attempt == 1 ? "根据驳回意见创建修订草稿" : "第 " + attempt + " 次申请修订，保留上次取消前的修改";
        return new Task(newId, title, templateId, channel, content, Status.DRAFT, 1, now, now,
                prepared, List.of(new Event(Action.CREATE, now, note, actor)), null, rejectedId, null,
                templateVersion, variables, attempt, previousId, deliveryPolicy);
    }

    /** Derive a separate draft from the immutable snapshot, never from a client-supplied list. */
    public Task retryDraft(String newId, long expectedVersion, Instant now, Actor actor) {
        return retryDraft(newId, expectedVersion, now, actor, false);
    }

    public Task retryDraft(String newId, long expectedVersion, Instant now, Actor actor, boolean eventConfirmed) {
        requireVersion(expectedVersion);
        return retryDraft(newId, 1, null, now, actor, eventConfirmed);
    }

    // A check applies to this decision only. Never copy it to a new application or another plan.
    private boolean checkEvent(boolean confirmed) {
        if (!templateId.equals("event") || templateVersion != 1 || variables.containsKey(Template.EVENT_DATE.key())) {
            return false;
        }
        if (!confirmed) throw new IllegalStateException("旧版活动正文没有活动日期，请先人工核对活动仍有效");
        return true;
    }

    private Task retryDraft(String newId, int attempt, String previousId, Instant now, Actor actor, boolean eventConfirmed) {
        if (status != Status.COMPLETED || sourceTaskId != null) {
            throw new IllegalStateException("仅已完成的原任务可以创建重试草稿");
        }
        requireOwner(actor);
        List<String> failed = failedRecipients();
        if (failed.isEmpty()) {
            throw new IllegalStateException("没有需要重试的失败回执");
        }
        if (!Receipt.validTargets(failed)) {
            throw new IllegalStateException("原任务的失败名单重复、超过 100 项或全部被拦截，请核对后再申请重试");
        }
        requireCurrentDate(now, "模板日期已过，不能按原文重试");
        String prefix = "重试 · ";
        int remaining = 60 - prefix.codePointCount(0, prefix.length());
        int length = Math.min(remaining, title.codePointCount(0, title.length()));
        String retryTitle = prefix + title.substring(0, title.offsetByCodePoints(0, length));
        String note = attempt == 1 ? "仅重试原任务的失败项" : "第 " + attempt + " 次申请重试，仅包含原任务的失败项";
        return new Task(newId, retryTitle, templateId, channel, content, Status.DRAFT, 1,
                now, now, Receipt.prepareAll(failed), List.of(new Event(Action.CREATE, now, note, actor, checkEvent(eventConfirmed))),
                id, null, null, templateVersion, variables, attempt, previousId, deliveryPolicy);
    }

    /** A later attempt never reopens a terminal row or inherits its approvals or schedule. */
    public Task reapply(String newId, Task origin, long expectedVersion, int expectedGeneration, Instant now, Actor actor) {
        return reapply(newId, origin, expectedVersion, expectedGeneration, now, actor, false);
    }

    public Task reapply(String newId, Task origin, long expectedVersion, int expectedGeneration, Instant now, Actor actor,
                        boolean eventConfirmed) {
        requireOwner(actor);
        requireVersion(expectedVersion);
        if (generation < 1 || generation != expectedGeneration || generation == Integer.MAX_VALUE) {
            throw new IllegalStateException("申请代次不匹配，请核对申请记录");
        }
        boolean retry = sourceTaskId != null;
        if (status != Status.CANCELLED && !(retry && status == Status.REJECTED)) {
            throw new IllegalStateException("仅已取消的修订或已取消、已驳回的重试可重新申请");
        }
        if (events.stream().anyMatch(event -> event.action() == Action.DISPATCH)
                || receipts.stream().anyMatch(receipt -> receipt.status() != ReceiptStatus.NOT_SENT
                && receipt.status() != ReceiptStatus.BLOCKED)) {
            throw new IllegalStateException("已有投递记录，不能重新申请");
        }
        if (origin == null || !origin.id().equals(retry ? sourceTaskId : revisionOf)) {
            throw new IllegalStateException("原任务与上次申请不匹配");
        }
        origin.requireOwner(actor);
        if (retry) {
            // Recompute from the completed task, never from client input or a cancelled receipt status.
            Task next = origin.retryDraft(newId, generation + 1, id, now, actor, eventConfirmed);
            if (!next.receipts().stream().map(Receipt::recipient).toList()
                    .equals(receipts.stream().map(Receipt::recipient).toList())) {
                throw new IllegalStateException("上次重试名单与原任务失败项不一致");
            }
            return next;
        }
        if (origin.status() != Status.REJECTED || origin.sourceTaskId() != null) {
            throw new IllegalStateException("修订来源必须是被驳回的普通任务");
        }
        return revisionDraft(newId, revisionOf, generation + 1, id, now, actor);
    }

    private void requireVersion(long expectedVersion) {
        if (expectedVersion != version) {
            throw new IllegalStateException("任务版本已变化，请刷新后重试");
        }
    }

    public Task schedule(long expectedVersion, Instant due, Instant now, Actor actor) {
        return schedule(expectedVersion, due, now, actor, false);
    }

    public Task schedule(long expectedVersion, Instant due, Instant now, Actor actor, boolean eventConfirmed) {
        requireVersion(expectedVersion);
        if (status != Status.APPROVED) {
            throw new IllegalStateException("只有已通过复核的待发送任务可以排期");
        }
        requireOwner(actor);
        requireCurrentDate(now, "模板日期已过，无法排期");
        if (due == null || !due.isAfter(now)) {
            throw new IllegalArgumentException("请选择未来的发送时间");
        }
        if (expiredAt(due)) {
            throw new IllegalArgumentException("计划时间超出模板日期的 UTC 有效期");
        }
        if (!hasValidApprovalHistory()) throw new IllegalStateException("审核记录与当前状态不符，请核对后再排期");
        Event event = new Event(Action.SCHEDULE, now, due.toString(), actor,
                sourceTaskId != null && checkEvent(eventConfirmed));
        return new Task(id, title, templateId, channel, content, Status.SCHEDULED, version + 1,
                createdAt, now, receipts, append(event), sourceTaskId, revisionOf, due, templateVersion, variables,
                generation, previousAttemptId, deliveryPolicy);
    }

    /** The worker wakes for either dispatch or expiry, whichever comes first. */
    public Instant nextCheckAt() {
        return switch (status) {
            case PENDING, REVIEW, APPROVED, ON_HOLD -> DeliveryPolicy.dateLimit(variables);
            case SCHEDULED -> {
                Instant limit = DeliveryPolicy.dateLimit(variables);
                yield limit != null && limit.isBefore(scheduledAt) ? limit : scheduledAt;
            }
            default -> null;
        };
    }

    public Task dispatchDue(Instant now) {
        if (status != Status.SCHEDULED || now.isBefore(scheduledAt)) {
            throw new IllegalStateException("任务尚未到达计划发送时间");
        }
        return processDue(now);
    }

    public Task processDue(Instant now) {
        if (!hasConsistentScheduleTime()) throw new IllegalStateException("排期时间与操作记录不符，已暂停处理");
        Instant next = nextCheckAt();
        if (next == null || now.isBefore(next)) {
            throw new IllegalStateException("任务尚未到达处理时间");
        }
        if (expiredAt(now)) {
            return transition(Action.EXPIRE, Status.EXPIRED, "模板日期已过（UTC），终止投递", now, Actor.SYSTEM);
        }
        if (status != Status.SCHEDULED || now.isBefore(scheduledAt)) {
            throw new IllegalStateException("仅到期排期可自动投递");
        }
        if (deliveryPolicy.overdue(scheduledAt, now)) {
            String reason = "超过允许延迟的 " + deliveryPolicy.maxDelayMinutes() + " 分钟";
            if (deliveryPolicy.onLate() == DeliveryPolicy.LateAction.EXPIRE) {
                return transition(Action.EXPIRE, Status.EXPIRED, reason + "，终止投递", now, Actor.SYSTEM);
            }
            return transition(Action.HOLD, Status.ON_HOLD, reason + "，请创建人确认", now, Actor.SYSTEM);
        }
        return transition(Action.DISPATCH, Status.COMPLETED, "定时投递", now, Actor.SYSTEM);
    }

    public Task apply(Action action, long version, String note, Instant now, Actor actor) {
        return apply(action, version, note, now, actor, false);
    }

    public Task apply(Action action, long version, String note, Instant now, Actor actor, boolean eventConfirmed) {
        if (action == null) {
            throw new IllegalArgumentException("请选择操作");
        }
        requireVersion(version);

        Status next = status.after(action);
        switch (action) {
            case APPROVE, CONFIRM, REJECT -> Actor.requireReview(this, actor);
            case CANCEL -> {
                if (actor != Actor.ADMIN) requireOwner(actor);
            }
            default -> requireOwner(actor);
        }
        if (action == Action.SUBMIT) {
            if (revisionOf != null && templateId.equals("survey") && !variables.containsKey(Template.DEADLINE.key())) {
                throw new IllegalStateException("请先编辑修订草稿，补充调研截止日期");
            }
            requireCurrentDate(now, "模板日期已过，无法提交初审");
        } else if (status != Status.DRAFT) {
            // Drafts have no scheduled expiry. Once submitted, only the worker may record a due expiry.
            requireCurrentDate(now, "模板日期已过，请核对系统处理结果");
        }
        if (status == Status.SCHEDULED && deliveryPolicy.overdue(scheduledAt, now)) {
            throw new IllegalStateException("已超过允许延迟，请核对系统处理结果");
        }
        boolean checked = action == Action.DISPATCH && sourceTaskId != null && checkEvent(eventConfirmed);
        return transition(action, next, note, now, actor, checked);
    }

    private boolean expiredAt(Instant at) {
        Instant limit = DeliveryPolicy.dateLimit(variables);
        return limit != null && !at.isBefore(limit);
    }

    private void requireCurrentDate(Instant now, String message) {
        if (now == null) throw new IllegalArgumentException("缺少操作时间");
        if (expiredAt(now)) throw new IllegalStateException(message);
    }

    public boolean hasDeliverableList() {
        return receipts.stream().anyMatch(receipt -> receipt.status() == ReceiptStatus.WAITING)
                && Receipt.validTargets(receipts.stream().map(Receipt::recipient).toList());
    }

    private Task transition(Action action, Status nextStatus, String note, Instant now, Actor actor) {
        return transition(action, nextStatus, note, now, actor, false);
    }

    private Task transition(Action action, Status nextStatus, String note, Instant now, Actor actor, boolean eventConfirmed) {
        if (action == Action.DISPATCH && !hasValidApprovalHistory()) {
            throw new IllegalStateException("审核记录与当前状态不符，已停止投递");
        }
        if ((action == Action.SUBMIT || action == Action.DISPATCH) && !hasDeliverableList()) {
            throw new IllegalStateException("名单重复、超过 100 项或没有可投递的收件人，请核对名单和拦截状态");
        }
        Event event = Event.forAction(action, now, note, actor, eventConfirmed);
        List<Receipt> nextReceipts = action == Action.DISPATCH
                ? receipts.stream().map(r -> r.dispatch(channel, sourceTaskId != null)).toList()
                : receipts;

        return new Task(id, title, templateId, channel, content, nextStatus, this.version + 1,
                createdAt, now, nextReceipts, append(event), sourceTaskId, revisionOf, null, templateVersion, variables,
                generation, previousAttemptId, deliveryPolicy);
    }

    private List<Event> append(Event event) {
        List<Event> history = new ArrayList<>(events);
        history.add(event);
        return history;
    }

    private static <T> List<T> snapshot(List<T> values) {
        if (values == null || values.isEmpty() || values.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("回执和操作记录不能为空");
        }
        return List.copyOf(values);
    }
}
