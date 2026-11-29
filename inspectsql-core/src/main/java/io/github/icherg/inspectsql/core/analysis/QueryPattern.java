package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.Statement;
import io.sqm.core.dialect.SqlDialectId;

import java.util.Objects;

/**
 * A catalog entry that retains the normalized SQM tree for diagnostics and rendering.
 */
public record QueryPattern(String id, SqlDialectId dialect, Statement statement, boolean hasHints) {
    public QueryPattern {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(dialect, "dialect");
        Objects.requireNonNull(statement, "statement");
    }

    @Override
    public String toString() {
        return "QueryPattern[id=" + id + ", dialect=" + dialect.value() + "]";
    }
}
