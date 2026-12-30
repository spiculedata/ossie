/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;

/** {@link ParameterFitContract} on an embedded H2 database. */
class H2ParameterFitTest extends ParameterFitContract {

    @TempDir
    static Path dir;

    @Override
    protected String jdbcUrl() {
        return "jdbc:h2:" + dir.resolve("params").toAbsolutePath();
    }

    /** A plain Calcite connection in the same JVM is not checked: Calcite's own reading is kept. */
    @org.junit.jupiter.api.Test
    void otherCalciteConnectionsAreUnchecked() throws Exception {
        try (bi.saiku.ossie.sql.OssieEngine engine = bi.saiku.ossie.sql.OssieEngine.builder()
                        .semanticModelYaml("version: 0.3.0.dev0\nname: X\ndatasets:\n- name: pf\n  source: pf\n"
                                + "  primary_key: [id]\n  fields:\n  - {name: id, expression: {sql: \"id\"}}\n")
                        .jdbcUrl(jdbcUrl())
                        .build();
                java.sql.Connection plain = java.sql.DriverManager.getConnection("jdbc:calcite:lex=JAVA");
                java.sql.PreparedStatement ps = plain.prepareStatement("SELECT 1 + ? FROM (VALUES (1)) AS t (x)")) {
            ps.setObject(1, new java.math.BigDecimal("1.5"));
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                org.junit.jupiter.api.Assertions.assertTrue(rs.next());
                org.junit.jupiter.api.Assertions.assertNotNull(rs.getObject(1));
            }
        }
    }
}
