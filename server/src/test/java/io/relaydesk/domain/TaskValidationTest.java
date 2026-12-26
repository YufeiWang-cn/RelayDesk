package io.relaydesk.domain;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

import static io.relaydesk.domain.Actor.*;
import static org.junit.jupiter.api.Assertions.*;

class TaskValidationTest {
    private static final Instant NOW = Instant.EPOCH;
    private static final Template TEMPLATE = new Template("t2", "演示邮件", Channel.EMAIL, "测试内容");
    private static final List<String> ONE = List.of("demo-001");

    private static Task create(String title, List<String> recipients) {
        return Task.create("job2", title, TEMPLATE, recipients, NOW, AUTHOR);
    }

    @Test
    void trimsTitleAndCountsUnicodeCharacters() {
        assertEquals("名", create(" \t名\n", ONE).title());
        String limit = "测".repeat(59) + "📨";
        assertEquals(limit, create(" " + limit + " ", ONE).title());
        for (String invalid : Arrays.asList(null, "", " \t\n", limit + "字")) {
            assertThrows(IllegalArgumentException.class, () -> create(invalid, ONE));
        }
    }

    @Test
    void acceptsOneThroughOneHundredEntriesAndChecksSizeBeforeDeduplication() {
        assertEquals(1, create("任务", ONE).receipts().size());
        var hundred = IntStream.range(100, 200).mapToObj(i -> "demo-" + i).toList();
        assertEquals(100, create("任务", hundred).receipts().size());
        assertEquals(1, create("任务", Collections.nCopies(100, "demo-001")).receipts().size());
        assertThrows(IllegalArgumentException.class, () -> create("任务", null));
        assertThrows(IllegalArgumentException.class, () -> create("任务", List.of()));
        assertThrows(IllegalArgumentException.class, () -> create("任务", Collections.nCopies(101, "demo-001")));
    }

    @Test
    void rejectsMalformedRecipientsEvenAlongsideAValidOne() {
        for (String invalid : Arrays.asList(null, "", " ", "demo-000", "demo-00", "demo-1000",
                "demo-٠١٢", "demo-+12", "DEMO-123", "demo-1a2", "demo-123x", "x-demo-123")) {
            assertThrows(IllegalArgumentException.class,
                    () -> create("任务", Arrays.asList("demo-001", invalid)), String.valueOf(invalid));
        }
        String privateInput = "invalid-private-value";
        var error = assertThrows(IllegalArgumentException.class, () -> create("任务", List.of(privateInput)));
        assertFalse(error.getMessage().contains(privateInput));
    }

    @Test
    void disallowsOnlyBlockedListsButAllowsSimulatedDeliveryFailures() {
        assertThrows(IllegalArgumentException.class, () -> create("任务", List.of("demo-099")));
        assertThrows(IllegalArgumentException.class,
                () -> create("任务", List.of("demo-013", "demo-099", "demo-013")));
        assertEquals(ReceiptStatus.WAITING, create("任务", List.of("demo-100")).receipts().get(0).status());
    }

    @Test
    void rejectionNeedsTrimmedReasonAtEitherReviewStage() {
        Task pending = create("任务", ONE).apply(Action.SUBMIT, 1, null, NOW, AUTHOR);
        Task review = pending.apply(Action.APPROVE, 2, null, NOW, REVIEWER);
        String limit = "意".repeat(199) + "📨";
        for (Task task : List.of(pending, review)) {
            Actor actor = task.status() == Status.PENDING ? REVIEWER : VERIFIER;
            for (String invalid : Arrays.asList(null, "", "\t \n", "\u00A0\u202F\u3000", "\u200B\u200D\uFEFF",
                    "\u2060\u202E\u00AD", "\u0301\uFE0F", "\u115F\u1160\u2800\u3164\uFFA0", limit + "字")) {
                assertThrows(IllegalArgumentException.class,
                        () -> task.apply(Action.REJECT, task.version(), invalid, NOW, actor));
            }
            for (String valid : List.of("退", "👩‍💻", "请核对\n收件人", limit)) {
                Task rejected = task.apply(Action.REJECT, task.version(), "\u00A0 " + valid + " \uFEFF", NOW, actor);
                assertEquals(Status.REJECTED, rejected.status());
                assertEquals(valid, rejected.events().get(rejected.events().size() - 1).note());
            }
        }
        assertThrows(IllegalArgumentException.class, () -> review.apply(Action.CONFIRM, 3, limit + "字", NOW, VERIFIER));
    }

    @Test
    void missingRequiredFieldsUseDomainValidationErrors() {
        assertThrows(IllegalArgumentException.class, () -> new Template("t3", "模板", Channel.RCS, " "));
        assertThrows(IllegalArgumentException.class, () -> new Template("t3", "模板", null, "消息"));
        assertThrows(IllegalArgumentException.class, () -> Task.create("", "任务", TEMPLATE, ONE, NOW, AUTHOR));
        assertThrows(IllegalArgumentException.class, () -> Task.create("job2", "任务", null, ONE, NOW, AUTHOR));
        assertThrows(IllegalArgumentException.class, () -> Task.create("job2", "任务", TEMPLATE, ONE, null, AUTHOR));
        Task draft = create("任务", ONE);
        assertThrows(IllegalArgumentException.class, () -> draft.apply(null, 1, null, NOW, AUTHOR));
        assertThrows(IllegalArgumentException.class, () -> draft.apply(Action.SUBMIT, 1, null, null, AUTHOR));
    }
}
