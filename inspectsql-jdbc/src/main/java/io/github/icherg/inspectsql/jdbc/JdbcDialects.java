package io.github.icherg.inspectsql.jdbc;

import io.github.icherg.inspectsql.core.analysis.DialectProfile;
import io.github.icherg.inspectsql.core.analysis.Parsers;
import io.github.icherg.inspectsql.core.analysis.QueryAnalyzer;
import io.github.icherg.inspectsql.core.analysis.QueryInspector;
import io.github.icherg.inspectsql.core.analysis.QueryRenderer;
import io.github.icherg.inspectsql.core.analysis.Renderers;
import io.sqm.core.dialect.SqlDialectId;
import io.sqm.core.dialect.SqlDialectVersion;
import io.sqm.parser.ansi.AnsiSpecs;
import io.sqm.parser.mysql.spi.MySqlSpecs;
import io.sqm.parser.oracle.spi.OracleSpecs;
import io.sqm.parser.postgresql.spi.PostgresSpecs;
import io.sqm.parser.spi.Specs;
import io.sqm.parser.sqlserver.spi.SqlServerSpecs;
import io.sqm.render.ansi.spi.AnsiDialect;
import io.sqm.render.mysql.spi.MySqlDialect;
import io.sqm.render.oracle.spi.OracleDialect;
import io.sqm.render.postgresql.OrdinalParamExprRenderer;
import io.sqm.render.postgresql.spi.PostgresDialect;
import io.sqm.render.sqlserver.spi.SqlServerDialect;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Resolves JDBC subprotocols to the SQM profiles available to the driver.
 */
final class JdbcDialects {
    static final QueryRenderer RENDERER = new QueryRenderer(new Renderers(Map.of(
        SqlDialectId.ANSI, AnsiDialect::new,
        SqlDialectId.MYSQL, MySqlDialect::new,
        SqlDialectId.ORACLE, OracleDialect::new,
        SqlDialectId.POSTGRESQL, () -> new PostgresDialect(new OrdinalParamExprRenderer()),
        SqlDialectId.SQLSERVER, SqlServerDialect::new)));

    private static final Map<SqlDialectId, ParserProfile> PROFILES = Map.of(
        SqlDialectId.ANSI, new ParserProfile(SqlDialectVersion.of(2016), AnsiSpecs::new),
        SqlDialectId.MYSQL, new ParserProfile(SqlDialectVersion.of(8, 0, 14), MySqlSpecs::new),
        SqlDialectId.ORACLE, new ParserProfile(SqlDialectVersion.of(19, 0), OracleSpecs::new),
        SqlDialectId.POSTGRESQL, new ParserProfile(SqlDialectVersion.of(18, 0), PostgresSpecs::new),
        SqlDialectId.SQLSERVER, new ParserProfile(SqlDialectVersion.of(2019, 0), SqlServerSpecs::new));
    private static final Parsers PARSERS = parsers();

    private JdbcDialects() {
    }

    static QueryAnalyzer analyzerFor(String subprotocol, List<? extends QueryInspector> inspectors) {
        var candidate = SqlDialectId.of(subprotocol);
        var dialect = PROFILES.containsKey(candidate) ? candidate : SqlDialectId.ANSI;
        return new QueryAnalyzer(new DialectProfile(dialect, PROFILES.get(dialect).settingsKey()), PARSERS, inspectors);
    }

    private static Parsers parsers() {
        Map<SqlDialectId, Supplier<? extends Specs>> factories = new HashMap<>();
        PROFILES.forEach((dialect, profile) -> factories.put(dialect, () -> profile.factory().apply(profile.version())));
        return new Parsers(factories);
    }

    private record ParserProfile(SqlDialectVersion version, Function<SqlDialectVersion, Specs> factory) {
        private String settingsKey() {
            return version.patch() == 0 ? version.major() + "." + version.minor() : version.toString();
        }
    }
}
