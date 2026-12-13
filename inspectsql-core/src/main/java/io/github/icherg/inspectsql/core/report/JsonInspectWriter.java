package io.github.icherg.inspectsql.core.report;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamWriteFeature;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.github.icherg.inspectsql.core.analysis.QueryStructure;
import io.github.icherg.inspectsql.core.analysis.RelationUsage;
import io.github.icherg.inspectsql.core.observation.ExecutionEvent;
import io.github.icherg.inspectsql.core.observation.QuerySnapshot.ExecutionStatistics;
import io.github.icherg.inspectsql.core.report.QueryReport.Coverage;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;

/**
 * Writes the versioned JSON representation of one or more source reports.
 */
public final class JsonInspectWriter implements InspectWriter {
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .disable(StreamWriteFeature.AUTO_CLOSE_TARGET).build())
        .addModule(new JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .disable(SerializationFeature.FLUSH_AFTER_WRITE_VALUE)
        .build();

    @Override
    public void write(OutputStream output, QueryReport... reports) throws IOException {
        try (var json = JSON.createGenerator(output)) {
            json.writeStartObject();
            json.writeNumberField("schemaVersion", 1);
            json.writeObjectFieldStart("units");
            json.writeStringField("duration", "nanoseconds");
            json.writeStringField("timestamp", "ISO-8601 UTC");
            json.writeEndObject();
            json.writeArrayFieldStart("sources");
            for (var report : reports) {
                json.writeObject(Source.from(report));
            }
            json.writeEndArray();
            json.writeEndObject();
            json.writeRaw('\n');
        }
    }

    private record Source(
        UUID runtimeId,
        @Nullable String sourceId,
        @Nullable String analysisRevision,
        @Nullable Coverage coverage,
        Iterator<CatalogEntry> catalog,
        Iterator<PatternStatistics> statistics,
        List<ExecutionEvent> events,
        long omittedPatterns,
        long omittedEvents
    ) {
        static Source from(QueryReport report) {
            var catalog = report.patterns().stream().map(pattern -> new CatalogEntry(pattern.patternId(),
                pattern.dialect(), pattern.sql(), pattern.sql() != null ? "AVAILABLE"
                : pattern.sqlOmitted() ? "OMITTED_SIZE_LIMIT" : "UNAVAILABLE",
                pattern.structure(), pattern.relations())).iterator();
            var statistics = report.patterns().stream()
                .map(pattern -> new PatternStatistics(pattern.patternId(), pattern.statistics())).iterator();
            return new Source(report.runtimeId(), report.sourceId(), report.analysisRevision(), report.coverage(),
                catalog, statistics, report.events(), report.omittedPatterns(), report.omittedEvents());
        }
    }

    private record CatalogEntry(String patternId, String dialect, @Nullable String sql, String sqlStatus,
                                QueryStructure structure, List<RelationUsage> relations) {
    }

    private record PatternStatistics(String patternId, ExecutionStatistics execution) {
    }
}
