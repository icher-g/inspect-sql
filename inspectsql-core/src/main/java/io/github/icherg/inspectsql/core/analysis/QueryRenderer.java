package io.github.icherg.inspectsql.core.analysis;

import io.sqm.render.spi.RenderContext;

import java.util.Objects;
import java.util.Optional;

/**
 * Supplies parameterized SQL and optionally the original text for display in a report.
 */
public final class QueryRenderer {
    private final Renderers renderers;
    private final Display display;

    public QueryRenderer(Renderers renderers) {
        this(renderers, Display.NORMALIZED_ONLY);
    }

    public QueryRenderer(Renderers renderers, Display display) {
        this.renderers = Objects.requireNonNull(renderers, "renderers");
        this.display = Objects.requireNonNull(display, "display");
    }

    /**
     * Renders parameterized SQL. Hints may carry opaque text, so this view omits hinted SQL.
     */
    public Optional<String> render(QueryPattern pattern) {
        Objects.requireNonNull(pattern, "pattern");
        if (pattern.hasHints()) {
            return Optional.empty();
        }

        try {
            return renderers.find(pattern.dialect())
                .map(dialect -> RenderContext.of(dialect).render(pattern.statement()).sql());
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * Returns the exact SQL supplied for one observation when original display is enabled.
     */
    public Optional<String> renderOriginal(String observedSql) {
        return display == Display.INCLUDE_ORIGINAL ? Optional.ofNullable(observedSql) : Optional.empty();
    }

    public enum Display {
        NORMALIZED_ONLY,
        INCLUDE_ORIGINAL
    }
}
