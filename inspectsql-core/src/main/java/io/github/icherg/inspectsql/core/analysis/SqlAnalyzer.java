package io.github.icherg.inspectsql.core.analysis;

import java.util.Optional;

/**
 * Analyzes SQL from one source.
 */
@FunctionalInterface
public interface SqlAnalyzer {
    QueryAnalysis analyze(String sql);

    /**
     * Identifies the analyzer implementation's revision for a source snapshot, if known.
     */
    default Optional<String> analysisRevision() {
        return Optional.empty();
    }
}
