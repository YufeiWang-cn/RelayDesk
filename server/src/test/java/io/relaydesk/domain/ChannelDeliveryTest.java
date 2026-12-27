package io.relaydesk.domain;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.util.List;

import static io.relaydesk.domain.Action.*;
import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.ReceiptStatus.*;
import static org.assertj.core.api.Assertions.*;

class ChannelDeliveryTest {
    private static final Instant START = Instant.parse("2026-01-01T10:00:00Z");

    @ParameterizedTest
    @CsvSource({
            "SMS,   demo-991, demo-993, demo-992, 短信网关暂时繁忙, 手机号码已停用",
            "EMAIL, demo-992, demo-991, demo-993, 邮件服务器暂时拒收, 邮箱地址不存在",
            "RCS,   demo-993, demo-992, demo-991, RCS 服务暂时不可用, 终端不支持 RCS"
    })
    void channelExamplesAndClassicNumbersShareTheSameSingleRetryBoundary(
            Channel channel, String temporary, String persistent, String ordinary, String temporaryCause, String persistentCause) {
        Template template = new Template("test", "通道演练", channel, "本机模拟");
        Task draft = Task.create("first", "通道演练", template,
                List.of(temporary, persistent, ordinary, "demo-010", "demo-020", "demo-013"), START, AUTHOR);
        Task first = approve(draft).apply(DISPATCH, 4L, "", START.plusSeconds(4), AUTHOR, true);
        assertThat(first.events()).noneMatch(Event::eventConfirmed);
        assertThat(first.receipts()).containsExactly(
                new Receipt(temporary, FAILED, temporaryCause), new Receipt(persistent, FAILED, persistentCause),
                new Receipt(ordinary, DELIVERED), new Receipt("demo-010", FAILED, temporaryCause),
                new Receipt("demo-020", FAILED, persistentCause), new Receipt("demo-013", BLOCKED));
        Task retry = first.retryDraft("retry", first.version(), START.plusSeconds(5), AUTHOR, true);
        assertThat(retry.events()).noneMatch(Event::eventConfirmed);
        assertThat(retry.receipts()).extracting(Receipt::recipient)
                .containsExactly(temporary, persistent, "demo-010", "demo-020");
        assertThat(retry.receipts()).allMatch(r -> r.status() == WAITING && r.failureReason() == null);
        Task approved = approve(retry);
        Instant due = START.plusSeconds(60);
        Task scheduled = approved.schedule(4L, due, START.plusSeconds(10), AUTHOR, true);
        assertThat(scheduled.events()).noneMatch(Event::eventConfirmed);
        Task sent = scheduled.dispatchDue(due);
        assertThat(sent.receipts()).containsExactly(new Receipt(temporary, DELIVERED),
                new Receipt(persistent, FAILED, persistentCause), new Receipt("demo-010", DELIVERED),
                new Receipt("demo-020", FAILED, persistentCause));
        assertThat(approved.apply(DISPATCH, 4L, "", due, AUTHOR).receipts()).isEqualTo(sent.receipts());
        assertThatThrownBy(() -> sent.retryDraft("third", sent.version(), due.plusSeconds(1), AUTHOR))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void snapshotsWithoutReasonsOrConfirmationStayUnattributedAndRetryable() throws Exception {
        var mapper = new ObjectMapper().findAndRegisterModules();
        Template event = new Template("event", "历史活动", Channel.SMS, "旧版正文");
        Task draft = Task.create("original", "历史活动", event, List.of("demo-010", "demo-020"), START, AUTHOR);
        Task first = approve(draft).apply(DISPATCH, 4L, "", START.plusSeconds(4), AUTHOR);
        var json = mapper.valueToTree(first);
        json.path("receipts").forEach(r -> ((ObjectNode) r).remove("failureReason"));
        Task legacy = mapper.treeToValue(json, Task.class);
        assertThat(legacy.receipts()).allMatch(r -> r.failureReason() == null);
        assertThat(mapper.writeValueAsString(legacy)).doesNotContain("eventConfirmed", "failureReason");
        assertThatThrownBy(() -> legacy.retryDraft("retry", legacy.version(), START.plusSeconds(5), AUTHOR))
                .isInstanceOf(IllegalStateException.class);
        Task retry = legacy.retryDraft("retry", legacy.version(), START.plusSeconds(5), AUTHOR, true);
        assertThat(retry.receipts()).extracting(Receipt::recipient).containsExactly("demo-010", "demo-020");
        var oldRetry = mapper.valueToTree(retry);
        ((ObjectNode) oldRetry.path("events").get(0)).remove("eventConfirmed");
        Task recovered = mapper.treeToValue(oldRetry, Task.class);
        assertThat(recovered.events()).noneMatch(Event::eventConfirmed);
        Task approved = approve(recovered);
        assertThatThrownBy(() -> approved.apply(DISPATCH, 4L, "", START.plusSeconds(9), AUTHOR))
                .isInstanceOf(IllegalStateException.class);
        Task completed = approved.apply(DISPATCH, 4L, "", START.plusSeconds(9), AUTHOR, true);
        assertThat(completed.events().stream().filter(Event::eventConfirmed).map(Event::action))
                .containsExactly(DISPATCH);
    }

    private Task approve(Task task) {
        Instant time = task.createdAt();
        return task.apply(SUBMIT, 1, "", time.plusSeconds(1), AUTHOR)
                .apply(APPROVE, 2, "", time.plusSeconds(2), REVIEWER)
                .apply(CONFIRM, 3, "", time.plusSeconds(3), VERIFIER);
    }
}
