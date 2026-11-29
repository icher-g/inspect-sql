package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.dialect.SqlDialectId;
import io.sqm.parser.spi.Specs;

import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Resolves the SQM parser configuration registered for a dialect.
 */
public final class Parsers {
    private final Map<SqlDialectId, Supplier<? extends Specs>> factories;

    public Parsers(Map<SqlDialectId, Supplier<? extends Specs>> factories) {
        this.factories = Map.copyOf(factories);
    }

    public Optional<Specs> find(SqlDialectId dialect) {
        return Optional.ofNullable(factories.get(dialect)).map(Supplier::get);
    }
}
