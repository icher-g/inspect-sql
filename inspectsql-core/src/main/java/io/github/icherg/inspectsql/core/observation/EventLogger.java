package io.github.icherg.inspectsql.core.observation;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

@FunctionalInterface
public interface EventLogger {
    /**
     * Handles a retained event on the monitor worker. Returns false only when a rate limit suppresses the log.
     */
    boolean log(UUID runtimeId, @Nullable String sourceId, ExecutionEvent event);
}
