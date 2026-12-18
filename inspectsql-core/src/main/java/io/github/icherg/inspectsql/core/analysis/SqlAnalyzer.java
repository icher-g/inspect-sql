package io.github.icherg.inspectsql.core.analysis;

import java.util.Optional;

/**
 * Analyzes SQL from one source.
 */
@FunctionalInterface
public interface SqlAnalyzer {
    QueryAnalysis analyze(String sql);

    /**
     * Creates a worker-confined analyzer with a bounded cache for normalized inspection results when supported.
     */
    default SqlAnalyzer withCache(int maxEntries, int maxSqlCharacters, Runnable onEviction) {
        return this;
    }

    /**
     * Identifies the analyzer implementation's revision for a source snapshot, if known.
     */
    default Optional<String> analysisRevision() {
        return Optional.empty();
    }
}
