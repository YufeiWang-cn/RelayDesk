package io.relaydesk;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.relaydesk.domain.Task;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.util.LinkedMultiValueMap;

import static io.relaydesk.domain.Actor.AUTHOR;
import static org.assertj.core.api.Assertions.assertThat;

class WorkbenchQueryPlanTest {
    private static final Instant NOW = Instant.parse("2099-12-30T12:00:00Z");
    private static final Pattern SCANS = Pattern.compile("scanCount: (\\d+)");
    private final EmbeddedDatabase db = new EmbeddedDatabaseBuilder().generateUniqueName(true)
            .setType(EmbeddedDatabaseType.H2).addScript("classpath:schema.sql").build();
    private final JdbcClient jdbc = JdbcClient.create(db);
    private final List<String> queries = new ArrayList<>();
    private final JdbcClient observed = sql -> {
        queries.add(sql);
        return jdbc.sql(sql);
    };
    private final TaskStore store = new TaskStore(observed, new ObjectMapper().findAndRegisterModules());
    private final WorkbenchApi api = TestApis.workbench(store, observed, Clock.fixed(NOW, ZoneOffset.UTC));

    @AfterEach
    void shutdown() {
        db.shutdown();
    }

    private void drafts(int count) {
        var task = Task.create("TOKEN", "TOKEN", TemplateCatalog.require("arrival"), List.of("demo-007"), NOW, AUTHOR);
        jdbc.sql("""
                INSERT INTO message_task(task_id, request_key, request_body, revision, snapshot, summary_title,
                        summary_channel, summary_size, summary_stage, summary_created, report_candidate)
                SELECT 't'||x, 't'||x, '{}', 1, REPLACE(?, 'TOKEN', 't'||x), 't'||x,
                       'SMS', 1, 'DRAFT', TIMESTAMP WITH TIME ZONE '2099-12-30 12:00:00+00', FALSE
                FROM SYSTEM_RANGE(1, ?)
                """).params(store.write(task), count).update();
        jdbc.sql("ANALYZE").update();
    }

    // Explain the SQL actually issued by the store. A LIMIT alone does not bound H2's index scans.
    private void assertScanBound(String statement, int bound, Object... args) {
        String plan = jdbc.sql("EXPLAIN ANALYZE " + statement).params(args).query(String.class).single();
        assertPlanScans(plan, bound);
    }

    private void assertPlanScans(String plan, int bound) {
        var scans = SCANS.matcher(plan);
        assertThat(scans.find()).as(plan).isTrue();
        do {
            assertThat(Integer.parseInt(scans.group(1))).as(plan).isLessThanOrEqualTo(bound);
        } while (scans.find());
    }

    @Test
    void auditAndIsolationCursorsSeekEvenWithDifferentIssueCodes() {
        drafts(1500);
        Long cursor = store.auditProjections(null);
        assertThat(cursor).isEqualTo(1401);
        assertScanBound(queries.get(0), 102, 101);
        queries.clear();
        assertThat(store.auditProjections(cursor)).isEqualTo(1301);
        assertScanBound(queries.get(0), 102, cursor, 101);

        queries.clear();
        store.recheckIsolated();
        assertScanBound(queries.get(0), 1, 101);
        jdbc.sql("""
                UPDATE message_task SET summary_issue = CASE WHEN MOD(seq, 2) = 0 THEN 'PROJECTION_FAILED'
                    ELSE 'SUMMARY_WRITE_FAILED' END WHERE seq <= 105
                """).update();
        queries.clear();
        store.recheckIsolated();
        assertThat(api.page(new LinkedMultiValueMap<>()).getBody().isolated()).isEqualTo(5);
        queries.clear();
        store.recheckIsolated();
        assertScanBound(queries.get(0), 7, 6L, 101);
        assertThat(api.page(new LinkedMultiValueMap<>()).getBody().isolated()).isZero();
    }

    @Test
    void countsUseOneIndexAndAPageOnlyReadsTheRequestedRows() {
        drafts(1500);
        var params = new LinkedMultiValueMap<String, String>();
        var first = api.page(params).getBody();
        assertThat(first.total()).isEqualTo(1500);
        assertThat(first.rows()).hasSize(8);
        assertThat(queries).hasSize(2);
        String plan = jdbc.sql("EXPLAIN ANALYZE " + queries.get(0)).query(String.class).single();
        assertThat(plan).containsIgnoringCase("task_counts");
        assertScanBound(queries.get(1), 9, 8, 0);

        queries.clear();
        params.set("stage", "DRAFT");
        params.set("channel", "SMS");
        params.set("page", "2");
        assertThat(api.page(params).getBody().rows().get(0).id()).isEqualTo("t1492");
        assertThat(queries).hasSize(2);
        assertScanBound(queries.get(1), 17, "DRAFT", "SMS", 8, 8);
    }

    @Test
    void auditPlansSeekSparseStagesAndStopAtThePageBoundaryWhenDense() {
        drafts(15001);
        var params = new LinkedMultiValueMap<String, String>();
        params.set("stage", "AUDIT");
        jdbc.sql("UPDATE message_task SET summary_stage='PENDING', summary_channel='EMAIL' WHERE seq=1").update();
        jdbc.sql("ANALYZE").update();
        var sparse = api.page(params).getBody();
        assertThat(sparse.all()).isEqualTo(15001);
        assertThat(sparse.total()).isOne();
        assertThat(sparse.rows()).extracting(WorkbenchQueries.Summary::id).containsExactly("t1");
        assertScanBound(queries.get(1), 2, 8, 0);

        jdbc.sql("UPDATE message_task SET summary_stage='REVIEW' WHERE seq IN (2,4)").update();
        params.set("size", "2");
        assertThat(api.page(params).getBody().rows()).extracting(WorkbenchQueries.Summary::id).containsExactly("t4", "t2");
        params.set("page", "99");
        var last = api.page(params).getBody();
        assertThat(last.page()).isEqualTo(2);
        assertThat(last.rows()).extracting(WorkbenchQueries.Summary::id).containsExactly("t1");

        jdbc.sql("""
                UPDATE message_task SET summary_stage=CASE WHEN MOD(seq,2)=0 THEN 'PENDING' ELSE 'REVIEW' END
                WHERE seq > 4
                """).update();
        jdbc.sql("ANALYZE").update();
        queries.clear();
        params.set("page", "2");
        var dense = api.page(params).getBody();
        assertThat(dense.total()).isEqualTo(15000);
        assertThat(dense.rows()).extracting(WorkbenchQueries.Summary::id).containsExactly("t14999", "t14998");
        assertScanBound(queries.get(1), 5, 2, 2);
    }

    @Test
    void emptyFiltersSkipThePageAndOnlySearchTitlesWhenThereAreCandidates() {
        drafts(100);
        var params = new LinkedMultiValueMap<String, String>();
        params.set("channel", "RCS");
        params.set("page", "5");
        var empty = api.page(params).getBody();
        assertThat(empty.total()).isZero();
        assertThat(empty.page()).isOne();
        assertThat(empty.rows()).isEmpty();
        assertThat(empty.all()).isEqualTo(100);
        assertThat(queries).hasSize(1);
        queries.clear();
        params.set("q", "unmatched");
        assertThat(api.page(params).getBody().total()).isZero();
        assertThat(queries).hasSize(1);
        queries.clear();
        params.set("channel", "SMS");
        assertThat(api.page(params).getBody().total()).isZero();
        assertThat(queries).hasSize(2).noneMatch(sql -> sql.contains(" LIMIT "));
    }

    @Test
    void familyAndVersionReadsSeekEachRelationshipInsteadOfScanningUnrelatedTasks() {
        drafts(1500);
        assertThat(api.familyVersions("t500").getBody()).containsExactly(new WorkbenchQueries.FamilyVersion("t500", 1));
        assertThat(store.family("t500")).extracting(Task::id).containsExactly("t500");
        var related = queries.stream().filter(sql -> sql.contains("UNION SELECT seq")).toList();
        assertThat(related).hasSize(2);
        for (String sql : related) {
            String plan = jdbc.sql("EXPLAIN ANALYZE " + sql).params(Map.of("id", "t500", "parent", "t500"))
                    .query(String.class).single();
            assertPlanScans(plan, 2);
        }
    }

    @Test
    void directIndexChangesReclassifyRowsAndFilteredCountsWithoutATokenChange() {
        drafts(10);
        var params = new LinkedMultiValueMap<String, String>();
        params.set("stage", "AUDIT");
        params.set("channel", "SMS");
        String token = api.page(params).getBody().token();
        jdbc.sql("UPDATE message_task SET summary_stage='REVIEW' WHERE seq <= 7").update();
        jdbc.sql("UPDATE message_task SET summary_channel='EMAIL' WHERE seq=7").update();
        jdbc.sql("UPDATE message_task SET summary_channel='INVALID' WHERE seq=6").update();
        jdbc.sql("UPDATE message_task SET summary_stage='INVALID' WHERE seq=5").update();
        jdbc.sql("UPDATE message_task SET summary_issue='PROJECTION_FAILED' WHERE seq=4").update();
        jdbc.sql("UPDATE message_task SET summary_size=NULL WHERE seq=3").update();
        var page = api.page(params).getBody();
        assertThat(page.token()).isEqualTo(token);
        assertThat(page.all()).isEqualTo(6);
        assertThat(page.audit()).isEqualTo(3);
        assertThat(page.isolated()).isOne();
        assertThat(page.pending()).isEqualTo(3);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.rows()).extracting(WorkbenchQueries.Summary::id).containsExactly("t2", "t1");
        params.set("q", "t2");
        assertThat(api.page(params).getBody().total()).isOne();
        params.clear();
        store.recheckIsolated();
        store.auditProjections(null);
        var repaired = api.page(params).getBody();
        assertThat(repaired.all()).isEqualTo(10);
        assertThat(repaired.pending()).isZero();
        assertThat(repaired.isolated()).isZero();
        assertThat(repaired.audit()).isZero();
    }
}
