package io.github.icherg.inspectsql.core.analysis;

/**
 * Analyzes SQL from one source.
 */
@FunctionalInterface
public interface SqlAnalyzer {
    QueryAnalysis analyze(String sql);
}
