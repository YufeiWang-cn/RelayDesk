package io.relaydesk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Actor;
import io.relaydesk.domain.Channel;
import io.relaydesk.domain.Receipt;
import io.relaydesk.domain.ReceiptStatus;
import io.relaydesk.domain.Status;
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
import java.util.List;
import java.util.Map;

import static io.relaydesk.domain.Actor.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:dateTemplates")
@AutoConfigureMockMvc
class DateTemplateApiTest {
    private static final String TASKS = "/api/tasks";
    private static final String DATE = "2099-12-31";
    private static final List<String> RECIPIENTS = List.of("demo-007", "demo-010", "demo-013");
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    @Test
    void catalogDescribesTheDateInputsAndLeavesStaticTemplatesAtVersionOne() throws Exception {
        JsonNode templates = catalog();
        assertThat(templates.findValuesAsText("id"))
                .containsExactly("arrival", "weekly", "exhibition", "event", "welcome", "survey");
        for (JsonNode template : templates) {
            assertThat(template.has("nameEn") || template.has("contentEn")).isFalse();
            String id = template.path("id").asText();
            JsonNode variable = template.path("dateVariable");
            if (id.equals("survey") || id.equals("event")) {
                assertThat(template.path("version").asInt()).isEqualTo(2);
                assertThat(variable.path("key").asText()).isEqualTo(id.equals("survey") ? "deadline" : "eventDate");
                assertThat(variable.path("label").asText()).isEqualTo(id.equals("survey") ? "调研截止日期" : "活动日期");
            } else {
                assertThat(template.path("version").asInt()).isOne();
                assertThat(variable.isNull()).isTrue();
            }
        }
    }

    @Test
    void datesMustBeRealFutureOrCurrentCalendarDatesWithExactlyOneMatchingKey() throws Exception {
        var creation = json.createObjectNode().put("title", "日期校验").put("templateId", "survey");
        creation.set("recipients", json.valueToTree(RECIPIENTS));
        invalid(create("validation", creation));
        creation.putNull("variables");
        invalid(create("validation", creation));
        for (Object value : List.of(Map.of(), Map.of("deadline", "2099-02-29"), Map.of("deadline", "2099-2-1"),
                Map.of("deadline", "2000-01-01"), Map.of("deadline", "2099-12-31T12:00:00Z"),
                Map.of("deadline", 20991231), Map.of("deadline", true), Map.of("eventDate", DATE),
                Map.of("deadline", DATE, "extra", DATE), List.of(DATE), DATE)) {
            creation.set("variables", json.valueToTree(value));
            invalid(create("validation", creation));
        }
        creation.putObject("variables").putNull("deadline");
        invalid(create("validation", creation));
        creation.put("templateId", "arrival").putObject("variables").put("deadline", DATE);
        invalid(create("validation", creation));
        String duplicate = """
                {"title":"重复日期","templateId":"survey","recipients":["demo-001"],
                 "variables":{"deadline":"2099-01-01","deadline":"2099-12-31"}}
                """;
        invalid(mvc.perform(post(TASKS).header("X-Relay-Actor", AUTHOR.name()).header("Idempotency-Key", "validation")
                .contentType(APPLICATION_JSON).content(duplicate)));
        creation.put("templateId", "survey").putObject("variables").put("deadline", "2096-02-29");
        assertThat(read(create("validation", creation), 201).content()).endsWith("调研截止日期：2096-02-29。");
    }

    @Test
    void switchingTemplatesRequiresTheMatchingDateAndOnlyIntentionalChangesReplaceTheSnapshot() throws Exception {
        Task draft = read(create("switch", Map.of("title", "活动", "templateId", "weekly", "recipients", RECIPIENTS)), 201);
        var body = json.createObjectNode().put("title", draft.title()).put("templateId", "event").put("version", draft.version());
        body.set("recipients", json.valueToTree(RECIPIENTS));
        invalid(send(AUTHOR, post(TASKS + "/{id}/edit", draft.id()), body));
        body.putObject("variables").put("deadline", DATE);
        invalid(send(AUTHOR, post(TASKS + "/{id}/edit", draft.id()), body));
        assertThat(detail(draft.id())).isEqualTo(draft);
        body.putObject("variables").put("eventDate", DATE);
        Task dated = read(send(AUTHOR, post(TASKS + "/{id}/edit", draft.id()), body), 200);
        assertThat(dated.templateVersion()).isEqualTo(2);
        assertThat(dated.variables()).isEqualTo(Map.of("eventDate", DATE));
        assertThat(dated.content()).isEqualTo(baseContent("event") + "活动日期：" + DATE + "。");

        body.put("title", "活动更名").put("version", dated.version()).remove("variables");
        Task renamed = read(send(AUTHOR, post(TASKS + "/{id}/edit", draft.id()), body), 200);
        assertThat(renamed.content()).isEqualTo(dated.content());
        assertThat(renamed.templateVersion()).isEqualTo(dated.templateVersion());
        assertThat(renamed.variables()).isEqualTo(dated.variables());
        body.put("version", renamed.version()).putObject("variables").put("eventDate", "2099-10-01");
        Task changed = read(send(AUTHOR, post(TASKS + "/{id}/edit", draft.id()), body), 200);
        assertThat(changed.version()).isEqualTo(renamed.version() + 1);
        assertThat(changed.content()).isEqualTo(baseContent("event") + "活动日期：2099-10-01。");
        body.put("version", changed.version()).put("templateId", "weekly").remove("variables");
        Task reverted = read(send(AUTHOR, post(TASKS + "/{id}/edit", draft.id()), body), 200);
        assertThat(reverted.templateVersion()).isOne();
        assertThat(reverted.variables()).isEmpty();
        assertThat(reverted.content()).isEqualTo(draft.content());
    }

    @Test
    void aLegacySurveyRevisionNeedsAnExplicitUpgradeBeforeResubmission() throws Exception {
        Task rejected = detail("RD-1002");
        assertThat(rejected.status()).isEqualTo(Status.REJECTED);
        assertThat(rejected.templateVersion()).isOne();
        assertThat(rejected.variables()).isEmpty();
        Task draft = read(send(AUTHOR, post(TASKS + "/{id}/revision", rejected.id()),
                Map.of("version", rejected.version())), 201);
        assertThat(draft.content()).isEqualTo(rejected.content());
        assertThat(draft.templateVersion()).isOne();
        assertThat(draft.variables()).isEmpty();
        action(draft, AUTHOR, "SUBMIT").andExpect(status().isConflict());
        var edit = json.createObjectNode().put("title", "调研邀请修订版").put("templateId", "survey")
                .put("version", draft.version());
        edit.set("recipients", json.valueToTree(draft.receipts().stream().map(Receipt::recipient).toList()));
        Task renamed = read(send(AUTHOR, post(TASKS + "/{id}/edit", draft.id()), edit), 200);
        assertThat(renamed.templateVersion()).isOne();
        assertThat(renamed.content()).isEqualTo(rejected.content());
        action(renamed, AUTHOR, "SUBMIT").andExpect(status().isConflict());
        assertThat(detail(draft.id())).isEqualTo(renamed);
        edit.put("version", renamed.version()).putObject("variables").put("deadline", DATE);
        Task upgraded = read(send(AUTHOR, post(TASKS + "/{id}/edit", draft.id()), edit), 200);
        assertThat(upgraded.templateVersion()).isEqualTo(2);
        assertThat(upgraded.variables()).isEqualTo(Map.of("deadline", DATE));
        assertThat(upgraded.content()).isEqualTo(baseContent("survey") + "调研截止日期：" + DATE + "。");
        assertThat(read(action(upgraded, AUTHOR, "SUBMIT"), 200).status()).isEqualTo(Status.PENDING);
        assertThat(detail(rejected.id())).isEqualTo(rejected);
    }

    @Test
    void retryKeepsTheRenderedSurveyAndReplayDistinguishesDifferentDeadlines() throws Exception {
        var body = json.createObjectNode().put("title", "调研").put("templateId", "survey");
        body.set("recipients", json.valueToTree(RECIPIENTS));
        body.putObject("variables").put("deadline", DATE);
        Task draft = read(create("dated-retry", body), 201);
        Task pending = read(action(draft, AUTHOR, "SUBMIT"), 200);
        Task review = read(action(pending, REVIEWER, "APPROVE"), 200);
        Task approved = read(action(review, VERIFIER, "CONFIRM"), 200);
        Task done = read(action(approved, AUTHOR, "DISPATCH"), 200);
        assertThat(read(create("dated-retry", body), 200)).isEqualTo(done);
        body.putObject("variables").put("deadline", "2099-12-30");
        create("dated-retry", body).andExpect(status().isConflict());
        Task retry = read(send(AUTHOR, post(TASKS + "/{id}/retry-draft", done.id()),
                Map.of("version", done.version())), 201);
        assertThat(retry.receipts()).containsExactly(new Receipt("demo-010", ReceiptStatus.WAITING));
        assertThat(retry.templateVersion()).isEqualTo(2);
        assertThat(retry.variables()).isEqualTo(Map.of("deadline", DATE));
        assertThat(retry.content()).isEqualTo(baseContent("survey") + "调研截止日期：" + DATE + "。");
        assertThat(detail(retry.id())).isEqualTo(retry);
        assertThat(detail(done.id())).isEqualTo(done);
    }

    @Test
    void aPreVariableRequestCanStillBeReplayedAfterItsTemplateChanges(@Autowired TaskStore store) throws Exception {
        var old = new Template("survey", "旧版邀请", Channel.RCS, "旧版调研正文。");
        Task draft = Task.create("old-survey", "旧调研", old, RECIPIENTS, Instant.now(), AUTHOR);
        var original = json.createObjectNode().put("title", draft.title()).put("templateId", old.id());
        original.set("recipients", json.valueToTree(RECIPIENTS));
        store.insert("legacy-survey", json.writeValueAsString(original), draft);
        assertThat(read(create("legacy-survey", original), 200)).isEqualTo(draft);
        invalid(create("new-survey", original));
    }

    private JsonNode catalog() throws Exception {
        return json.readTree(mvc.perform(get("/api/templates")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
    }

    private String baseContent(String id) throws Exception {
        for (JsonNode template : catalog()) {
            if (template.path("id").asText().equals(id)) return template.path("content").asText();
        }
        throw new AssertionError("Missing template " + id);
    }

    private Task detail(String id) throws Exception {
        return read(mvc.perform(get(TASKS + "/{id}", id)), 200);
    }

    private ResultActions action(Task task, Actor actor, String action) throws Exception {
        return send(actor, post(TASKS + "/{id}/actions", task.id()), Map.of("action", action, "version", task.version()));
    }

    private ResultActions create(String key, Object body) throws Exception {
        return send(AUTHOR, post(TASKS).header("Idempotency-Key", key), body);
    }

    private ResultActions send(Actor actor, MockHttpServletRequestBuilder request, Object body) throws Exception {
        return mvc.perform(request.header("X-Relay-Actor", actor.name()).contentType(APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)));
    }

    private Task read(ResultActions result, int statusCode) throws Exception {
        return json.readValue(result.andExpect(status().is(statusCode)).andReturn().getResponse().getContentAsByteArray(),
                Task.class);
    }

    private void invalid(ResultActions result) throws Exception {
        result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").isNotEmpty());
    }
}
