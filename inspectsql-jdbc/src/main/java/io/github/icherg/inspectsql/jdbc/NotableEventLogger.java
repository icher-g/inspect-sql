package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.observation.ExecutionEvent;
import io.github.icherg.inspectsql.core.observation.QueryMonitor;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Routes notable events through the application's logging backend, with one budget per driver runtime.
 */
final class NotableEventLogger implements QueryMonitor.EventLogger {
    static final String LOGGER_NAME = "inspectsql.events";
    private static final long WINDOW_NANOS = TimeUnit.MINUTES.toNanos(1);

    private final Logger logger;
    private final int maxPerMinute;
    private final LongSupplier nanoTime;
    private final ArrayDeque<Long> admitted = new ArrayDeque<>();

    NotableEventLogger(int maxPerMinute) {
        this(LoggerFactory.getLogger(LOGGER_NAME), maxPerMinute, System::nanoTime);
    }

    NotableEventLogger(Logger logger, int maxPerMinute, LongSupplier nanoTime) {
        this.logger = logger;
        this.maxPerMinute = maxPerMinute;
        this.nanoTime = nanoTime;
    }

    @Override
    public boolean log(UUID runtimeId, @Nullable String sourceId, ExecutionEvent event) {
        if (!logger.isWarnEnabled()) {
            return true;
        }

        if (!tryAcquire()) {
            return false;
        }

        var message = new StringBuilder("event=").append(event.failed() ? "execution_failure" : "slow_execution")
            .append(" runtime=").append(runtimeId)
            .append(" source=").append(sourceId == null ? "unknown" : sourceId)
            .append(" elapsedNanos=").append(event.elapsedNanos());

        if (event.patternId() != null) {
            message.append(" query=").append(event.patternId());
        }
        else {
            if (event.catalogOverflow()) {
                message.append(" reason=CATALOG_OVERFLOW");
            }
            else if (event.analysisUnavailable() != null) {
                message.append(" reason=").append(event.analysisUnavailable());
            }
        }

        if (event.sqlState() != null) {
            message.append(" sqlState=").append(event.sqlState());
        }

        logger.warn(message.toString());
        return true;
    }

    private synchronized boolean tryAcquire() {
        long now = nanoTime.getAsLong();
        while (!admitted.isEmpty() && now - admitted.getFirst() >= WINDOW_NANOS) {
            admitted.removeFirst();
        }
        if (admitted.size() == maxPerMinute) {
            return false;
        }
        admitted.addLast(now);
        return true;
    }
}
