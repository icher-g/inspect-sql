package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.dialect.SqlDialectId;
import io.sqm.render.spi.SqlDialect;

import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Resolves the SQM rendering dialect registered for a dialect ID.
 */
public final class Renderers {
    private final Map<SqlDialectId, Supplier<? extends SqlDialect>> factories;

    public Renderers(Map<SqlDialectId, Supplier<? extends SqlDialect>> factories) {
        this.factories = Map.copyOf(factories);
    }

    public Optional<SqlDialect> find(SqlDialectId dialect) {
        return Optional.ofNullable(factories.get(dialect)).map(Supplier::get);
    }
}
