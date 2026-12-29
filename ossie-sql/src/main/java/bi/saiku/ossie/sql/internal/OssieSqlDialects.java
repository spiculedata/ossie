/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.sql.DatabaseMetaData;
import org.apache.calcite.config.NullCollation;
import org.apache.calcite.rel.type.RelDataTypeSystem;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlDialectFactory;
import org.apache.calcite.sql.SqlDialectFactoryImpl;
import org.apache.calcite.sql.SqlDialects;
import org.apache.calcite.sql.dialect.H2SqlDialect;
import org.apache.calcite.sql.dialect.PostgresqlSqlDialect;

/**
 * Pushdown dialects that tell Calcite each warehouse's real native NULL ordering, so that Calcite
 * emits {@code NULLS FIRST}/{@code NULLS LAST} (or MySQL's leading {@code IS NULL} key) wherever
 * the native placement differs from Ossie's default: NULLS LAST for ASC and NULLS FIRST for DESC
 * (core-spec/expression_language.md, "Window ORDER BY NULL Placement"). That default is also
 * Calcite's own ({@code defaultNullCollation=HIGH}), so sorts written without a clause carry the
 * Ossie placement into planning.
 *
 * <ul>
 *   <li>DuckDB sorts NULLs last in both directions (function_mappings.md, "NULL Ordering Defaults
 *       by Engine"). It is otherwise reached through Calcite's Postgres dialect, which assumes
 *       Postgres's NULLS FIRST for DESC and so omits the clause.
 *   <li>H2 sorts NULLs low (first for ASC, last for DESC) unless DEFAULT_NULL_ORDERING is changed;
 *       Calcite's stock H2 dialect assumes high.
 *   <li>Postgres and MySQL: Calcite's stock dialects already describe them correctly.
 * </ul>
 *
 * <p>The dialects built here also allow 38-digit DECIMAL casts ({@link OssieTypeSystem}): Calcite
 * caps every DECIMAL cast it unparses at the dialect's limit, 19 digits by default, so the widened
 * dividend of an OSSIE_SQL_2026 true division of a BIGINT would otherwise overflow on the
 * warehouse. MySQL's stock dialect already allows 65 digits.
 *
 * <p>The spec fixes the default NULL placement for OSSIE_SQL_2026 expressions only, and only
 * portable expressions are rewritten, so these dialects are used only for a model that declares at
 * least one portable expression. A model with only legacy ANSI_SQL expressions keeps the dialects it
 * had before (Calcite's Postgres dialect for DuckDB, Calcite's auto-detection otherwise) and its
 * SQL pushes down unchanged.
 */
public final class OssieSqlDialects {

    /** Calcite's Postgres type system with 38-digit DECIMALs. */
    private static final RelDataTypeSystem POSTGRES_TYPES =
            OssieTypeSystem.wideDecimals(PostgresqlSqlDialect.POSTGRESQL_TYPE_SYSTEM);

    /** DuckDB: Postgres syntax (no CHARACTER SET on casts), NULLs last in both directions. */
    public static final SqlDialect DUCKDB = new PostgresqlSqlDialect(PostgresqlSqlDialect.DEFAULT_CONTEXT
            .withNullCollation(NullCollation.LAST)
            .withDataTypeSystem(POSTGRES_TYPES));

    /** H2 with its default DEFAULT_NULL_ORDERING=LOW. */
    public static final SqlDialect H2 = new H2SqlDialect(H2SqlDialect.DEFAULT_CONTEXT
            .withNullCollation(NullCollation.LOW)
            .withDataTypeSystem(OssieTypeSystem.INSTANCE));

    private OssieSqlDialects() {}

    /**
     * Dialect factory for a warehouse JDBC URL (engine detected by {@link TargetEngine#fromJdbcUrl}).
     *
     * @param isPortableModel true when the model declares portable expressions, so Ossie's default
     *     NULL placement and wide DECIMAL casts must survive pushdown; false keeps the legacy
     *     dialects
     */
    public static SqlDialectFactory forJdbcUrl(String jdbcUrl, boolean isPortableModel) {
        TargetEngine engine = TargetEngine.fromJdbcUrl(jdbcUrl);
        if (!isPortableModel) {
            return engine == TargetEngine.DUCKDB
                    ? metaData -> PostgresqlSqlDialect.DEFAULT
                    : SqlDialectFactoryImpl.INSTANCE;
        }
        return switch (engine) {
            case DUCKDB -> metaData -> DUCKDB;
            case H2 -> metaData -> H2;
            case POSTGRES -> OssieSqlDialects::postgres;
            case MYSQL, OTHER -> SqlDialectFactoryImpl.INSTANCE;
        };
    }

    /** What Calcite's auto-detection builds for Postgres, with 38-digit DECIMAL casts. */
    public static SqlDialect postgres(DatabaseMetaData metaData) {
        return new PostgresqlSqlDialect(SqlDialects.createContext(metaData).withDataTypeSystem(POSTGRES_TYPES));
    }
}
