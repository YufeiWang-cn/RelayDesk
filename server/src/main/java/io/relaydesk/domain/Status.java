package io.relaydesk.domain;

public enum Status {
    DRAFT, PENDING, REVIEW, APPROVED, SCHEDULED, REJECTED, COMPLETED, CANCELLED;

    Status after(Action action) {
        return switch (action) {
            case CREATE -> throw new IllegalArgumentException("创建操作仅可用于新建任务");
            case EDIT -> throw new IllegalArgumentException("编辑草稿需使用独立的编辑接口");
            case SCHEDULE -> throw new IllegalArgumentException("设置时间请使用定时发送接口");
            case UNSCHEDULE -> moveIf(this == SCHEDULED, APPROVED);
            case SUBMIT -> moveIf(this == DRAFT, PENDING);
            case APPROVE -> moveIf(this == PENDING, REVIEW);
            case CONFIRM -> moveIf(this == REVIEW, APPROVED);
            case REJECT -> moveIf(this == PENDING || this == REVIEW, REJECTED);
            case DISPATCH -> moveIf(this == APPROVED, COMPLETED);
            case CANCEL -> moveIf(!isTerminal(), CANCELLED);
        };
    }

    private boolean isTerminal() {
        return this == REJECTED || this == COMPLETED || this == CANCELLED;
    }

    private static Status moveIf(boolean allowed, Status target) {
        if (!allowed) {
            throw new IllegalStateException("当前任务状态不允许此操作");
        }
        return target;
    }
}
