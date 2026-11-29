package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.Node;

import java.util.Objects;
import java.util.function.Predicate;

/**
 * Defines a named counter that increments for each matching SQM node.
 */
public record CounterCollector(String name, Predicate<Node> matches) {
    public CounterCollector {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(matches, "matches");
    }
}
