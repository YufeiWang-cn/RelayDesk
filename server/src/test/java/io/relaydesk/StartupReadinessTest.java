package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Task;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;

import static io.relaydesk.domain.Action.*;
import static io.relaydesk.domain.Actor.*;
import static io.relaydesk.domain.Status.COMPLETED;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RelayDeskApplication.class, StartupReadinessTest.BeforeRecovery.class},
        properties = {"spring.datasource.url=jdbc:h2:mem:startup;DB_CLOSE_DELAY=-1", "relaydesk.seed=false"})
@DirtiesContext
class StartupReadinessTest {
    private static final String ACTION = "/tasks/first/actions";
    private static final String SEND = "{\"action\":\"DISPATCH\",\"version\":4}";

    // A real HTTP request between web server startup and the recovery runner, without sleeps.
    @TestConfiguration(proxyBeanMethods = false)
    static class BeforeRecovery implements ApplicationRunner, Ordered {
        @Autowired ServletWebServerApplicationContext server;
        @Autowired TaskStore store;
        @Autowired JdbcClient jdbc;
        @Autowired ObjectMapper mapper;
        @Autowired TaskCommands commands;
        private final HttpClient client = HttpClient.newHttpClient();
        private final Instant now = Instant.parse("2099-12-30T12:00:00Z");
        private boolean checked;

        public int getOrder() { return Ordered.HIGHEST_PRECEDENCE; }

        private Task approve(Task task) {
            return task.apply(SUBMIT, 1, "", now, AUTHOR).apply(APPROVE, 2, "", now, REVIEWER)
                    .apply(CONFIRM, 3, "", now, VERIFIER);
        }

        public void run(ApplicationArguments args) throws Exception {
            Task original = approve(Task.create("source", "启动核验", TemplateCatalog.require("arrival"),
                    List.of("demo-010"), now, AUTHOR)).apply(DISPATCH, 4, "", now, AUTHOR);
            Task first = approve(original.retryDraft("first", 5, now, AUTHOR));
            Task cancelled = first.apply(CANCEL, 4, "", now, AUTHOR);
            Task second = approve(cancelled.reapply("second", original, 5, 1, now, AUTHOR))
                    .apply(DISPATCH, 4, "", now, AUTHOR);
            // The predecessor snapshot has rolled back to APPROVED in an unindexed legacy database.
            store.insert("source", "{}", original);
            store.insert("retry:source", "{}", first);
            store.insert("retry:source:2", "{}", second);
            jdbc.sql("UPDATE message_task SET retry_ref=NULL, retry_origin=NULL, retry_sent_for=NULL").update();

            assertThatThrownBy(() -> commands.act("first", 4L, DISPATCH, "", AUTHOR, false))
                    .isInstanceOf(StartupReadiness.Starting.class);
            for (var response : List.of(request("/readiness", null), request(ACTION, SEND),
                    request("/tasks/source/retry-draft", "{\"version\":5}"),
                    request("/groups", "{\"name\":\"early\",\"recipients\":[\"demo-001\"]}"),
                    request("/delivery-report", null))) {
                assertThat(response.statusCode()).isEqualTo(503);
                assertThat(response.headers().firstValue("Retry-After")).contains("2");
                assertThat(mapper.readTree(response.body()).path("code").asText()).isEqualTo("SERVICE_STARTING");
            }
            assertThat(jdbc.sql("SELECT revision FROM message_task WHERE task_id='first'").query(Long.class).single())
                    .isEqualTo(4L);
            checked = true;
        }

        HttpResponse<String> request(String path, String body) throws Exception {
            String base = "http://127.0.0.1:" + server.getWebServer().getPort() + "/api";
            var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10));
            if (body != null) request.header("Content-Type", "application/json").header("X-Relay-Actor", "AUTHOR")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void afterRecoveryTheValidReceiptSurvivesAndTheRolledBackAttemptRemainsBlocked(
            @Autowired BeforeRecovery fixture) throws Exception {
        assertThat(fixture.checked).isTrue();
        var ready = fixture.request("/readiness", null);
        assertThat(ready.statusCode()).isEqualTo(200);
        assertThat(fixture.mapper.readTree(ready.body()).path("ready").asBoolean()).isTrue();
        var response = fixture.request(ACTION, SEND);
        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(fixture.mapper.readTree(response.body()).path("code").asText()).isEqualTo("TASK_ISOLATED");
        assertThat(fixture.store.checked("second").status()).isEqualTo(COMPLETED);
        assertThat(fixture.jdbc.sql("SELECT task_id FROM message_task WHERE retry_sent_for='source'")
                .query(String.class).list()).containsExactly("second");
        assertThat(fixture.jdbc.sql("SELECT revision FROM message_task WHERE task_id='first'")
                .query(Long.class).single()).isEqualTo(4L);
        assertThat(fixture.request("/groups", "{\"name\":\"ready\",\"recipients\":[\"demo-001\"]}").statusCode())
                .isEqualTo(201);
    }
}
