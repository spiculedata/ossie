/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import org.junit.jupiter.api.Test;

/**
 * The shelf translator rewrites only portable (OSSIE_SQL_2026) metric expressions; legacy ANSI_SQL
 * dialect expressions pass through verbatim, exactly as before.
 */
class TranslatorSeamTest {

    private static final String YAML =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: m
              datasets:
              - name: orders
                source: ORDERS
                fields:
                - name: region
                  expression: {dialects: [{dialect: ANSI_SQL, expression: REGION}]}
              metrics:
              - name: portable_avg
                expression:
                  dialects:
                  - {dialect: OSSIE_SQL_2026, expression: 'ROUND(SUM(amount) / COUNT(*), 2)'}
              - name: legacy_avg
                expression:
                  dialects:
                  - {dialect: ANSI_SQL, expression: 'ROUND(SUM(amount) / COUNT(*), 2)'}
            """;

    private static String compile(String jdbcUrl, String metric) throws Exception {
        try (OssieEngine engine =
                OssieEngine.builder().semanticModelYaml(YAML).jdbcUrl(jdbcUrl).build()) {
            return engine.compile(OssieQuery.builder()
                    .factDataset("orders")
                    .rows("orders", "region")
                    .values(metric)
                    .build());
        }
    }

    @Test
    void portableMetricIsRewrittenForTheTargetEngine() throws Exception {
        String sql = compile("jdbc:postgresql://localhost/none", "portable_avg");
        // '/' becomes true division; ROUND stays, as the Postgres pushdown dialect writes a ROUND
        // of a DOUBLE half away from zero itself (and a DECIMAL's ROUND already is)
        assertTrue(sql.contains("* 1.0"), sql);
        assertTrue(sql.contains("ROUND("), sql);
    }

    @Test
    void legacyAnsiMetricIsPassedThroughVerbatim() throws Exception {
        String sql = compile("jdbc:postgresql://localhost/none", "legacy_avg");
        assertEquals(
                "SELECT \"orders\".\"REGION\" AS \"orders.region\", ROUND(SUM(amount) / COUNT(*), 2) AS \"legacy_avg\""
                        + " FROM \"orders\" GROUP BY \"orders\".\"REGION\"",
                sql);
    }
}
