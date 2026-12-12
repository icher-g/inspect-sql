package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.*;
import io.sqm.core.dialect.SqlDialectId;
import io.sqm.core.walk.RecursiveNodeVisitor;

import java.util.*;
import java.util.regex.Pattern;

/**
 * One named SQL relation and its explicit read/write roles within a query pattern.
 */
public record RelationUsage(String schema, String name, Access access) {
    private static final Pattern BARE_IDENTIFIER = Pattern.compile("[a-zA-Z_][a-zA-Z_0-9$]*");

    public static List<RelationUsage> collect(QueryPattern pattern) {
        var collector = new Collector(pattern.dialect());
        collector.accept(pattern.statement());
        return collector.relations.entrySet().stream()
            .map(entry -> new RelationUsage(entry.getKey().schema(), entry.getKey().name(), entry.getValue()))
            .sorted(Comparator.comparing(RelationUsage::displayName))
            .toList();
    }

    private static String displayIdentifier(String identifier) {
        return BARE_IDENTIFIER.matcher(identifier).matches() ? identifier : '"' + identifier.replace("\"", "\"\"") + '"';
    }

    public String displayName() {
        return (schema == null ? "" : displayIdentifier(schema) + ".") + displayIdentifier(name);
    }

    public enum Access {
        READ, WRITE, READ_AND_WRITE
    }

    private record Name(String schema, String name) {
    }

    private static final class Collector extends RecursiveNodeVisitor<Void> {
        private final SqlDialectId dialect;
        private final Map<Name, Access> relations = new HashMap<>();
        private Set<String> visibleCtes = Set.of();
        private Table nextWriteTarget;

        private Collector(SqlDialectId dialect) {
            this.dialect = dialect;
        }

        @Override
        protected Void accept(Node node) {
            var target = node instanceof Statement statement ? QueryStructure.writeTarget(statement) : null;
            if (target == null) {
                return super.accept(node);
            }
            // SQM visits the designated DML target first, then walks independent read sources.
            var previousTarget = nextWriteTarget;
            nextWriteTarget = target;
            try {
                return super.accept(node);
            } finally {
                nextWriteTarget = previousTarget;
            }
        }

        @Override
        public Void visitWithQuery(WithQuery query) {
            var outerCtes = visibleCtes;
            visibleCtes = new HashSet<>(outerCtes);
            try {
                if (query.recursive() && (dialect.equals(SqlDialectId.POSTGRESQL) || dialect.equals(SqlDialectId.ANSI))) {
                    query.ctes().forEach(cte -> visibleCtes.add(identifier(cte.name())));
                }
                for (var cte : query.ctes()) {
                    var name = identifier(cte.name());
                    if (query.recursive() || dialect.equals(SqlDialectId.SQLSERVER) || dialect.equals(SqlDialectId.ORACLE)) {
                        visibleCtes.add(name);
                    }
                    accept(cte);
                    visibleCtes.add(name);
                }
                return accept(query.body());
            } finally {
                visibleCtes = outerCtes;
            }
        }

        @Override
        public Void visitTable(Table table) {
            var access = Access.READ;
            if (table == nextWriteTarget) {
                access = Access.WRITE;
                nextWriteTarget = null;
            }
            var name = identifier(table.name());
            if (table.schema() != null || !visibleCtes.contains(name)) {
                var schema = table.schema() == null ? null : identifier(table.schema());
                relations.merge(new Name(schema, name), access, (left, right) ->
                    left == right ? left : Access.READ_AND_WRITE);
            }
            return super.visitTable(table);
        }

        private String identifier(Identifier identifier) {
            if (identifier.quoted()) {
                return identifier.value();
            }
            if (dialect.equals(SqlDialectId.POSTGRESQL)) {
                return identifier.value().toLowerCase(Locale.ROOT);
            }
            if (dialect.equals(SqlDialectId.ANSI) || dialect.equals(SqlDialectId.ORACLE)) {
                return identifier.value().toUpperCase(Locale.ROOT);
            }
            return identifier.value();
        }

        @Override
        protected Void defaultResult() {
            return null;
        }
    }
}
