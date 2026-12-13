package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.observation.ExecutionDetails;
import io.github.icherg.inspectsql.core.observation.ExecutionEvent;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.NullConfiguration;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.slf4j.Log4jLogger;
import org.apache.logging.slf4j.Log4jMarkerFactory;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class NotableEventLoggerTest {
    @Test
    void renewsTheSharedBudgetAsRecordsAgeOut() {
        var now = new AtomicLong();
        try (var context = new LoggerContext("notable-event-logger-test")) {
            context.start(new NullConfiguration());
            var logger = context.getLogger(NotableEventLogger.LOGGER_NAME);
            var messages = new ArrayList<String>();
            var appender = new AbstractAppender("recorded-events", null, null, true, Property.EMPTY_ARRAY) {
                @Override
                public void append(LogEvent event) {
                    messages.add(event.getMessage().getFormattedMessage());
                }
            };
            appender.start();
            logger.addAppender(appender);
            var events = new NotableEventLogger(new Log4jLogger(new Log4jMarkerFactory(), logger, logger.getName()), 1, now::get);
            var runtime = UUID.randomUUID();
            var overflow = new ExecutionEvent(Instant.EPOCH, null, null, true, 5, true, false, ExecutionDetails.Kind.EXECUTE, "private_sql_state\n", null);

            logger.setLevel(Level.OFF);
            assertTrue(events.log(runtime, "first", overflow));
            assertTrue(messages.isEmpty());
            logger.setLevel(Level.WARN);

            assertTrue(events.log(runtime, "first", overflow));
            now.set(TimeUnit.MINUTES.toNanos(1) - 1);
            assertFalse(events.log(runtime, "second", overflow));
            assertEquals(1, messages.size());
            assertEquals("event=execution_failure runtime=" + runtime + " source=first elapsedNanos=5 reason=CATALOG_OVERFLOW", messages.getFirst());

            now.incrementAndGet();
            assertTrue(events.log(runtime, "second", overflow));
            assertEquals(2, messages.size());
        }
    }
}
