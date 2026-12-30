/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.sql.OssieEngine;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** {@link WideDecimalContract} on H2. */
class H2WideDecimalTest extends WideDecimalContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("wide").toAbsolutePath();
    }

    private static final BigDecimal HUGE = new BigDecimal("123456789012345678901234567890123456789012345");

    /**
     * H2's NUMERIC without a precision is reported as {@code NUMERIC(100000, 0)} but keeps any
     * scale: such a column is not typed as {@code DECIMAL(38, 0)}, which would round {@code 1.5} in
     * {@code COALESCE(n, 0)} and could not hold the value; each query is exact or fails clearly.
     */
    @ParameterizedTest
    @ValueSource(strings = {"0.3.0.dev0", "0.2.0.dev0"})
    void numericWiderThanTheConnectionIsExactOrFails(String version) throws Exception {
        execute(
                "DROP TABLE IF EXISTS hn",
                "CREATE TABLE hn (id INT, n NUMERIC)",
                "INSERT INTO hn VALUES (1, 1.5)",
                "INSERT INTO hn VALUES (2, " + HUGE + ")");
        String doc = version.equals("0.3.0.dev0")
                ? "version: 0.3.0.dev0\nname: H\ndatasets:\n- name: hn\n  source: hn\n  primary_key: [id]\n"
                        + "  fields:\n  - {name: id, expression: {sql: \"id\"}}\n"
                : "version: 0.2.0.dev0\nsemantic_model:\n- name: H\n  datasets:\n  - name: hn\n    source: hn\n"
                        + "    primary_key: [id]\n    fields:\n    - name: id\n"
                        + "      expression: {dialects: [{dialect: ANSI_SQL, expression: id}]}\n";
        Map<String, BigDecimal> queries = Map.of(
                "SELECT COALESCE(\"n\", 0) FROM \"hn\" WHERE \"id\" = 1",
                new BigDecimal("1.5"),
                "SELECT \"n\" FROM \"hn\" WHERE \"id\" = 2",
                HUGE,
                "SELECT SUM(\"n\") FROM \"hn\"",
                HUGE.add(new BigDecimal("1.5")),
                "SELECT COUNT(*) FROM \"hn\" WHERE \"n\" = 1.5",
                BigDecimal.ONE);
        try (OssieEngine engine = engine(doc)) {
            for (Map.Entry<String, BigDecimal> q : queries.entrySet()) {
                Object value;
                try {
                    value = engine.executeSql(q.getKey())
                            .getRecords()
                            .get(0)
                            .values()
                            .iterator()
                            .next();
                } catch (Exception e) {
                    String message = rootMessage(e);
                    assertTrue(message.contains("cannot type exactly"), q.getKey() + ": " + message);
                    continue;
                }
                BigDecimal actual = new BigDecimal(String.valueOf(value));
                assertTrue(q.getValue().compareTo(actual) == 0, version + " " + q.getKey() + " = " + value);
            }
        }
    }
}
