package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.Statement;

import java.util.List;

/**
 * One independent check on an SQM statement.
 */
public interface QueryInspector {
    /**
     * Stable, unique ID used to enable this check and identify its results.
     */
    String id();

    /**
     * Allows inspection of a normalized statement whose literals have been replaced with parameters.
     * Opt in only when findings depend on that normalized statement and fixed inspector settings.
     */
    default boolean supportsNormalizedStatement() {
        return false;
    }

    /**
     * Inspects a read-only statement for the duration of this call. Inspectors receive the original
     * parsed statement by default. Return safe structural evidence and an empty list when there
     * are no findings. Exclude SQL text, literal values, and other sensitive data from the results.
     */
    List<InspectionResult> inspect(Statement statement);
}
