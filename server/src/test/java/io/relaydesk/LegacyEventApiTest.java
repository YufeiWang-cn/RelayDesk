package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Action;
import io.relaydesk.domain.Actor;
import io.relaydesk.domain.Event;
import io.relaydesk.domain.Receipt;
import io.relaydesk.domain.Task;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.ReceiptStatus.*;
import static io.relaydesk.domain.Status.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:legacyEvents", "relaydesk.seed=false"})
@AutoConfigureMockMvc
class LegacyEventApiTest {
    private static final String RETRY = "/api/tasks/{id}/retry-draft";
    private static final String REAPPLY = "/api/tasks/{id}/reapply";
    private static final String ACTIONS = "/api/tasks/{id}/actions";
    private static final String SCHEDULE = "/api/tasks/{id}/schedule";
    private static final String CONFIRMATION = "X-Relay-Event-Confirmed";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired TaskStore store;

    @Test
    void undatedEventRetriesRequireFreshConfirmationButReplayingExistingAttemptsDoesNot() throws Exception {
        Task source = historicalEvent();
        var retryBody = Map.of("version", source.version());
        Task first = requireConfirmation(source, RETRY, retryBody, 201);
        assertRetryDraft(first, source);
        assertThat(first.generation()).isOne();
        Task cancelled = action(first, AUTHOR, Action.CANCEL);
        assertThat(cancelled.status()).isEqualTo(CANCELLED);

        var reapplyBody = Map.of("version", cancelled.version(), "generation", cancelled.generation());
        Task next = requireConfirmation(cancelled, REAPPLY, reapplyBody, 201);
        assertRetryDraft(next, source);
        assertThat(next.generation()).isEqualTo(2);
        assertThat(next.previousAttemptId()).isEqualTo(cancelled.id());

        Task pending = action(next, AUTHOR, Action.SUBMIT);
        Task review = action(pending, REVIEWER, Action.APPROVE);
        Task approved = action(review, VERIFIER, Action.CONFIRM);
        assertThat(approved.status()).isEqualTo(APPROVED);
        assertThat(approved.events()).extracting(Event::actor).containsExactly(AUTHOR, AUTHOR, REVIEWER, VERIFIER);

        Instant due = Instant.parse("2099-12-31T12:00:00Z");
        Task scheduled = requireConfirmation(approved, SCHEDULE,
                Map.of("version", approved.version(), "scheduledAt", due.toString()), 200);
        assertThat(scheduled.status()).isEqualTo(SCHEDULED);
        assertThat(scheduled.scheduledAt()).isEqualTo(due);
        Event schedule = scheduled.events().get(scheduled.events().size() - 1);
        assertThat(schedule).isEqualTo(new Event(Action.SCHEDULE, scheduled.updatedAt(), due.toString(), AUTHOR, true));
        Task automatic = scheduled.dispatchDue(due);
        assertThat(automatic.events().stream().filter(Event::eventConfirmed).map(Event::action))
                .containsExactly(Action.CREATE, Action.SCHEDULE);
        assertThat(automatic.events().get(automatic.events().size() - 1).actor()).isEqualTo(SYSTEM);
        Task withdrawn = action(scheduled, AUTHOR, Action.UNSCHEDULE);
        Task done = requireConfirmation(withdrawn, ACTIONS,
                Map.of("version", withdrawn.version(), "action", "DISPATCH"), 200);
        assertThat(done.status()).isEqualTo(COMPLETED);
        assertThat(done.templateVersion()).isOne();
        assertThat(done.variables()).isEmpty();
        assertThat(done.content()).isEqualTo(TemplateCatalog.EVENT_V1.content());
        assertThat(done.receipts()).containsExactly(new Receipt("demo-010", DELIVERED),
                new Receipt("demo-020", FAILED, "手机号码已停用"));
        assertThat(done.events().stream().filter(Event::eventConfirmed).map(Event::action))
                .containsExactly(Action.CREATE, Action.SCHEDULE, Action.DISPATCH);
        assertThat(done.events().get(done.events().size() - 1))
                .isEqualTo(new Event(Action.DISPATCH, done.updatedAt(), "", AUTHOR, true));
        assertThat(source.events()).noneMatch(Event::eventConfirmed);

        // Each replay returns its own attempt's latest snapshot, without creating a third attempt.
        assertThat(read(send(AUTHOR, post(RETRY, source.id()), retryBody), 200)).isEqualTo(cancelled);
        assertThat(read(send(AUTHOR, post(REAPPLY, cancelled.id()), reapplyBody), 200)).isEqualTo(done);
        assertThat(store.list()).containsExactlyInAnyOrder(source, cancelled, done);
    }

    private Task historicalEvent() throws Exception {
        Instant start = Instant.parse("2024-01-01T00:00:00Z");
        var recipients = List.of("demo-001", "demo-010", "demo-013", "demo-020");
        Task draft = Task.create(UUID.randomUUID().toString(), "旧版活动报名", TemplateCatalog.EVENT_V1, recipients, start, AUTHOR);
        Task pending = draft.apply(Action.SUBMIT, 1, "", start.plusSeconds(1), AUTHOR);
        Task review = pending.apply(Action.APPROVE, 2, "", start.plusSeconds(2), REVIEWER);
        Task approved = review.apply(Action.CONFIRM, 3, "", start.plusSeconds(3), VERIFIER);
        Task source = approved.apply(Action.DISPATCH, 4, "", start.plusSeconds(4), AUTHOR);
        String key = "legacy-event-" + source.id();
        var body = json.createObjectNode().put("title", draft.title()).put("templateId", draft.templateId());
        body.set("recipients", json.valueToTree(recipients));
        store.insert(key, store.write(body), source);
        assertThat(read(send(AUTHOR, post("/api/tasks").header("Idempotency-Key", key), body), 200)).isEqualTo(source);
        return source;
    }

    private void assertRetryDraft(Task draft, Task source) {
        assertThat(draft.status()).isEqualTo(DRAFT);
        assertThat(draft.sourceTaskId()).isEqualTo(source.id());
        assertThat(draft.templateId()).isEqualTo("event");
        assertThat(draft.templateVersion()).isOne();
        assertThat(draft.variables()).isEmpty();
        assertThat(draft.content()).isEqualTo(source.content());
        assertThat(draft.receipts()).containsExactly(new Receipt("demo-010", WAITING), new Receipt("demo-020", WAITING));
        assertThat(draft.events()).extracting(Event::action).containsExactly(Action.CREATE);
        assertThat(draft.events().get(0).eventConfirmed()).isTrue();
        assertThat(draft.events().get(0).actor()).isEqualTo(AUTHOR);
        assertThat(draft.events().get(0).at()).isEqualTo(draft.createdAt());
    }

    private Task requireConfirmation(Task task, String path, Object body, int success) throws Exception {
        List<Task> before = store.list();
        send(AUTHOR, post(path, task.id()), body).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").isNotEmpty());
        assertThat(store.list()).isEqualTo(before);
        return read(send(AUTHOR, post(path, task.id()).header(CONFIRMATION, "true"), body), success);
    }

    private Task action(Task task, Actor actor, Action action) throws Exception {
        return read(send(actor, post(ACTIONS, task.id()), Map.of("version", task.version(), "action", action.name())), 200);
    }

    private ResultActions send(Actor actor, MockHttpServletRequestBuilder request, Object body) throws Exception {
        return mvc.perform(request.header("X-Relay-Actor", actor.name()).contentType(APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)));
    }

    private Task read(ResultActions result, int code) throws Exception {
        return json.readValue(result.andExpect(status().is(code)).andReturn().getResponse().getContentAsByteArray(),
                Task.class);
    }
}
