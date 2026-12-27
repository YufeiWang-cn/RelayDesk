package io.relaydesk;

import io.relaydesk.domain.Actor;
import java.util.NoSuchElementException;
import org.springframework.http.HttpStatus;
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

    record IsolatedProblem(String message, String code) {}

    @ExceptionHandler(SnapshotIsolation.IsolatedTask.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    IsolatedProblem isolated(SnapshotIsolation.IsolatedTask e) {
        return new IsolatedProblem(e.getMessage(), "TASK_ISOLATED");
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
