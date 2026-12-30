/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.sql.OssieEngine;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * The three ways raw SQL reaches a warehouse through Ossie: {@link OssieEngine#executeSql}, {@link
 * OssieEngine#openConnection} and a {@code jdbc:calcite:model=} URL built by {@code
 * OssieSchemaFactory}. Each path returns the rows as lists of the driver's objects.
 */
final class RoundTripPaths {

    /** A query run on one path, by name. */
    interface Run {
        List<List<Object>> rows(String sql) throws Exception;
    }

    private final String jdbcUrl;
    private final String user;
    private final String password;
    private final Path modelDir;

    RoundTripPaths(String jdbcUrl, String user, String password, Path modelDir) {
        this.jdbcUrl = jdbcUrl;
        this.user = user;
        this.password = password;
        this.modelDir = modelDir;
    }

    /** Calls {@code check} with each path's name and runner for {@code doc}. */
    void forEachPath(String doc, PathCheck check) throws Exception {
        try (OssieEngine engine = engine(doc)) {
            check.accept("executeSql", sql -> {
                List<List<Object>> rows = new ArrayList<>();
                engine.executeSql(sql).getRecords().forEach(r -> rows.add(new ArrayList<>(r.values())));
                return rows;
            });
            try (Connection c = engine.openConnection()) {
                check.accept("openConnection", sql -> rows(c, sql));
            }
        }
        try (Connection c = DriverManager.getConnection(factoryUrl(doc))) {
            check.accept("OssieSchemaFactory", sql -> rows(c, sql));
        }
    }

    /** A check run once per path. */
    interface PathCheck {
        void accept(String path, Run run) throws Exception;
    }

    private OssieEngine engine(String doc) throws Exception {
        return OssieEngine.builder()
                .semanticModelYaml(doc)
                .jdbcUrl(jdbcUrl)
                .credentials(user, password)
                .build();
    }

    private String factoryUrl(String doc) throws Exception {
        Path yaml = Files.writeString(Files.createTempFile(modelDir, "rt-", ".yaml"), doc);
        String credentials = user == null ? "" : ",\"jdbcUser\":\"" + user + "\",\"jdbcPassword\":\"" + password + "\"";
        String model = "{\"version\":\"1.0\",\"defaultSchema\":\"M\",\"schemas\":[{\"name\":\"M\","
                + "\"type\":\"custom\",\"factory\":\"bi.saiku.ossie.sql.internal.OssieSchemaFactory\","
                + "\"operand\":{\"ossieYaml\":\"" + yaml + "\",\"jdbcUrl\":\"" + jdbcUrl + "\"" + credentials
                + "}}]}";
        Path json = Files.writeString(Files.createTempFile(modelDir, "rt-", ".json"), model);
        // 0.3 documents need the Ossie type system on the connection, as OssieEngine sets it
        String typeSystem =
                "0.3.0.dev0".equals(new OssieYamlReader().readString(doc).getVersion())
                        ? ";typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE"
                        : "";
        return "jdbc:calcite:model=" + json + ";caseSensitive=false" + typeSystem;
    }

    private static List<List<Object>> rows(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement();
                ResultSet rs = st.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            List<List<Object>> rows = new ArrayList<>();
            while (rs.next()) {
                List<Object> row = new ArrayList<>();
                for (int k = 1; k <= n; k++) row.add(rs.getObject(k));
                rows.add(row);
            }
            return rows;
        }
    }
}
