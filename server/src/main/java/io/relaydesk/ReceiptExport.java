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
    private static final Set<String> COMPLETED_RESULTS = Set.of("DELIVERED", "FAILED", "BLOCKED");
    private static final Set<String> EXPIRED_RESULTS = Set.of("NOT_SENT", "BLOCKED");
    private static final String HEADER = "\uFEFF任务编号,任务版本,投递通道,虚拟收件人,回执状态,";
    private static final Pattern TASK_ID = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_-]{0,39}");
    private static final MediaType CSV = new MediaType("text", "csv", StandardCharsets.UTF_8);
    private final TaskStore store;

    ReceiptExport(TaskStore store) {
        this.store = store;
    }

    @GetMapping("/api/tasks/{id}/receipts.csv")
    ResponseEntity<byte[]> export(@PathVariable String id, @RequestParam MultiValueMap<String, String> params) {
        String filter = filter(params);
        Task task = store.checked(id);
        boolean expired = task.status() == Status.EXPIRED;
        if (!expired && task.status() != Status.COMPLETED) {
            throw new IllegalStateException("仅已完成或已过期的任务可以导出回执");
        }
        Set<String> results = expired ? EXPIRED_RESULTS : COMPLETED_RESULTS;
        if (!filter.equals("ALL") && !results.contains(filter)) {
            throw new IllegalArgumentException("该任务不支持所选回执状态");
        }
        if (!TASK_ID.matcher(task.id()).matches()
                || (expired && task.sourceTaskId() != null && !TASK_ID.matcher(task.sourceTaskId()).matches())) {
            throw new IllegalStateException("任务编号不适合导出");
        }
        String filename = "relaydesk-" + task.id() + (expired ? "-EXPIRED-" : "-") + filter + ".csv";
        return ResponseEntity.ok()
                .contentType(CSV)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(filename).build().toString())
                .body(encode(task, filter, results));
    }

    private static String filter(MultiValueMap<String, String> params) {
        if (params.isEmpty()) return "ALL";
        List<String> values = params.get("status");
        if (params.size() != 1 || values == null || values.size() != 1 || values.get(0) == null) {
            throw new IllegalArgumentException("请指定一个有效的回执状态");
        }
        String filter = values.get(0);
        if (!filter.equals("ALL") && !COMPLETED_RESULTS.contains(filter) && !EXPIRED_RESULTS.contains(filter)) {
            throw new IllegalArgumentException("未知的回执状态");
        }
        return filter;
    }

    private static byte[] encode(Task task, String filter, Set<String> results) {
        // Only validated identifiers, enums, numbers and a timestamp; no user-authored text.
        StringBuilder csv = new StringBuilder(HEADER);
        String suffix = "," + task.updatedAt();
        if (task.status() == Status.EXPIRED) {
            csv.append("过期记录时间(UTC),任务类型,重试来源编号\r\n");
            suffix += task.sourceTaskId() == null ? ",INITIAL," : ",RETRY," + task.sourceTaskId();
        } else {
            csv.append("投递完成时间(UTC)\r\n");
        }
        String prefix = task.id() + "," + task.version() + "," + task.channel().name() + ",";
        for (Receipt receipt : task.receipts()) {
            String result = receipt.status().name();
            if (!results.contains(result)) {
                throw new IllegalStateException("任务状态与回执不一致，已停止导出");
            }
            if (filter.equals("ALL") || filter.equals(result)) {
                csv.append(prefix).append(receipt.recipient()).append(',').append(result).append(suffix).append("\r\n");
            }
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }
}
