package io.github.icherg.inspectsql.core.report;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Writes a report in one output format.
 */
public interface InspectWriter {
    /**
     * Writes one UTF-8 document containing the supplied source reports.
     * The caller owns the output stream.
     */
    void write(OutputStream output, QueryReport... reports) throws IOException;
}
