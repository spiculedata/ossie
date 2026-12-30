/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.internal.OssieTypeSystem;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Comparator;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.sql.type.SqlTypeFactoryImpl;
import org.apache.calcite.sql.type.SqlTypeName;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * {@code AVG} is the arithmetic mean whatever the argument type: an average of integers or of
 * DECIMALs keeps its fractional part (at least six decimal places) instead of being cast back to
 * the argument type. Runs on H2 through the engine's Calcite connection ({@code 0.3.0.dev0}).
 */
class AverageResultTypeTest {

    private static final String MODEL =
            """
            version: 0.3.0.dev0
            name: Avg
            datasets:
            - name: m
              source: MEASURES
              primary_key: [id]
              fields:
              - {name: id, expression: {sql: ID}}
              - {name: qty, expression: {sql: QTY}}
              - {name: big, expression: {sql: BIG}}
              - {name: amount, expression: {sql: AMOUNT}}
              - {name: ratio, expression: {sql: RATIO}}
              - {name: huge, expression: {sql: "CAST(HUGE AS DECIMAL(38, 0))"}}
              - {name: spread, expression: {sql: SPREAD}}
              metrics:
              - {name: avg_qty, expression: {sql: AVG(qty)}}
              - {name: avg_big, expression: {sql: AVG(big)}}
              - {name: avg_amount, expression: {sql: AVG(amount)}}
              - {name: avg_ratio, expression: {sql: AVG(ratio)}}
              - {name: avg_huge, expression: {sql: AVG(huge)}}
              - {name: stddev_spread, expression: {sql: STDDEV_POP(spread)}}
              - {name: var_spread, expression: {sql: VAR_POP(spread)}}
              - {name: var_samp_spread, expression: {sql: VAR_SAMP(spread)}}
              - {name: stddev_samp_spread, expression: {sql: STDDEV_SAMP(spread)}}
            metrics:
            - {name: total_amount, expression: {sql: SUM(m.amount)}}
            - {name: mean_qty, expression: {sql: AVG(m.qty)}}
            """;

    private static Path dir;
    private static String jdbcUrl;

    @BeforeAll
    static void seed() throws Exception {
        dir = Files.createTempDirectory("ossie-avg-");
        jdbcUrl = "jdbc:h2:" + dir.resolve("avg").toAbsolutePath() + ";AUTO_SERVER=TRUE";
        try (Connection c = DriverManager.getConnection(jdbcUrl, "sa", "");
                Statement st = c.createStatement()) {
            st.execute("CREATE TABLE MEASURES (ID INT PRIMARY KEY, QTY INT, BIG BIGINT, AMOUNT DECIMAL(10, 2),"
                    + " RATIO DOUBLE, HUGE DECIMAL(38, 0), SPREAD INT)");
            st.execute("INSERT INTO MEASURES VALUES"
                    + " (1, 1, 9000000000000000000, 100.00, 1.0, 300000000000000000000000000000000, 1),"
                    + " (2, 2, 9000000000000000001, 50.00, 2.0, 300000000000000000000000000000000, 2),"
                    + " (3, 5, NULL, 0.50, NULL, 300000000000000000000000000000003, 2),"
                    + " (4, NULL, NULL, NULL, NULL, NULL, 2)");
        }
    }

    @AfterAll
    static void cleanUp() throws IOException {
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(java.io.File::delete);
        }
    }

    private static Object metric(String metric, String aggregationOverride) throws Exception {
        try (OssieEngine engine = OssieEngine.builder()
                .semanticModelYaml(MODEL)
                .jdbcUrl(jdbcUrl)
                .credentials("sa", "")
                .build()) {
            OssieQuery.Builder q = OssieQuery.builder().factDataset("m");
            q = aggregationOverride == null ? q.values(metric) : q.values(metric, aggregationOverride);
            return engine.execute(q.build())
                    .getRecords()
                    .get(0)
                    .values()
                    .iterator()
                    .next();
        }
    }

    private static void assertMean(String expected, Object actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(new BigDecimal(actual.toString())), "" + actual);
    }

    @Test
    void averageOfIntegersKeepsItsFraction() throws Exception {
        assertMean("2.666667", metric("m.avg_qty", null));
    }

    @Test
    void modelMetricAverageOfIntegersKeepsItsFraction() throws Exception {
        assertMean("2.666667", metric("mean_qty", null));
    }

    @Test
    void averageOfDecimalsKeepsAtLeastSixDecimalPlaces() throws Exception {
        assertMean("50.166667", metric("m.avg_amount", null));
    }

    @Test
    void averageAggregationOverrideKeepsAtLeastSixDecimalPlaces() throws Exception {
        assertMean("50.166667", metric("total_amount", "AVG"));
    }

    @Test
    void averageOfLargeBigintsNeitherOverflowsNorTruncates() throws Exception {
        assertMean("9000000000000000000.5", metric("m.avg_big", null));
    }

    @Test
    void averageOfDoublesStaysDouble() throws Exception {
        Object v = metric("m.avg_ratio", null);
        assertEquals(Double.class, v.getClass());
        assertEquals(1.5, (Double) v);
    }

    @Test
    void averageOfAFullWidthDecimalKeepsItsPlacesAndFailsWhenItDoesNotFit() {
        // A DECIMAL(38, 0) argument: the scale-6 mean leaves 32 integer digits, too few for the
        // 34-digit sum, so the warehouse's overflow error is raised rather than the fraction lost.
        Exception e = org.junit.jupiter.api.Assertions.assertThrows(Exception.class, () -> metric("m.avg_huge", null));
        org.junit.jupiter.api.Assertions.assertNotNull(e.getMessage());
    }

    @Test
    void standardDeviationAndVarianceOfIntegersKeepTheirFractions() throws Exception {
        // sqrt(0.1875) = 0.4330127..., rounded at its declared type, as a mean is
        assertMean("0.433013", round6(metric("m.stddev_spread", null)));
        assertMean("0.1875", metric("m.var_spread", null));
        assertMean("0.25", metric("m.var_samp_spread", null));
        assertMean("0.5", metric("m.stddev_samp_spread", null));
    }

    private static BigDecimal round6(Object v) {
        return new BigDecimal(v.toString()).setScale(6, java.math.RoundingMode.HALF_UP);
    }

    @Test
    void meanKeepsSixPlacesEvenWhenThatTakesIntegerDigits() {
        assertEquals("DECIMAL(38, 6)", meanType(SqlTypeName.INTEGER, -1, -1));
        assertEquals("DECIMAL(38, 6)", meanType(SqlTypeName.DECIMAL, 10, 2));
        assertEquals("DECIMAL(38, 10)", meanType(SqlTypeName.DECIMAL, 38, 10));
        assertEquals("DECIMAL(38, 6)", meanType(SqlTypeName.DECIMAL, 36, 0));
        assertEquals("DECIMAL(38, 6)", meanType(SqlTypeName.DECIMAL, 38, 0));
        assertEquals("DECIMAL(38, 6)", meanType(SqlTypeName.DECIMAL, 38, 2));
        assertEquals("DOUBLE", meanType(SqlTypeName.DOUBLE, -1, -1));
    }

    private static String meanType(SqlTypeName name, int precision, int scale) {
        RelDataTypeFactory f = new SqlTypeFactoryImpl(OssieTypeSystem.INSTANCE);
        RelDataType arg = precision < 0 ? f.createSqlType(name) : f.createSqlType(name, precision, scale);
        return OssieTypeSystem.INSTANCE
                .deriveAvgAggType(f, arg)
                .getFullTypeString()
                .replace(" NOT NULL", "");
    }
}
