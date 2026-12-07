package io.github.icherg.inspectsql.core.analysis;

import io.github.icherg.inspectsql.core.configuration.InspectSqlConfiguration;
import io.sqm.core.*;
import io.sqm.core.walk.RecursiveNodeVisitor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.github.icherg.inspectsql.core.analysis.InspectionResult.Location.Kind.*;
import static io.github.icherg.inspectsql.core.analysis.InspectionResult.Severity.INFO;
import static io.github.icherg.inspectsql.core.analysis.InspectionResult.Severity.WARNING;

/**
 * Configurable inspector for wildcard projections, row multiplication, and large IN lists.
 */
public final class StructuralQueryInspector implements QueryInspector {
    public static final String ID = "inspectsql.structure";

    private static final String CONFIGURATION_PREFIX = "inspectsql.inspectors." + ID + ".";
    private static final String IN_LIST_THRESHOLD = CONFIGURATION_PREFIX + "inListThreshold";

    private final Settings settings;

    public StructuralQueryInspector() {
        this(InspectSqlConfiguration.of(Map.of()));
    }

    public StructuralQueryInspector(InspectSqlConfiguration configuration) {
        this(configuration, () -> {
        });
    }

    StructuralQueryInspector(InspectSqlConfiguration configuration, Runnable onInvalidConfiguration) {
        settings = new Settings(
            flag(configuration, "wildcardProjection", onInvalidConfiguration),
            flag(configuration, "rowMultiplication", onInvalidConfiguration),
            flag(configuration, "largeInList", onInvalidConfiguration),
            threshold(configuration, onInvalidConfiguration));
    }

    private static boolean flag(InspectSqlConfiguration configuration, String name, Runnable onInvalidConfiguration) {
        var setting = configuration.find(CONFIGURATION_PREFIX + name);
        if (setting.isPresent()) {
            var value = setting.get().strip();
            if ("false".equalsIgnoreCase(value)) {
                return false;
            }
            if (!"true".equalsIgnoreCase(value)) {
                onInvalidConfiguration.run();
            }
        }
        return true;
    }

    private static int threshold(InspectSqlConfiguration configuration, Runnable onInvalidConfiguration) {
        var setting = configuration.find(IN_LIST_THRESHOLD);
        if (setting.isPresent()) {
            try {
                int value = Integer.parseInt(setting.get().strip());
                if (value >= 0) {
                    return value;
                }
            } catch (NumberFormatException e) {
                // Report the invalid setting below.
            }
            onInvalidConfiguration.run();
        }
        return 100;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public List<InspectionResult> inspect(Statement statement) {
        if (!settings.wildcardProjection() && !settings.rowMultiplication() && !settings.largeInList()) {
            return List.of();
        }
        var findings = new ArrayList<InspectionResult>();
        new RecursiveNodeVisitor<Void>() {
            private int projectionIndex;
            private int joinIndex;
            private int inIndex;

            @Override
            protected Void accept(Node node) {
                switch (node) {
                    case SelectItem item -> inspectProjection(item, projectionIndex++);
                    case ResultItem item -> inspectProjection(item, projectionIndex++);
                    case Join join -> {
                        int index = joinIndex++;
                        if (settings.rowMultiplication() && join instanceof CrossJoin && !(join.right() instanceof Lateral)) {
                            add(Rule.ROW_MULTIPLICATION, index, Map.of("hasJoinPredicate", false));
                        }
                    }
                    case InPredicate predicate -> {
                        int index = inIndex++;
                        int entries = switch (predicate.rhs()) {
                            case RowExpr row -> row.items().size();
                            case RowListExpr rows -> rows.rows().size();
                            default -> 0;
                        };
                        if (settings.largeInList() && entries > settings.inListThreshold()) {
                            add(Rule.LARGE_IN_LIST, index, Map.of(
                                "entries", entries, "threshold", settings.inListThreshold(), "negated", predicate.negated()));
                        }
                    }
                    case Hint hint -> {
                        return null;
                    }
                    case null, default -> {
                    }
                }
                return super.accept(node);
            }

            private void inspectProjection(Node item, int index) {
                if (!settings.wildcardProjection()) {
                    return;
                }
                switch (item) {
                    case StarSelectItem star -> add(Rule.WILDCARD_PROJECTION, index, Map.of("qualified", false));
                    case StarResultItem star -> add(Rule.WILDCARD_PROJECTION, index, Map.of("qualified", false));
                    case QualifiedStarSelectItem star -> add(Rule.WILDCARD_PROJECTION, index, Map.of("qualified", true));
                    case QualifiedStarResultItem star -> add(Rule.WILDCARD_PROJECTION, index, Map.of("qualified", true));
                    case OutputStarResultItem star -> add(Rule.WILDCARD_PROJECTION, index, Map.of("qualified", true));
                    default -> {
                    }
                }
            }

            private void add(Rule rule, int index, Map<String, ?> evidence) {
                findings.add(new InspectionResult(rule.name(), evidence, rule.severity,
                    Optional.of(new InspectionResult.Location(rule.location, index)), rule.explanation, rule.investigation));
            }

            @Override
            protected Void defaultResult() {
                return null;
            }
        }.accept(statement);
        return findings;
    }

    private enum Rule {
        WILDCARD_PROJECTION(INFO, PROJECTION, "The projection requests every column in its scope.",
            "Check which columns the application uses and whether an explicit projection would suffice."),
        ROW_MULTIPLICATION(WARNING, JOIN, "The join can form a Cartesian product before filters are applied.",
            "Check which filters constrain the row combinations and whether the expected row count is intentional."),
        LARGE_IN_LIST(WARNING, IN_PREDICATE, "The explicit list exceeds the configured number of entries.",
            "Check typical list sizes and compare plans for a table-based lookup if this query is costly.");

        private final InspectionResult.Severity severity;
        private final InspectionResult.Location.Kind location;
        private final String explanation;
        private final String investigation;

        Rule(InspectionResult.Severity severity, InspectionResult.Location.Kind location, String explanation,
            String investigation) {
            this.severity = severity;
            this.location = location;
            this.explanation = explanation;
            this.investigation = investigation;
        }
    }

    private record Settings(boolean wildcardProjection, boolean rowMultiplication, boolean largeInList, int inListThreshold) {
    }
}
