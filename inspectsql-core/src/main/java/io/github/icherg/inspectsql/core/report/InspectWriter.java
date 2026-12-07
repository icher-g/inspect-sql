package io.github.icherg.inspectsql.core.report;

/** Writes indented lines, labeled fields, and inline columns for a text report. */
final class InspectWriter {
    private static final String INDENT = "  ";
    private static final String COLUMN_SEPARATOR = " | ";

    private final StringBuilder output = new StringBuilder();
    private int indent;
    private boolean lineStart = true;

    InspectWriter append(Object value) {
        if (lineStart) {
            output.repeat(INDENT, indent);
            lineStart = false;
        }
        output.append(value);
        return this;
    }

    InspectWriter newline() {
        output.append('\n');
        lineStart = true;
        return this;
    }

    InspectWriter indent() {
        indent++;
        return this;
    }

    InspectWriter outdent() {
        indent--;
        return this;
    }

    InspectWriter line(String text) {
        return append(text).newline();
    }

    InspectWriter lineIfNonEmpty(String text) {
        return text.isEmpty() ? this : line(text);
    }

    InspectWriter field(String label, Object value) {
        return append(label).append(": ").append(value).newline();
    }

    InspectWriter column(String text) {
        return append(COLUMN_SEPARATOR).append(text);
    }

    InspectWriter attribute(String name, Object value) {
        return column(name).append('=').append(value);
    }

    @Override
    public String toString() {
        return output.toString();
    }
}
