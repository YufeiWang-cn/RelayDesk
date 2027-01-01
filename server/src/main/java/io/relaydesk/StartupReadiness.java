package io.relaydesk;

/** One admission decision shared by the HTTP boundary, task commands and scheduled jobs. */
@FunctionalInterface
interface StartupReadiness {
    boolean ready();

    default void requireReady() {
        if (!ready()) throw new Starting();
    }

    final class Starting extends IllegalStateException {}
}
