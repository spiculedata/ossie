/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieSql2026Rewriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Test fixture: an H2 warehouse loaded with the SCOTT tables of upstream
 * compliance/query/scott/scott.sql (vendored, see upstream-compliance/README.md), with an
 * {@link OssieEngine} over it. Queries run through the engine's Calcite connection, so every
 * expression is pushed down to H2 through the H2 dialect the engine selects. The model declares a
 * portable (OSSIE_SQL_2026) field, so the engine uses its OSSIE_SQL_2026 dialect and type system. Dataset {@code wide}
 * (table {@code WIDE}) is for tests that create that table with {@link #warehouse}.
 */
final class ScottH2 implements AutoCloseable {

    private static final String MODEL =
            """
            version: 0.2.0.dev0
            semantic_model:
            - name: scott
              datasets:
              - name: emp
                source: EMP
                fields:
                - name: ename
                  expression: {dialects: [{dialect: ANSI_SQL, expression: ENAME}]}
              - name: dept
                source: DEPT
                fields:
                - name: deptno
                  expression: {dialects: [{dialect: OSSIE_SQL_2026, expression: deptno}]}
              - name: wide
                source: WIDE
            """;

    private final Path dir;
    private final String url;
    private final OssieEngine engine;

    ScottH2() throws IOException, SQLException {
        dir = Files.createTempDirectory("ossie-scott-h2-");
        url = "jdbc:h2:file:" + dir.resolve("wh").toAbsolutePath() + ";DB_CLOSE_DELAY=-1";
        warehouse(scottStatements().toArray(new String[0]));
        engine = OssieEngine.builder()
                .semanticModelYaml(MODEL)
                .jdbcUrl(url)
                .credentials("sa", "")
                .build();
    }

    OssieEngine engine() {
        return engine;
    }

    /** Run statements directly on the H2 warehouse (not through the engine), e.g. extra tables. */
    void warehouse(String... statements) throws SQLException {
        try (Connection c = DriverManager.getConnection(url, "sa", "");
                Statement s = c.createStatement()) {
            for (String stmt : statements) s.execute(stmt);
        }
    }

    /**
     * Run {@code SELECT <items> FROM <dataset> <tail>} where each item value is an
     * OSSIE_SQL_2026 expression, rewritten for H2 before it is planned.
     */
    List<Map<String, Object>> select(Map<String, String> items, String dataset, String tail) throws SQLException {
        return select(items, dataset, tail, OssieSql2026Rewriter.TargetEngine.H2);
    }

    /**
     * As {@link #select(Map, String, String)}, but with each expression rewritten for {@code target}
     * — for example the Postgres form, to check on H2 that it computes the Ossie result.
     */
    List<Map<String, Object>> select(
            Map<String, String> items, String dataset, String tail, OssieSql2026Rewriter.TargetEngine target)
            throws SQLException {
        String selectList = items.entrySet().stream()
                .map(e -> OssieSql2026Rewriter.rewrite(e.getValue(), target) + " AS \"" + e.getKey() + "\"")
                .collect(Collectors.joining(", "));
        return engine.executeSql("SELECT " + selectList + " FROM \"" + dataset + "\" " + tail)
                .getRecords();
    }

    private static List<String> scottStatements() throws IOException {
        String text;
        try (InputStream in = ScottH2.class.getResourceAsStream("/upstream-compliance/query/scott/scott.sql")) {
            if (in == null) throw new IOException("scott.sql fixture missing");
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        StringBuilder body = new StringBuilder();
        for (String line : text.split("\n")) {
            if (!line.strip().startsWith("--")) body.append(line).append('\n');
        }
        // The engine resolves datasets in H2's default schema, so load the tables there.
        String unqualified = body.toString().replace("scott.", "");
        List<String> out = new ArrayList<>();
        for (String stmt : unqualified.split(";")) {
            String s = stmt.strip();
            if (s.isEmpty() || s.toUpperCase().contains(" SCHEMA ")) continue;
            out.add(s);
        }
        return out;
    }

    @Override
    public void close() throws IOException {
        engine.close();
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder())
                    .forEach(p -> p.toFile().delete());
        }
    }
}
