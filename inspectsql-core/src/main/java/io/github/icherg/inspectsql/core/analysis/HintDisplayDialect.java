package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.Hint;
import io.sqm.core.Node;
import io.sqm.core.StatementHint;
import io.sqm.core.TableHint;
import io.sqm.core.dialect.DialectCapabilities;
import io.sqm.render.SqlWriter;
import io.sqm.render.repos.DefaultRenderersRepository;
import io.sqm.render.spi.*;

/**
 * Applies a hint display policy without modifying the supplied dialect's renderer registry.
 */
record HintDisplayDialect(SqlDialect delegate, RenderersRepository renderers) implements SqlDialect {
    static SqlDialect withDecision(SqlDialect dialect, HintRenderDecision decision) {
        var overrides = new DefaultRenderersRepository().register(new HiddenHintRenderer<>(StatementHint.class, decision)).register(new HiddenHintRenderer<>(TableHint.class, decision));
        var original = dialect.renderers();
        var renderers = new RenderersRepository() {
            @Override
            public <T extends Node> Renderer<T> get(Class<T> type) {
                var override = overrides.get(type);
                return override == null ? original.get(type) : override;
            }

            @Override
            public <T extends Node> ListRenderer<T> getListRenderer(Class<T> elementType) {
                return original.getListRenderer(elementType);
            }

            @Override
            public RenderersRepository register(Renderer<?> renderer) {
                throw new UnsupportedOperationException();
            }
        };
        return new HintDisplayDialect(dialect, renderers);
    }

    @Override
    public PreparedNode beforeRender(Node root, RenderOptions options) {
        return delegate.beforeRender(root, options);
    }

    @Override
    public String name() {
        return delegate.name();
    }

    @Override
    public IdentifierQuoter quoter() {
        return delegate.quoter();
    }

    @Override
    public ValueFormatter formatter() {
        return delegate.formatter();
    }

    @Override
    public Operators operators() {
        return delegate.operators();
    }

    @Override
    public Booleans booleans() {
        return delegate.booleans();
    }

    @Override
    public NullSorting nullSorting() {
        return delegate.nullSorting();
    }

    @Override
    public PaginationStyle paginationStyle() {
        return delegate.paginationStyle();
    }

    @Override
    public boolean usesAsForTableAliases() {
        return delegate.usesAsForTableAliases();
    }

    @Override
    public DialectCapabilities capabilities() {
        return delegate.capabilities();
    }

    private record HiddenHintRenderer<H extends Hint>(Class<H> targetType, HintRenderDecision decision) implements HintRenderer<H> {
        @Override
        public HintRenderDecision decision(H hint, RenderContext context) {
            return decision;
        }

        @Override
        public void render(H hint, RenderContext context, SqlWriter writer) {
        }
    }
}
