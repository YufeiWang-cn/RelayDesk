package io.relaydesk.domain;

/** Local simulation personas. SYSTEM and LEGACY are reserved for the event history. */
public enum Actor {
    AUTHOR, REVIEWER, VERIFIER, ADMIN, SYSTEM, LEGACY;

    public static final class Forbidden extends RuntimeException {
        public Forbidden(String message) {
            super(message);
        }
    }

    public static void requireAuthor(Actor actor) {
        if (actor != AUTHOR && actor != ADMIN) {
            throw new Forbidden("仅创建人和管理员可新建任务或维护分组");
        }
    }

    static void requireReview(Task task, Actor actor) {
        if (actor == task.owner() || task.participatedAsOwner(actor)) {
            throw new Forbidden("不能审核自己创建的任务");
        }
        if (task.status() == Status.PENDING) {
            if (actor != REVIEWER && actor != ADMIN) {
                throw new Forbidden("初审需要初审员或管理员身份");
            }
            return;
        }

        if (actor != VERIFIER && actor != ADMIN) {
            throw new Forbidden("复核需要复核员或管理员身份");
        }
        // A missing identity on an old approval remains visible as LEGACY in the audit trail.
        Actor first = task.events().stream()
                .filter(event -> event.action() == Action.APPROVE)
                .map(Event::actor)
                .findFirst()
                .orElseThrow(() -> new Forbidden("缺少初审记录，无法复核"));
        if (actor == first) {
            throw new Forbidden("初审和复核必须由不同身份完成");
        }
    }
}
