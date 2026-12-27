package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Actor;
import io.relaydesk.domain.Task;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.blankOrNullString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:taskPages;DB_CLOSE_DELAY=-1", "relaydesk.seed=false"})
@AutoConfigureMockMvc
@Transactional
class TaskPageApiTest {
    private static final String TASKS = "/api/tasks";
    private static final String SIZE = "X-Relay-Page-Size";
    private static final String NEXT = "X-Relay-Next-Before";
    @Autowired MockMvc mvc;
    @Autowired JdbcClient jdbc;
    @Autowired ObjectMapper json;

    @BeforeEach
    void insertFiveTasksWithSparseSequenceNumbers() throws Exception {
        for (int i = 1; i <= 5; i++) {
            String id = "page-" + i;
            Task task = Task.create(id, "分页演练", TemplateCatalog.require("arrival"),
                    List.of("demo-007"), Instant.EPOCH, Actor.AUTHOR);
            jdbc.sql("""
                    INSERT INTO message_task (seq, task_id, request_key, request_body, revision, snapshot)
                    VALUES (?, ?, ?, '{}', ?, ?)
                    """).params(i * 10, id, id, task.version(), json.writeValueAsString(task)).update();
        }
    }

    @Test
    void fullListAndBothFirstPageFormatsUseTheSameDescendingOrder() throws Exception {
        expectTasks(get(TASKS), 0, null, "page-5", "page-4", "page-3", "page-2", "page-1");
        expectTasks(get(TASKS).param("limit", "2"), 0, "40", "page-5", "page-4");
        expectTasks(get(TASKS).header(SIZE, "2"), 0, "40", "page-5", "page-4");
        expectTasks(get(TASKS).param("limit", "2").param("before", "40"), 0, "20", "page-3", "page-2");
        expectTasks(get(TASKS).param("limit", "2").param("before", "20"), 0, null, "page-1");
    }

    @Test
    void anEmptyIsolatedPageKeepsItsCursorAndReportsOnlyItsOwnFailures() throws Exception {
        jdbc.sql("UPDATE message_task SET snapshot = 'null' WHERE seq IN (50, 40, 20)").update();
        expectTasks(get(TASKS).header(SIZE, "2"), 2, "40");
        expectTasks(get(TASKS).param("limit", "2").param("before", "40"), 1, "20", "page-3");
        expectTasks(get(TASKS).param("limit", "2").param("before", "20"), 0, null, "page-1");
        expectTasks(get(TASKS), 3, null, "page-3", "page-1");
    }

    @Test
    void invalidOrAmbiguousPaginationNeverFallsBackToTheFullList() throws Exception {
        for (String limit : List.of("", "0", "101", "abc")) {
            invalid(get(TASKS).param("limit", limit));
        }
        invalid(get(TASKS).param("before", "40"));
        for (String before : List.of("0", "-1", "", "1.5", "9223372036854775808")) {
            invalid(get(TASKS).param("limit", "2").param("before", before));
        }
        invalid(get(TASKS).param("limit", "2", "2"));
        invalid(get(TASKS).param("limit", "2").param("before", "40", "20"));
        invalid(get(TASKS).header(SIZE, "2", "3"));
        invalid(get(TASKS).header(SIZE, "0"));
        invalid(get(TASKS).param("limit", "2").header(SIZE, "2"));
    }

    private void expectTasks(MockHttpServletRequestBuilder request, int isolated, String next, String... ids)
            throws Exception {
        var result = mvc.perform(request).andExpect(status().isOk())
                .andExpect(header().string("X-Relay-Isolated-Count", Integer.toString(isolated)))
                .andExpect(next == null ? header().doesNotExist(NEXT) : header().string(NEXT, next));
        var body = result.andReturn().getResponse().getContentAsByteArray();
        assertThat(json.readValue(body, Task[].class)).extracting(Task::id).containsExactly(ids);
    }

    private void invalid(MockHttpServletRequestBuilder request) throws Exception {
        mvc.perform(request).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", not(blankOrNullString())));
    }
}
