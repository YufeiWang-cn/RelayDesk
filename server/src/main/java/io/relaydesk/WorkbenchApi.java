package io.relaydesk;

import io.relaydesk.domain.Channel;
import io.relaydesk.domain.Task;
import java.util.List;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class WorkbenchApi {
    private final WorkbenchQueries queries;

    WorkbenchApi(WorkbenchQueries queries) {
        this.queries = queries;
    }

    private static <T> ResponseEntity<T> fresh(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    @GetMapping("/task-changes")
    ResponseEntity<Map<String, String>> changes() {
        return fresh(Map.of("token", queries.changeToken()));
    }

    @GetMapping("/tasks/{id}/family")
    ResponseEntity<List<Task>> family(@PathVariable String id) {
        var family = queries.family(id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header("X-Relay-List-Token", family.listToken())
                .header("X-Relay-Report-Token", family.reportToken())
                .body(family.tasks());
    }

    @GetMapping("/tasks/{id}/family-versions")
    ResponseEntity<List<WorkbenchQueries.FamilyVersion>> familyVersions(@PathVariable String id) {
        return fresh(queries.familyVersions(id));
    }

    @GetMapping(value = "/tasks", headers = "X-Relay-View=summary")
    ResponseEntity<WorkbenchQueries.Page> page(@RequestParam MultiValueMap<String, String> params) {
        for (var entry : params.entrySet()) {
            if (!List.of("page", "size", "stage", "channel", "q").contains(entry.getKey()) || entry.getValue().size() != 1)
                throw new IllegalArgumentException("未知或重复的列表参数");
        }
        int page = number(params.getFirst("page"), 1, Integer.MAX_VALUE);
        int size = number(params.getFirst("size"), 8, 100);
        return fresh(queries.page(page, size, params.getFirst("stage"), params.getFirst("channel"), params.getFirst("q")));
    }

    private static int number(String value, int fallback, int max) {
        if (value == null) return fallback;
        try {
            if (value.matches("[1-9][0-9]{0,9}") && Integer.parseInt(value) <= max) return Integer.parseInt(value);
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException("请检查页码和每页条数");
    }

    @GetMapping("/delivery-report")
    ResponseEntity<DeliveryReport.Result> report(@RequestParam(required = false) Channel channel) {
        var report = queries.report(channel);
        var response = ResponseEntity.ok().cacheControl(CacheControl.noStore());
        if (report.token() != null) response.header("X-Relay-Report-Token", report.token());
        return response.body(report.result());
    }
}
