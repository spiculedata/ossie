/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.filters.LiveDatabase;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link NumericPushdownContract} on a live MariaDb server; skipped unless {@code ossie.test.mariadb.url}
 * (or {@code OSSIE_TEST_MARIADB_URL}) is set.
 */
class MariaDbNumericPushdownTest extends NumericPushdownContract {

    private final LiveDatabase db = LiveDatabase.require("mariadb");

    @Override
    protected String jdbcUrl() {
        return db.url();
    }

    @Override
    protected String user() {
        return db.user();
    }

    @Override
    protected String password() {
        return db.password();
    }

    @Override
    protected boolean roundsCompoundExactlyTo(int places) {
        return places <= 12;
    }

    /**
     * ROUND of a DOUBLE expression that is not a column or a literal is written with its operand
     * once, through DECIMAL(65, 30): where that cannot be exact (a result of about 8.3e34 or more,
     * or more than 12 places) it fails with an error instead of clamping.
     */
    @Test
    void roundOfACompoundDoubleFailsLoudlyWhereItCannotBeExact() throws Exception {
        try (OssieEngine engine = OssieEngine.builder()
                .semanticModelYaml(
                        """
                        version: 0.3.0.dev0
                        name: Numeric
                        datasets:
                        - name: np
                          source: np
                          primary_key: [id]
                          fields:
                          - {name: id, expression: {sql: "id"}}
                        """)
                .jdbcUrl(jdbcUrl())
                .credentials(user(), password())
                .build()) {
            String huge = "SELECT ROUND(\"d2\" * 2, 2) FROM \"np\" WHERE \"id\" = 2";
            Exception e =
                    assertThrows(Exception.class, () -> engine.executeSql(huge).getRecords(), huge);
            assertTrue(messages(e).contains("out of range"), messages(e));
            for (String round : List.of("ROUND(\"d2\" * 2, 13)", "ROUND(\"d2\" * 2, \"id\" + 10)")) {
                String sql = "SELECT " + round + " FROM \"np\" WHERE \"id\" = 3";
                Exception tooMany = assertThrows(
                        Exception.class, () -> engine.executeSql(sql).getRecords(), sql);
                assertTrue(
                        messages(tooMany).contains("ROUND of a DOUBLE to more than 12 decimal places"),
                        messages(tooMany));
            }
            Object rounded = engine.executeSql("SELECT ROUND(\"d2\" * 2, \"id\") FROM \"np\" WHERE \"id\" = 3")
                    .getRecords()
                    .get(0)
                    .values()
                    .iterator()
                    .next();
            assertEquals(-0.25, ((Number) rounded).doubleValue());
        }
    }

    private static String messages(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (; t != null; t = t.getCause()) all.append(t.getMessage()).append('\n');
        return all.toString();
    }
}
