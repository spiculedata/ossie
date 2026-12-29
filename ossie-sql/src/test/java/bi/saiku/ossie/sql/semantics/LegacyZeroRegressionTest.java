/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * A {@code 0.2.0.dev0} expression that has an {@code ANSI_SQL} entry runs that entry verbatim,
 * exactly as before OSSIE_SQL_2026 support, even when it also has an {@code OSSIE_SQL_2026} entry:
 * legacy documents keep the 19-digit type system, so rewriting it could break a model that worked.
 * Only an expression with no ANSI_SQL entry (which did not run at all before) is rewritten.
 */
class LegacyZeroRegressionTest {

    private static final String YAML =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: m
              datasets:
              - name: big
                source: BIG
                fields:
                - name: id
                  expression: {dialects: [{dialect: ANSI_SQL, expression: ID}]}
              metrics:
              - name: third_of_max
                expression:
                  dialects:
                  - {dialect: OSSIE_SQL_2026, expression: 'MAX(BIGC) / 3'}
                  - {dialect: ANSI_SQL, expression: 'MAX(BIGC) / 3'}
              - name: weekday
                expression:
                  dialects:
                  - {dialect: OSSIE_SQL_2026, expression: "MAX(DATE_PART('dayofweek', D))"}
                  - {dialect: ANSI_SQL, expression: "MAX(DATE_PART('dayofweek', D))"}
              - name: portable_ratio
                expression: {dialects: [{dialect: OSSIE_SQL_2026, expression: 'SUM(ID) / 4'}]}
            """;

    private static Path dir;
    private static String url;

    @BeforeAll
    static void setUp() throws Exception {
        dir = Files.createTempDirectory("ossie-legacy-zero-regression-");
        url = "jdbc:h2:file:" + dir.resolve("wh").toAbsolutePath() + ";DB_CLOSE_DELAY=-1";
        try (Connection c = DriverManager.getConnection(url, "sa", "");
                Statement s = c.createStatement()) {
            s.execute("CREATE TABLE BIG (ID INT PRIMARY KEY, BIGC BIGINT, D DATE)");
            s.execute("INSERT INTO BIG VALUES (1, 2000000000000000000, DATE '2026-01-05')");
        }
    }

    @AfterAll
    static void tearDown() throws Exception {
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> p.toFile().delete());
        }
    }

    private static OssieEngine engine(String jdbcUrl) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(YAML)
                .jdbcUrl(jdbcUrl)
                .credentials("sa", "")
                .build();
    }

    private static OssieQuery metric(String name) {
        return OssieQuery.builder().factDataset("big").values(name).build();
    }

    @Test
    void wideBigintDivisionWithAnAnsiEntryRunsAsOnMain() throws Exception {
        try (OssieEngine engine = engine(url)) {
            var r = engine.execute(metric("third_of_max"));
            Object v = r.getRecords().get(0).get("third_of_max");
            assertEquals(0, new BigDecimal("666666666666666666").compareTo(new BigDecimal(v.toString())), "" + v);
            assertTrue(r.getGeneratedSql().contains("MAX(BIGC) / 3 AS"), r.getGeneratedSql());
        }
    }

    @Test
    void dayOfWeekWithAnAnsiEntryCompilesOnAnUnrecognisedEngineAsOnMain() throws Exception {
        try (OssieEngine engine = engine("jdbc:snowflake://acct")) {
            String sql = engine.compile(metric("weekday"));
            assertTrue(sql.contains("MAX(DATE_PART('dayofweek', D)) AS \"weekday\""), sql);
        }
    }

    @Test
    void portableOnlyExpressionIsStillRewritten() throws Exception {
        try (OssieEngine engine = engine(url)) {
            var r = engine.execute(metric("portable_ratio"));
            assertTrue(r.getGeneratedSql().contains("* 1.0"), r.getGeneratedSql());
            Object v = r.getRecords().get(0).get("portable_ratio");
            assertEquals(0, new BigDecimal("0.25").compareTo(new BigDecimal(v.toString())), "" + v);
        }
    }
}
