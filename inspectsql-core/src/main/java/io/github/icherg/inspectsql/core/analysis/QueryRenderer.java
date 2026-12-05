package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.Hint;
import io.sqm.core.Node;
import io.sqm.core.Statement;
import io.sqm.core.Table;
import io.sqm.render.SqlWriter;
import io.sqm.render.defaults.DefaultSqlWriter;
import io.sqm.render.spi.ParameterizationMode;
import io.sqm.render.spi.RenderContext;
import io.sqm.render.spi.RenderOptions;
import io.sqm.render.spi.SqlDialect;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Supplies parameterized SQL and optionally the original text for display in a report.
 */
public final class QueryRenderer {
    private static final String HINT_REMOVED = "/* hint removed */";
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
        var context = RenderContext.of(dialect);
        if (!pattern.hasHints() || hintDisplay == HintDisplay.PRESERVE) {
            return context.render(pattern.statement()).sql();
        }

        // TODO(https://github.com/icher-g/sqm/issues/525): Use registered renderers once SQM dispatches hints
        // before writing the dialect's hint syntax. Replace StatementHint and TableHint with EmptyHint for REMOVE
        // (writes nothing) or RemovedHint for MARK_REMOVED (writes /* hint removed */ at the hint location).
        // Leave native hints to the dialect. Use RenderContext.render() for every mode and remove HintMarkerWriter
        // and the explicit beforeRender() call.
        if (hintDisplay == HintDisplay.REMOVE) {
            var statement = new HintRemover(false).apply(pattern.statement());
            return context.render(statement).sql();
        }

        // Record positions after dialect preparation so the writer sees the same nodes.
        var prepared = dialect.beforeRender(pattern.statement(), RenderOptions.of(ParameterizationMode.Inline));
        var transformer = new HintRemover(true);
        var statement = transformer.apply(prepared.node());
        return new HintMarkerWriter(context, transformer.markers).append(statement).toText(prepared.params()).sql();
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

    private static final class HintRemover extends TableAliasPreservingTransformer {
        private final boolean markRemoved;
        private final Map<Node, Integer> markers = new IdentityHashMap<>();

        private HintRemover(boolean markRemoved) {
            this.markRemoved = markRemoved;
        }

        @Override
        protected <T extends Node> T apply(T node) {
            var transformed = super.apply(node);
            if (markRemoved) {
                int count = switch (node) {
                    case Statement statement -> statement.hints().size();
                    case Table table -> table.hints().size();
                    case null, default -> 0;
                };
                if (count > 0) {
                    markers.put(transformed, count);
                }
            }
            return transformed;
        }

        @Override
        protected <T extends Node> boolean apply(List<T> items, List<T> transformedItems) {
            boolean changed = false;
            for (var item : items) {
                if (item instanceof Hint) {
                    changed = true;
                    continue;
                }
                var transformed = apply(item);
                transformedItems.add(transformed);
                changed |= transformed != item;
            }
            return changed;
        }
    }

    private static final class HintMarkerWriter extends DefaultSqlWriter {
        private final Map<Node, Integer> markers;
        private int pendingStatementMarkers;

        private HintMarkerWriter(RenderContext context, Map<Node, Integer> markers) {
            super(context);
            this.markers = markers;
        }

        @Override
        public <T extends Node> SqlWriter append(T node) {
            return appendWithMarkers(null, node);
        }

        @Override
        public <T extends Node> SqlWriter append(Class<T> type, T node) {
            return appendWithMarkers(type, node);
        }

        private <T extends Node> SqlWriter appendWithMarkers(Class<T> type, T node) {
            int count = markers.getOrDefault(node, 0);
            if (count > 0 && node instanceof Statement) {
                int previous = pendingStatementMarkers;
                pendingStatementMarkers = count;
                try {
                    return appendNode(type, node);
                } finally {
                    pendingStatementMarkers = previous;
                }
            }

            appendNode(type, node);
            appendMarkers(count);
            return this;
        }

        private <T extends Node> SqlWriter appendNode(Class<T> type, T node) {
            return type == null ? super.append(node) : super.append(type, node);
        }

        @Override
        public SqlWriter append(String fragment) {
            super.append(fragment);
            if (pendingStatementMarkers > 0 && fragment != null && !fragment.isBlank()) {
                // SQM emits the leading statement keyword before its hint list.
                appendMarkers(pendingStatementMarkers);
                pendingStatementMarkers = 0;
            }
            return this;
        }

        private void appendMarkers(int count) {
            for (int index = 0; index < count; index++) {
                space();
                super.append(HINT_REMOVED);
            }
        }
    }
}
