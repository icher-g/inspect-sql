package io.github.icherg.inspectsql.core.analysis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.sqm.core.*;
import io.sqm.core.utils.HashUtils;
import io.sqm.json.SqmJsonMixins;
import io.sqm.parser.spi.ParseContext;

import java.util.*;

import static io.github.icherg.inspectsql.core.analysis.QueryAnalysis.Reason.*;

/**
 * Analyzes statements parsed by the configured SQM dialect.
 */
public final class QueryAnalyzer implements SqlAnalyzer {
    private static final String FINGERPRINT_VERSION = "v1";
    private static final String HINTED_FINGERPRINT_VERSION = "v2";
    // Bump when the implementation of query analysis changes.
    private static final String ANALYSIS_REVISION = "1";
    private static final ObjectWriter FINGERPRINT_WRITER =
        SqmJsonMixins.configure(JsonMapper.builder()
                .addModule(new Jdk8Module())
                .addModule(new JavaTimeModule())
                .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .build())
            .writer();

    private final DialectProfile profile;
    private final Parsers parsers;
    private final Map<String, QueryInspector> inspectors;

    public QueryAnalyzer(DialectProfile profile, Parsers parsers) {
        this(profile, parsers, List.of());
    }

    public QueryAnalyzer(DialectProfile profile, Parsers parsers, List<? extends QueryInspector> inspectors) {
        this.profile = Objects.requireNonNull(profile, "profile");
        this.parsers = Objects.requireNonNull(parsers, "parsers");
        Map<String, QueryInspector> byId = new LinkedHashMap<>();
        for (var inspector : inspectors) {
            var id = inspector.id();
            if (id == null || id.isBlank() || byId.putIfAbsent(id, inspector) != null) {
                throw new IllegalArgumentException("Query inspectors require unique, nonblank IDs");
            }
        }
        this.inspectors = Collections.unmodifiableMap(byId);
    }

    @Override
    public Optional<String> analysisRevision() {
        return Optional.of(ANALYSIS_REVISION);
    }

    @Override
    public QueryAnalysis analyze(String sql) {
        if (sql == null || sql.isBlank()) {
            return new QueryAnalysis.Unavailable(NO_SQL);
        }
        Statement statement;
        try {
            var specs = parsers.find(profile.dialect());
            if (specs.isEmpty()) {
                return new QueryAnalysis.Unavailable(DIALECT_NOT_REGISTERED);
            }
            var parsed = ParseContext.of(specs.get()).parse(Statement.class, sql);
            if (parsed.isError()) {
                return new QueryAnalysis.Unavailable(UNSUPPORTED_SQL);
            }
            statement = parsed.value();
        } catch (RuntimeException e) {
            return new QueryAnalysis.Unavailable(UNSUPPORTED_SQL);
        }

        QueryPattern pattern;
        try {
            var transformer = new PlaceholderTransformer();
            var normalized = (Statement) statement.accept(transformer);
            var dialectName = profile.dialect().value();
            var version = transformer.hasHints ? HINTED_FINGERPRINT_VERSION : FINGERPRINT_VERSION;
            var identity = List.of(version, dialectName, profile.settingsKey(), normalized);
            var digest = HashUtils.sha256Hex(FINGERPRINT_WRITER.writeValueAsBytes(identity));
            pattern = new QueryPattern(
                dialectName + ":" + version + ":" + digest,
                profile.dialect(),
                normalized,
                transformer.hasHints);
        } catch (RuntimeException | JsonProcessingException e) {
            return new QueryAnalysis.Unavailable(NORMALIZATION_UNAVAILABLE);
        }

        if (inspectors.isEmpty()) {
            return new QueryAnalysis.Available(pattern);
        }
        var inspections = new ArrayList<QueryAnalysis.Inspection>();
        int failures = 0;
        for (var entry : inspectors.entrySet()) {
            try {
                var inspector = entry.getValue();
                var results = inspector.inspect(statement);
                for (var result : results) {
                    inspections.add(new QueryAnalysis.Inspection(entry.getKey(), result));
                }
            } catch (RuntimeException | LinkageError e) {
                failures++;
            }
        }
        return new QueryAnalysis.Available(pattern, inspections, failures);
    }

    private static final class PlaceholderTransformer extends TableAliasPreservingTransformer {
        private boolean hasHints;

        @Override
        public Node visitLiteralExpr(LiteralExpr literal) {
            return AnonymousParamExpr.of();
        }

        @Override
        public Node visitNegativeArithmeticExpr(NegativeArithmeticExpr expression) {
            if (expression.expr() instanceof LiteralExpr literal && literal.value() instanceof Number) {
                return AnonymousParamExpr.of();
            }
            return super.visitNegativeArithmeticExpr(expression);
        }

        @Override
        public Node visitStatementHint(StatementHint hint) {
            hasHints = true;
            return hint;
        }

        @Override
        public Node visitTableHint(TableHint hint) {
            hasHints = true;
            return hint;
        }
    }
}
