package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.Node;
import io.sqm.core.walk.RecursiveNodeVisitor;

import java.util.*;

/**
 * Runs the configured counters in one SQM visitor pass.
 */
public final class StructureCollector {
    private final List<CounterCollector> collectors;

    public StructureCollector(List<CounterCollector> collectors) {
        this.collectors = List.copyOf(collectors);
        var names = new HashSet<String>();
        for (var collector : this.collectors) {
            if (!names.add(collector.name())) {
                throw new IllegalArgumentException("Duplicate counter name: " + collector.name());
            }
        }
    }

    public Map<String, Long> collect(Node root) {
        Objects.requireNonNull(root, "root");
        var counts = new LinkedHashMap<String, Long>();
        collectors.forEach(collector -> counts.put(collector.name(), 0L));
        new RecursiveNodeVisitor<Void>() {
            @Override
            protected Void accept(Node node) {
                if (node != null) {
                    for (var collector : collectors) {
                        if (collector.matches().test(node)) {
                            counts.merge(collector.name(), 1L, Long::sum);
                        }
                    }
                }
                return super.accept(node);
            }

            @Override
            protected Void defaultResult() {
                return null;
            }
        }.accept(root);
        return Collections.unmodifiableMap(counts);
    }
}
