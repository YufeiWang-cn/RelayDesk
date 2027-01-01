package io.relaydesk;

import io.relaydesk.domain.Actor;
import java.util.NoSuchElementException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
class ApiErrors {
    record Problem(String message) {}

    @ExceptionHandler(Actor.Forbidden.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    Problem forbidden(Actor.Forbidden e) {
        return new Problem(e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Problem badInput(IllegalArgumentException e) {
        return new Problem(e.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Problem invalidJson() {
        return new Problem("请求内容或字段类型有误");
    }

    record CodedProblem(String message, String code) {}

    @ExceptionHandler(StartupReadiness.Starting.class)
    ResponseEntity<CodedProblem> starting() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore()).header(HttpHeaders.RETRY_AFTER, "2")
                .body(new CodedProblem("正在核对启动数据，完成后请刷新再试。", "SERVICE_STARTING"));
    }

    @ExceptionHandler(SnapshotIsolation.IsolatedTask.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    CodedProblem isolated(SnapshotIsolation.IsolatedTask e) {
        return new CodedProblem(e.getMessage(), "TASK_ISOLATED");
    }

    @ExceptionHandler(IllegalStateException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Problem conflict(IllegalStateException e) {
        return new Problem(e.getMessage());
    }

    @ExceptionHandler(NoSuchElementException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    Problem missing(NoSuchElementException e) {
        return new Problem(e.getMessage());
    }
}
