package io.relaydesk;

import io.relaydesk.domain.Receipt;
import io.relaydesk.domain.Status;
import io.relaydesk.domain.Task;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class ReceiptExport {
    private static final Set<String> FILTERS = Set.of("ALL", "DELIVERED", "FAILED", "BLOCKED");
    private static final Pattern TASK_ID = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_-]{0,39}");
    private static final MediaType CSV = new MediaType("text", "csv", StandardCharsets.UTF_8);
    private final TaskStore store;

    ReceiptExport(TaskStore store) {
        this.store = store;
    }

    @GetMapping("/api/tasks/{id}/receipts.csv")
    ResponseEntity<byte[]> export(@PathVariable String id, @RequestParam MultiValueMap<String, String> params) {
        String filter = filter(params);
        Task task = store.get(id);
        if (task.status() != Status.COMPLETED) {
            throw new IllegalStateException("仅已完成的任务可以导出回执");
        }
        if (!TASK_ID.matcher(task.id()).matches()) {
            throw new IllegalStateException("任务编号不适合导出");
        }
        String filename = "relaydesk-" + task.id() + "-" + filter + ".csv";
        return ResponseEntity.ok()
                .contentType(CSV)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(filename).build().toString())
                .body(encode(task, filter));
    }

    private static String filter(MultiValueMap<String, String> params) {
        if (params.isEmpty()) return "ALL";
        List<String> values = params.get("status");
        if (params.size() != 1 || values == null || values.size() != 1 || values.get(0) == null
                || !FILTERS.contains(values.get(0))) {
            throw new IllegalArgumentException("请指定一个有效的回执状态");
        }
        return values.get(0);
    }

    private static byte[] encode(Task task, String filter) {
        // Only validated identifiers, enums, numbers and a timestamp; no user-authored text.
        StringBuilder csv = new StringBuilder("\uFEFF任务编号,任务版本,投递通道,虚拟收件人,回执状态,投递完成时间(UTC)\r\n");
        String prefix = task.id() + "," + task.version() + "," + task.channel().name() + ",";
        String suffix = "," + task.updatedAt() + "\r\n";
        for (Receipt receipt : task.receipts()) {
            if (filter.equals("ALL") || filter.equals(receipt.status().name())) {
                csv.append(prefix).append(receipt.recipient()).append(',').append(receipt.status().name()).append(suffix);
            }
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }
}
