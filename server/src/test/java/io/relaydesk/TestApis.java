package io.relaydesk;

import java.time.Clock;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Standalone database fixtures do not run the Spring lifecycle. */
final class TestApis {
    private TestApis() {}

    static TaskApi tasks(TaskStore store, Clock clock) {
        return new TaskApi(store, new TaskCommands(store, clock, () -> true));
    }

    static WorkbenchApi workbench(TaskStore store, JdbcClient jdbc, Clock clock) {
        return new WorkbenchApi(new WorkbenchQueries(store, jdbc, clock));
    }
}
