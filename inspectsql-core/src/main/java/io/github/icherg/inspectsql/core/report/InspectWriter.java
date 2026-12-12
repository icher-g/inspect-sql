package io.github.icherg.inspectsql.core.report;

/** Renders a query report in one output format. */
public interface InspectWriter {
    String write(QueryReport report);
}
