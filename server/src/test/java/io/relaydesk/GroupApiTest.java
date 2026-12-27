package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Actor;
import io.relaydesk.domain.RecipientGroup;
import io.relaydesk.domain.Task;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static io.relaydesk.domain.Actor.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.blankOrNullString;
import static org.hamcrest.Matchers.not;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:apitest;DB_CLOSE_DELAY=-1", "relaydesk.seed=false"})
@AutoConfigureMockMvc
class GroupApiTest {
    private static final String GROUPS = "/api/groups";
    private static final String GROUP = GROUPS + "/{id}";
    private static final String ACTOR = "X-Relay-Actor";
    private static final List<String> ONE = List.of("demo-001");
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcClient jdbc;

    @Test
    @Transactional
    void malformedStoredGroupsAreIsolatedWithoutHidingOtherGroupsOrAllowingWrites() throws Exception {
        var good = read(create("可用分组", ONE), 201, RecipientGroup.class);
        var broken = read(create("数据异常分组", ONE), 201, RecipientGroup.class);
        var invalidVersion = read(create("版本异常分组", ONE), 201, RecipientGroup.class);
        jdbc.sql("UPDATE recipient_group SET members = 'demo-000' WHERE group_id = ?").param(broken.id()).update();
        jdbc.sql("UPDATE recipient_group SET revision = 0 WHERE group_id = ?").param(invalidVersion.id()).update();

        var listed = mvc.perform(get(GROUPS)).andExpect(header().string("X-Relay-Isolated-Count", "2"))
                .andExpect(header().string("Cache-Control", "no-store"));
        assertThat(read(listed, 200, RecipientGroup[].class)).contains(good).doesNotContain(broken, invalidVersion);
        var single = mvc.perform(get(GROUP, good.id())).andExpect(header().string("Cache-Control", "no-store"));
        assertThat(read(single, 200, RecipientGroup.class)).isEqualTo(good);
        error(mvc.perform(get(GROUP, "missing")), 404);
        error(mvc.perform(get(GROUP, broken.id())), 409);
        error(mvc.perform(get(GROUP, invalidVersion.id())), 409);
        error(update(broken, ONE), 409);
        error(remove(broken), 409);
        error(create(broken.name(), ONE), 409);
        error(update(good, List.of("demo-000")), 400);
        assertThat(read(update(good, List.of("demo-002")), 200, RecipientGroup.class).version()).isEqualTo(2);
        assertThat(jdbc.sql("UPDATE recipient_group SET members = 'demo-001' WHERE group_id = ? AND members = 'demo-000'")
                .param(broken.id()).update()).isOne();
        mvc.perform(get(GROUPS)).andExpect(header().string("X-Relay-Isolated-Count", "1"));
        assertThat(read(mvc.perform(get(GROUP, broken.id())), 200, RecipientGroup.class)).isEqualTo(broken);
    }

    @Test
    void onlyAuthorsAndAdminsCanMaintainSharedGroups() throws Exception {
        var creation = Map.of("name", "共享名单", "recipients", ONE);
        error(mvc.perform(post(GROUPS).contentType(APPLICATION_JSON).content(json.writeValueAsBytes(creation))), 403);
        for (Actor actor : List.of(REVIEWER, VERIFIER, SYSTEM, LEGACY)) {
            error(sendAs(actor, post(GROUPS), creation), 403);
        }
        RecipientGroup group = read(sendAs(ADMIN, post(GROUPS), creation), 201, RecipientGroup.class);
        var replacement = Map.of("version", group.version(), "recipients", List.of("demo-002"));
        for (Actor actor : List.of(REVIEWER, VERIFIER)) {
            error(sendAs(actor, put(GROUP, group.id()), replacement), 403);
            error(mvc.perform(delete(GROUP, group.id()).header(ACTOR, actor.name()).param("version", "1")), 403);
        }
        assertThat(groups()).contains(group);
        RecipientGroup shared = read(update(group, List.of("demo-003")), 200, RecipientGroup.class);
        RecipientGroup updated = read(sendAs(ADMIN, put(GROUP, group.id()),
                Map.of("version", shared.version(), "recipients", ONE)), 200, RecipientGroup.class);
        assertThat(read(mvc.perform(delete(GROUP, updated.id()).header(ACTOR, ADMIN.name())
                .param("version", String.valueOf(updated.version()))), 200, RecipientGroup.class)).isEqualTo(updated);
    }

    @Test
    void groupsNormalizeNamesAndRecipientsAndSupportVersionedUpdatesAndDeletion() throws Exception {
        RecipientGroup first = read(create("  活动A  ", List.of("demo-013", " demo-007 ", "demo-007")),
                201, RecipientGroup.class);
        assertThat(first.name()).isEqualTo("活动A");
        assertThat(first.version()).isOne();
        assertThat(first.recipients()).containsExactly("demo-013", "demo-007");
        assertThat(read(create("活动A", first.recipients()), 200, RecipientGroup.class)).isEqualTo(first);
        error(create(" 活动A ", ONE), 409);
        RecipientGroup second = read(create("活动a", ONE), 201, RecipientGroup.class);
        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(groups()).filteredOn(g -> g.name().equals(first.name()) || g.name().equals(second.name()))
                .containsExactly(second, first);

        RecipientGroup updated = read(update(first, ONE), 200, RecipientGroup.class);
        assertThat(updated.id()).isEqualTo(first.id());
        assertThat(updated.name()).isEqualTo(first.name());
        assertThat(updated.version()).isEqualTo(first.version() + 1);
        assertThat(updated.recipients()).isEqualTo(ONE);
        assertThat(read(update(updated, List.of(" demo-001 ", "demo-001")), 200, RecipientGroup.class)).isEqualTo(updated);
        error(update(first, List.of("demo-008")), 409);
        error(remove(first), 409);
        assertThat(read(remove(updated), 200, RecipientGroup.class)).isEqualTo(updated);
        assertThat(groups()).contains(second).noneMatch(g -> g.id().equals(first.id()));
        error(update(updated, ONE), 404);
        error(remove(updated), 404);
    }

    @Test
    void validationCountsUnicodeCodePointsAndLimitsInputBeforeDeduplication() throws Exception {
        String name = "名".repeat(29) + "📬";
        for (Object invalid : List.of(123, false, "  ", "\u00A0", "\u200B\u2060\uFEFF", "\u3164")) {
            error(send(post(GROUPS), Map.of("name", invalid, "recipients", ONE)), 400);
        }
        error(create("不允许\n换行", ONE), 400);
        error(create(name + "字", ONE), 400);
        error(create(name, List.of()), 400);
        error(create(name, Collections.nCopies(101, "demo-001")), 400);
        error(create(name, List.of("demo-013", "demo-099")), 400);
        error(create(name, List.of("demo-000")), 400);
        RecipientGroup group = read(create(" " + name + " ", Collections.nCopies(100, "demo-001")),
                201, RecipientGroup.class);
        assertThat(group.name()).isEqualTo(name);
        assertThat(group.recipients()).isEqualTo(ONE);
        error(update(group, List.of("demo-099")), 400);
        error(send(put(GROUP, group.id()), Map.of("recipients", ONE)), 400);
        error(mvc.perform(delete(GROUP, group.id()).header(ACTOR, AUTHOR.name())), 400);
        for (String invalid : List.of("0", "-1", "1.5", "9999999999999999999")) {
            error(mvc.perform(delete(GROUP, group.id()).header(ACTOR, AUTHOR.name()).param("version", invalid)), 400);
        }
        error(mvc.perform(delete(GROUP, group.id()).header(ACTOR, AUTHOR.name()).param("version", "1", "2")), 400);
        assertThat(groups()).contains(group);
    }

    @Test
    void concurrentUpdatesWithOneVersionCannotOverwriteEachOther() throws Exception {
        RecipientGroup group = read(create("并发更新", ONE), 201, RecipientGroup.class);
        var start = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return update(group, List.of("demo-002"));
            });
            var second = pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return update(group, List.of("demo-003"));
            });
            var a = first.get(10, TimeUnit.SECONDS);
            var b = second.get(10, TimeUnit.SECONDS);
            boolean firstWon = a.andReturn().getResponse().getStatus() == 200;
            RecipientGroup winner = read(firstWon ? a : b, 200, RecipientGroup.class);
            error(firstWon ? b : a, 409);
            assertThat(winner.version()).isEqualTo(group.version() + 1);
            assertThat(winner.recipients()).containsExactly(firstWon ? "demo-002" : "demo-003");
            assertThat(groups()).filteredOn(g -> g.id().equals(group.id())).containsExactly(winner);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void editingOrDeletingAGroupLeavesExistingTaskRecipientsUnchanged() throws Exception {
        RecipientGroup group = read(create("任务名单", List.of("demo-007", "demo-013")), 201, RecipientGroup.class);
        Task task = read(send(post("/api/tasks").header("Idempotency-Key", "group-snapshot"),
                Map.of("title", "到达提醒", "templateId", "arrival", "recipients", group.recipients())), 201, Task.class);
        assertThat(task.receipts()).extracting(r -> r.recipient()).containsExactly("demo-007", "demo-013");
        RecipientGroup updated = read(update(group, ONE), 200, RecipientGroup.class);
        assertThat(read(mvc.perform(get("/api/tasks/{id}", task.id())), 200, Task.class)).isEqualTo(task);
        assertThat(read(remove(updated), 200, RecipientGroup.class)).isEqualTo(updated);
        assertThat(read(mvc.perform(get("/api/tasks/{id}", task.id())), 200, Task.class)).isEqualTo(task);
    }

    private List<RecipientGroup> groups() throws Exception {
        return Arrays.asList(read(mvc.perform(get(GROUPS)), 200, RecipientGroup[].class));
    }

    private ResultActions create(String name, List<String> recipients) throws Exception {
        return send(post(GROUPS), Map.of("name", name, "recipients", recipients));
    }

    private ResultActions update(RecipientGroup group, List<String> recipients) throws Exception {
        return send(put(GROUP, group.id()), Map.of("version", group.version(), "recipients", recipients));
    }

    private ResultActions remove(RecipientGroup group) throws Exception {
        return mvc.perform(delete(GROUP, group.id()).header(ACTOR, AUTHOR.name())
                .param("version", String.valueOf(group.version())));
    }

    private ResultActions send(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return sendAs(AUTHOR, request, body);
    }

    private ResultActions sendAs(Actor actor, MockHttpServletRequestBuilder request, Object body) throws Exception {
        return mvc.perform(request.header(ACTOR, actor.name()).contentType(APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)));
    }

    private <T> T read(ResultActions result, int code, Class<T> type) throws Exception {
        byte[] body = result.andExpect(status().is(code)).andReturn().getResponse().getContentAsByteArray();
        return json.readValue(body, type);
    }

    private void error(ResultActions result, int code) throws Exception {
        result.andExpect(status().is(code)).andExpect(jsonPath("$.message", not(blankOrNullString())));
    }
}
