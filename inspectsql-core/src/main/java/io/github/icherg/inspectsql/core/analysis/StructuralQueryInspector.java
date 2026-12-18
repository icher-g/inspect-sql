package io.github.icherg.inspectsql.core.analysis;

import io.github.icherg.inspectsql.core.configuration.Configuration;
import io.sqm.core.*;
import io.sqm.core.walk.RecursiveNodeVisitor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static io.github.icherg.inspectsql.core.analysis.InspectionResult.Location.Kind.*;
import static io.github.icherg.inspectsql.core.analysis.InspectionResult.Severity.INFO;
import static io.github.icherg.inspectsql.core.analysis.InspectionResult.Severity.WARNING;

/**
 * Configurable inspector for wildcard projections, row multiplication, and large IN lists.
 */
public final class StructuralQueryInspector implements QueryInspector {
    public static final String ID = Configuration.STRUCTURAL_INSPECTOR_ID;

    private final boolean wildcardProjection;
    private final boolean rowMultiplication;
    private final boolean largeInList;
    private final int inListThreshold;

    StructuralQueryInspector(Configuration configuration, Consumer<String> onInvalidConfiguration) {
        wildcardProjection = configuration.isWildcardProjectionEnabled(onInvalidConfiguration);
        rowMultiplication = configuration.isRowMultiplicationEnabled(onInvalidConfiguration);
        largeInList = configuration.isLargeInListEnabled(onInvalidConfiguration);
        inListThreshold = configuration.getInListThreshold(onInvalidConfiguration);
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public boolean supportsNormalizedStatement() {
        return true;
    }

    @Override
    public List<InspectionResult> inspect(Statement statement) {
        if (!wildcardProjection && !rowMultiplication && !largeInList) {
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
                        if (rowMultiplication && join instanceof CrossJoin && !(join.right() instanceof Lateral)) {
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
                        if (largeInList && entries > inListThreshold) {
                            add(Rule.LARGE_IN_LIST, index, Map.of("entries", entries, "threshold", inListThreshold, "negated", predicate.negated()));
                        }
                    }
                    case Hint ignored -> {
                        return null;
                    }
                    case null, default -> {
                    }
                }
                return super.accept(node);
            }

            private void inspectProjection(Node item, int index) {
                if (!wildcardProjection) {
                    return;
                }
                switch (item) {
                    case StarSelectItem ignored -> add(Rule.WILDCARD_PROJECTION, index, Map.of("qualified", false));
                    case StarResultItem ignored -> add(Rule.WILDCARD_PROJECTION, index, Map.of("qualified", false));
                    case QualifiedStarSelectItem ignored -> add(Rule.WILDCARD_PROJECTION, index, Map.of("qualified", true));
                    case QualifiedStarResultItem ignored -> add(Rule.WILDCARD_PROJECTION, index, Map.of("qualified", true));
                    case OutputStarResultItem ignored -> add(Rule.WILDCARD_PROJECTION, index, Map.of("qualified", true));
                    default -> {
                    }
                }
            }

            private void add(Rule rule, int index, Map<String, ?> evidence) {
                findings.add(new InspectionResult(rule.name(), evidence, rule.severity,
                    new InspectionResult.Location(rule.location, index), rule.explanation, rule.investigation));
            }

            @Override
            protected Void defaultResult() {
                return null;
            }
        }.accept(statement);
        return findings;
    }

    private enum Rule {
        WILDCARD_PROJECTION(INFO, PROJECTION, "The projection requests every column in its scope.", "Check which columns the application uses and whether an explicit projection would suffice."),
        ROW_MULTIPLICATION(WARNING, JOIN, "The join can form a Cartesian product before filters are applied.", "Check which filters constrain the row combinations and whether the expected row count is intentional."),
        LARGE_IN_LIST(WARNING, IN_PREDICATE, "The explicit list exceeds the configured number of entries.", "Check typical list sizes and compare plans for a table-based lookup if this query is costly.");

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

}
