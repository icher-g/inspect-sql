package io.github.icherg.inspectsql.core.analysis;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.sqm.core.*;
import io.sqm.core.transform.RecursiveNodeTransformer;
import io.sqm.core.utils.HashUtils;
import io.sqm.json.SqmJsonMixins;
import io.sqm.parser.spi.ParseContext;

import java.util.List;
import java.util.Objects;

import static io.github.icherg.inspectsql.core.analysis.QueryAnalysis.Reason.*;

/**
 * Analyzes statements parsed by the configured SQM dialect.
 */
public final class QueryAnalyzer {
    private static final String FINGERPRINT_VERSION = "v1";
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

    public QueryAnalyzer(DialectProfile profile, Parsers parsers) {
        this.profile = Objects.requireNonNull(profile, "profile");
        this.parsers = Objects.requireNonNull(parsers, "parsers");
    }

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

        try {
            var transformer = new PlaceholderTransformer();
            var normalized = (Statement) statement.accept(transformer);
            var dialectName = profile.dialect().value();
            var identity = List.of(FINGERPRINT_VERSION, dialectName, profile.settingsKey(), normalized);
            var digest = HashUtils.sha256Hex(FINGERPRINT_WRITER.writeValueAsBytes(identity));
            return new QueryAnalysis.Available(new QueryPattern(
                dialectName + ":" + FINGERPRINT_VERSION + ":" + digest,
                profile.dialect(),
                normalized,
                transformer.hasHints));
        } catch (RuntimeException | JsonProcessingException e) {
            return new QueryAnalysis.Unavailable(NORMALIZATION_UNAVAILABLE);
        }
    }

    private static final class PlaceholderTransformer extends RecursiveNodeTransformer {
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
            return super.visitStatementHint(hint);
        }

        @Override
        public Node visitTableHint(TableHint hint) {
            hasHints = true;
            return super.visitTableHint(hint);
        }
    }
}
