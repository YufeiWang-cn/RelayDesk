package io.relaydesk;

/** The detail and version endpoints must select the same origin, siblings and direct children. */
final class TaskFamily {
    private TaskFamily() {}

    // Each branch seeks one index. Union the primary keys before fetching any snapshots.
    static final String MATCH = """
            seq IN (
                SELECT seq FROM message_task WHERE task_id IN (:id, :parent)
                UNION SELECT seq FROM message_task WHERE retry_origin IN (:id, :parent)
                UNION SELECT seq FROM message_task WHERE revision_origin IN (:id, :parent)
            )
            """;
}
