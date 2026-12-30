/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieSql2026Rewriter;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import bi.saiku.ossie.sql.internal.OssieSqlDialects;
import bi.saiku.ossie.sql.internal.PortableExpressions;
import java.sql.DatabaseMetaData;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlDialectFactoryImpl;
import org.apache.calcite.sql.dialect.H2SqlDialect;
import org.apache.calcite.sql.dialect.SnowflakeSqlDialect;
import org.apache.calcite.sql.type.SqlTypeName;
import org.junit.jupiter.api.Test;

/**
 * Which expressions get OSSIE_SQL_2026 semantics, and how far those semantics reach, depends on the
 * document version: every {@code 0.3.0.dev0} expression is portable and gets the Ossie dialects and
 * type system; in a {@code 0.2.0.dev0} document only an {@code OSSIE_SQL_2026} entry is portable
 * (expression rewrites only); a {@code 0.1.x} document is opaque and runs exactly as before.
 */
class DocumentVersionScopeTest {

    private static final String LEGACY_MODEL =
            """
            version: %s
            semantic_model:
            - name: m
              datasets:
              - name: orders
                source: ORDERS
                fields:
                - name: region
                  expression: {dialects: [{dialect: ANSI_SQL, expression: REGION}]}
                - name: status_upper
                  expression: {dialects: [{dialect: OSSIE_SQL_2026, expression: UPPER(STATUS)}]}
              - name: returns
                source: RETURNS
                fields:
                - name: status
                  expression: {dialects: [{dialect: ANSI_SQL, expression: STATUS}]}
              relationships:
              - {name: r, from: returns, to: orders, from_columns: [ORDER_ID], to_columns: [ID]}
              metrics:
              - name: avg_amount
                expression:
                  dialects:
                  - {dialect: OSSIE_SQL_2026, expression: 'SUM(amount) / COUNT(*)'}
                  - {dialect: ANSI_SQL, expression: 'SUM(amount) / COUNT(*)'}
              - name: portable_avg
                expression: {dialects: [{dialect: OSSIE_SQL_2026, expression: 'SUM(amount) / COUNT(*)'}]}
            """;

    private static String compile(String version, OssieQuery query) throws Exception {
        try (OssieEngine engine = OssieEngine.builder()
                .semanticModelYaml(LEGACY_MODEL.formatted(version))
                .jdbcUrl("jdbc:postgresql://localhost/none")
                .build()) {
            return engine.compile(query);
        }
    }

    private static OssieQuery avgByRegion() {
        return OssieQuery.builder()
                .factDataset("orders")
                .rows("orders", "region")
                .values("avg_amount")
                .build();
    }

    // ---- (b) which entries are portable ------------------------------------------------------

    @Test
    void ossieSql2026EntryOfA01DocumentIsOpaqueAndAnsiRunsVerbatim() throws Exception {
        String sql = compile("0.1.1", avgByRegion());
        assertTrue(sql.contains("SUM(amount) / COUNT(*) AS \"avg_amount\""), sql);
        assertFalse(sql.contains("1.0"), sql);
    }

    @Test
    void ossieSql2026OnlyExpressionOf02Dev0DocumentIsPortable() throws Exception {
        String sql = compile(
                "0.2.0.dev0",
                OssieQuery.builder()
                        .factDataset("orders")
                        .values("portable_avg")
                        .build());
        assertTrue(sql.contains("* 1.0"), sql);
    }

    @Test
    void ansiEntryOf02Dev0DocumentWinsOverItsOssieSql2026Entry() throws Exception {
        String sql = compile("0.2.0.dev0", avgByRegion());
        assertTrue(sql.contains("SUM(amount) / COUNT(*) AS \"avg_amount\""), sql);
        assertFalse(sql.contains("1.0"), sql);
    }

    // ---- (c) dialects and type system scoped by version --------------------------------------

    @Test
    void ossieDialectsAndTypeSystemApplyTo03Dev0DocumentsOnly() throws Exception {
        assertTrue(PortableExpressions.usesOssieSemantics("0.3.0.dev0"));
        assertFalse(PortableExpressions.usesOssieSemantics("0.2.0.dev0"));
        assertFalse(PortableExpressions.usesOssieSemantics("0.1.0"));
        assertFalse(PortableExpressions.usesOssieSemantics(null));
        assertSame(
                OssieSqlDialects.H2,
                OssieSqlDialects.forJdbcUrl("jdbc:h2:mem:x", "0.3.0.dev0").create(null));
        for (String legacy : new String[] {"0.2.0.dev0", "0.1.0"}) {
            DatabaseMetaData h2 = PostgresMetaData.forProduct("H2");
            SqlDialect stock = SqlDialectFactoryImpl.INSTANCE.create(h2);
            SqlDialect dialect =
                    OssieSqlDialects.forJdbcUrl("jdbc:h2:mem:x", legacy).create(h2);
            assertTrue(dialect instanceof H2SqlDialect, legacy);
            assertEquals(stock.getNullCollation(), dialect.getNullCollation(), legacy);
            // DECIMAL casts allow 38 digits, as the legacy connection's type system does
            assertEquals(38, dialect.getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL), legacy);
        }
    }

    // ---- (d) unrecognised engines keep 38-digit DECIMAL casts --------------------------------

    private static SqlDialect snowflake() throws Exception {
        return OssieSqlDialects.forJdbcUrl("jdbc:snowflake://acct", "0.3.0.dev0")
                .create(PostgresMetaData.forProduct("Snowflake"));
    }

    @Test
    void unrecognisedEngineDialectKeepsItsSyntaxButAllowsWideDecimals() throws Exception {
        SqlDialect dialect = snowflake();
        assertTrue(dialect instanceof SnowflakeSqlDialect, dialect.getClass().getName());
        assertEquals(38, dialect.getTypeSystem().getMaxNumericPrecision());
    }

    @Test
    void roundedDivisionOnUnrecognisedEngineDoesNotCastToDecimal19() throws Exception {
        String rewritten = OssieSql2026Rewriter.rewrite("ROUND(A / B, 2)", TargetEngine.OTHER);
        String sql = PushdownSql.select(rewritten, snowflake());
        assertFalse(sql.contains("DECIMAL(19"), sql);
        String bigint = PushdownSql.select(OssieSql2026Rewriter.rewrite("BI / B", TargetEngine.OTHER), snowflake());
        assertFalse(bigint.contains("DECIMAL(19"), bigint);
    }

    // ---- (e) legacy portable field expressions are qualified ---------------------------------

    @Test
    void legacyPortableFieldExpressionQualifiesItsColumns() throws Exception {
        String sql = compile(
                "0.2.0.dev0",
                OssieQuery.builder()
                        .factDataset("orders")
                        .rows("orders", "status_upper")
                        .rows("returns", "status")
                        .build());
        assertTrue(sql.contains("UPPER(\"orders\".\"STATUS\")"), sql);
    }
}
