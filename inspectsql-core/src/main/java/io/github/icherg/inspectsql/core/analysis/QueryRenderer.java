package io.github.icherg.inspectsql.core.analysis;

import io.sqm.render.spi.HintRenderDecision;
import io.sqm.render.spi.RenderContext;
import io.sqm.render.spi.SqlDialect;

import java.util.Objects;
import java.util.Optional;

/**
 * Supplies parameterized SQL and optionally the original text for display in a report.
 */
public final class QueryRenderer {
    private static final HintRenderDecision.Comment HINT_REMOVED = new HintRenderDecision.Comment("hint removed");
    private final Renderers renderers;
    private final Display display;
    private final HintDisplay hintDisplay;

    public QueryRenderer(Renderers renderers) {
        this(renderers, Display.NORMALIZED_ONLY);
    }

    public QueryRenderer(Renderers renderers, Display display) {
        this(renderers, display, HintDisplay.MARK_REMOVED);
    }

    public QueryRenderer(Renderers renderers, HintDisplay hintDisplay) {
        this(renderers, Display.NORMALIZED_ONLY, hintDisplay);
    }

    public QueryRenderer(Renderers renderers, Display display, HintDisplay hintDisplay) {
        this.renderers = Objects.requireNonNull(renderers, "renderers");
        this.display = Objects.requireNonNull(display, "display");
        this.hintDisplay = Objects.requireNonNull(hintDisplay, "hintDisplay");
    }

    /**
     * Renders parameterized SQL using the selected hint policy.
     */
    public Optional<String> render(QueryPattern pattern) {
        Objects.requireNonNull(pattern, "pattern");
        try {
            return renderers.find(pattern.dialect()).map(dialect -> render(pattern, dialect));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private String render(QueryPattern pattern, SqlDialect dialect) {
        if (pattern.hasHints() && hintDisplay != HintDisplay.PRESERVE) {
            var decision = hintDisplay == HintDisplay.REMOVE ? HintRenderDecision.Action.OMIT : HINT_REMOVED;
            dialect = HintDisplayDialect.withDecision(dialect, decision);
        }
        return RenderContext.of(dialect).render(pattern.statement()).sql();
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

    /** Controls hints in the parameterized SQL view. */
    public enum HintDisplay {
        REMOVE,
        PRESERVE,
        MARK_REMOVED
    }
}
