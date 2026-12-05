package io.github.icherg.inspectsql.core.observation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ObservationLogTest {
    @Test
    void writesStartupFailureWithoutLeavingABackgroundThread(@TempDir Path directory) throws Exception {
        var log = directory.resolve("diagnostics.log");
        var existingThreads = Thread.getAllStackTraces().keySet();

        ObservationLog.recordStartupFailure(null, log);

        var contents = Files.readString(log);
        assertTrue(contents.contains("ERROR INSTRUMENTATION_FAILED runtime="), contents);
        assertTrue(contents.contains(" count=1"), contents);
        assertDoesNotThrow(() -> ObservationLog.recordStartupFailure(null, directory));
        assertFalse(Thread.getAllStackTraces().keySet().stream()
            .anyMatch(thread -> thread.getName().startsWith("inspectsql-") && !existingThreads.contains(thread)));
    }
}
