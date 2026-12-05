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
     * Inspects the original parsed statement, which can contain literals. Treat
     * it as read-only and use it only during this call. Return safe structural
     * evidence and an empty list when there are no findings. Exclude SQL text,
     * literal values, and other sensitive data from the results.
     */
    List<InspectionResult> inspect(Statement statement);
}
