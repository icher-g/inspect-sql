package io.github.icherg.inspectsql.core.analysis;

import io.sqm.core.dialect.SqlDialectId;

import java.util.Objects;

/**
 * Identifies a dialect and the parsing settings used to fingerprint its statements.
 */
public record DialectProfile(SqlDialectId dialect, String settingsKey) {
    public DialectProfile {
        Objects.requireNonNull(dialect, "dialect");
        Objects.requireNonNull(settingsKey, "settingsKey");
    }
}
