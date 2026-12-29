/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Every reader of a model expression (shelf queries, metric views reached through raw SQL, field
 * references) prefers an {@code OSSIE_SQL_2026} entry, rewritten for the engine, and falls back to
 * a legacy {@code ANSI_SQL} entry passed through verbatim.
 *
 * <p>H2 truncates integer division, so {@code SUM(qty) / COUNT(*)} over 1, 2, 3, 4 is {@code 2.5}
 * with Ossie semantics and {@code 2} as legacy ANSI SQL.
 */
class PortableExpressionReadersTest {

    private static final String YAML =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: m
              datasets:
              - name: items
                source: ITEMS
                fields:
                - name: region
                  expression: {dialects: [{dialect: OSSIE_SQL_2026, expression: region}]}
                - name: half_qty
                  expression: {dialects: [{dialect: OSSIE_SQL_2026, expression: 'qty / 2'}]}
              metrics:
              - name: avg_qty
                expression:
                  dialects:
                  - {dialect: OSSIE_SQL_2026, expression: 'SUM(qty) / COUNT(*)'}
                  - {dialect: ANSI_SQL, expression: 'SUM(qty) / COUNT(*)'}
              - name: portable_only
                expression: {dialects: [{dialect: OSSIE_SQL_2026, expression: 'SUM(qty) / 4'}]}
              - name: legacy_avg
                expression: {dialects: [{dialect: ANSI_SQL, expression: 'SUM(qty) / COUNT(*)'}]}
            """;

    private static Path dir;
    private static OssieEngine engine;

    @BeforeAll
    static void setUp() throws Exception {
        dir = Files.createTempDirectory("ossie-portable-readers-");
        String url = "jdbc:h2:file:" + dir.resolve("wh").toAbsolutePath() + ";DB_CLOSE_DELAY=-1";
        try (Connection c = DriverManager.getConnection(url, "sa", "");
                Statement s = c.createStatement()) {
            s.execute("CREATE TABLE ITEMS (ID INT PRIMARY KEY, REGION VARCHAR(8), QTY INT)");
            s.execute("INSERT INTO ITEMS VALUES (1, 'N', 1), (2, 'N', 2), (3, 'S', 3), (4, 'S', 4)");
        }
        engine = OssieEngine.builder()
                .semanticModelYaml(YAML)
                .jdbcUrl(url)
                .credentials("sa", "")
                .build();
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (engine != null) engine.close();
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> p.toFile().delete());
        }
    }

    private static BigDecimal number(Object v) {
        return new BigDecimal(v.toString()).stripTrailingZeros();
    }

    private static Object single(String sql) throws Exception {
        var rows = engine.executeSql(sql).getRecords();
        assertEquals(1, rows.size(), rows.toString());
        return rows.get(0).values().iterator().next();
    }

    @Test
    void shelfQueryUsesThePortableMetric() throws Exception {
        var rows = engine.execute(OssieQuery.builder()
                        .factDataset("items")
                        .values("avg_qty")
                        .build())
                .getRecords();
        assertEquals(new BigDecimal("2.5"), number(rows.get(0).get("avg_qty")));
    }

    @Test
    void metricViewUsesThePortableMetric() throws Exception {
        assertEquals(new BigDecimal("2.5"), number(single("SELECT * FROM \"avg_qty\"")));
    }

    @Test
    void portableOnlyMetricGetsAView() throws Exception {
        assertEquals(new BigDecimal("2.5"), number(single("SELECT * FROM \"portable_only\"")));
    }

    @Test
    void legacyMetricViewKeepsAnsiSemantics() throws Exception {
        assertEquals(new BigDecimal("2"), number(single("SELECT * FROM \"legacy_avg\"")));
    }

    @Test
    void portableFieldExpressionsAreRewritten() throws Exception {
        var rows = engine.execute(OssieQuery.builder()
                        .factDataset("items")
                        .rows("items", "region")
                        .rows("items", "half_qty")
                        .sortByField("items", "half_qty", "ASC")
                        .build())
                .getRecords();
        List<BigDecimal> halves = new ArrayList<>();
        for (Map<String, Object> r : rows) halves.add(number(r.get("items.half_qty")));
        assertEquals(
                List.of(new BigDecimal("0.5"), BigDecimal.ONE, new BigDecimal("1.5"), new BigDecimal("2")), halves);
        assertEquals("N", rows.get(0).get("items.region"));
    }
}
