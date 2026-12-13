package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.*;
import io.sqm.core.collect.TableRefsCollector;
import org.jspecify.annotations.Nullable;

import java.util.*;

/**
 * A summary of the normalized SQM tree. Counts include nested queries and CTEs.
 * Named references to describe the SQL, including references to CTEs.
 */
public record QueryStructure(
    StatementKind statementKind,
    Map<String, Long> counts,
    List<TableReference> namedReferences,
    long omittedNamedReferences,
    @Nullable TableReference target
) {
    private static final int MAX_NAMED_REFERENCES = 64;
    private static final StructureCollector COUNTS = new StructureCollector(List.of(
        new CounterCollector("query_blocks", SelectQuery.class::isInstance),
        new CounterCollector("ctes", CteDef.class::isInstance),
        new CounterCollector("projections", node -> node instanceof SelectItem || node instanceof ResultItem),
        new CounterCollector("joins", Join.class::isInstance),
        new CounterCollector("joins_with_on", OnJoin.class::isInstance),
        new CounterCollector("joins_with_using", UsingJoin.class::isInstance),
        new CounterCollector("where_clauses", QueryStructure::hasWhere),
        new CounterCollector("in_predicates", InPredicate.class::isInstance),
        new CounterCollector("group_by_clauses", GroupBy.class::isInstance),
        new CounterCollector("order_by_clauses", OrderBy.class::isInstance),
        new CounterCollector("row_limit_clauses", node -> node instanceof LimitOffset || node instanceof TopSpec),
        new CounterCollector("result_clauses", ResultClause.class::isInstance)
    ));

    public QueryStructure {
        counts = Collections.unmodifiableMap(new LinkedHashMap<>(counts));
        namedReferences = List.copyOf(namedReferences);
    }

    public static QueryStructure summarize(QueryPattern pattern) {
        var statement = pattern.statement();
        var collector = new TableRefsCollector();
        statement.accept(collector);
        var references = collector.getTableRefs().stream().filter(Table.class::isInstance).map(Table.class::cast).toList();
        var retained = references.stream().limit(MAX_NAMED_REFERENCES).map(TableReference::from).toList();
        var target = writeTarget(statement);
        return new QueryStructure(kind(statement), COUNTS.collect(statement), retained,
            references.size() - retained.size(), target == null ? null : TableReference.from(target));
    }

    static @Nullable Table writeTarget(Statement statement) {
        return switch (statement) {
            case InsertStatement insert -> insert.table();
            case UpdateStatement update -> update.table();
            case DeleteStatement delete -> delete.table();
            case MergeStatement merge -> merge.target();
            default -> null;
        };
    }

    private static boolean hasWhere(Node node) {
        return switch (node) {
            case SelectQuery select -> select.where() != null;
            case UpdateStatement update -> update.where() != null;
            case DeleteStatement delete -> delete.where() != null;
            default -> false;
        };
    }

    private static StatementKind kind(Statement statement) {
        return switch (statement) {
            case SelectQuery ignored -> StatementKind.SELECT;
            case CompositeQuery ignored -> StatementKind.SET_QUERY;
            case WithQuery with -> kind(with.body());
            case InsertStatement ignored -> StatementKind.INSERT;
            case UpdateStatement ignored -> StatementKind.UPDATE;
            case DeleteStatement ignored -> StatementKind.DELETE;
            case MergeStatement ignored -> StatementKind.MERGE;
            default -> StatementKind.OTHER;
        };
    }

    public enum StatementKind {
        SELECT, SET_QUERY, INSERT, UPDATE, DELETE, MERGE, OTHER
    }

    public record TableReference(String schema, String name, String alias) {
        private static TableReference from(Table table) {
            return new TableReference(table.schema() == null ? null : table.schema().value(),
                table.name().value(), table.alias() == null ? null : table.alias().value());
        }

        public String displayName() {
            return (schema == null ? "" : schema + ".") + name + (alias == null ? "" : " AS " + alias);
        }
    }
}
