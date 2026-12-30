/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.temporal;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;
import org.apache.calcite.adapter.java.ReflectiveSchema;
import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.schema.impl.ViewTable;

/**
 * Plain Calcite, with no warehouse and no Ossie, over in-memory copies of {@code ts_text} and
 * {@code ts_micros}: the answers Ossie must give. Its tables have the types Ossie gives the
 * warehouse's columns: {@code ts_micros.ts} is {@code TIMESTAMP(3)} and the {@code tm} columns
 * {@code TIME(3)}, holding the warehouse values truncated to milliseconds; the {@code ts_text}
 * columns are text. Each is a view that casts text of at most three fractional digits, so the
 * values do not depend on the JVM's time zone.
 */
final class CalciteOracle implements AutoCloseable {

    /** A row of {@code ts_text}. */
    public static final class TextRow {
        public final int id;
        public final String s;
        public final String st;
        public final String sd;
        public final String tm;

        TextRow(int id, String s, String st, String sd, String tm) {
            this.id = id;
            this.s = s;
            this.st = st;
            this.sd = sd;
            this.tm = tm;
        }
    }

    /** A row of {@code ts_micros}. */
    public static final class MicrosRow {
        public final int id;
        public final String ts;
        public final String tm;

        MicrosRow(int id, String ts, String tm) {
            this.id = id;
            this.ts = ts;
            this.tm = tm;
        }
    }

    /** The raw tables, read by {@link ReflectiveSchema}. */
    public static final class Raw {
        public final TextRow[] rawText;
        public final MicrosRow[] rawMicros;

        Raw(TextRow[] rawText, MicrosRow[] rawMicros) {
            this.rawText = rawText;
            this.rawMicros = rawMicros;
        }
    }

    private final Connection connection;

    /**
     * @param timestamps {@code ts_text.s}, row id = index + 1
     * @param times {@code ts_text.st}; {@code ts_text.tm} holds the same times
     * @param dates {@code ts_text.sd}
     * @param micros {@code ts_micros} rows {@code {ts, tm}} as the warehouse stores them
     */
    CalciteOracle(List<String> timestamps, List<String> times, List<String> dates, List<String[]> micros)
            throws SQLException {
        TextRow[] text = new TextRow[timestamps.size()];
        for (int i = 0; i < text.length; i++) {
            text[i] = new TextRow(i + 1, timestamps.get(i), times.get(i), dates.get(i), milliseconds(times.get(i)));
        }
        MicrosRow[] rows = new MicrosRow[micros.size()];
        for (int i = 0; i < rows.length; i++) {
            rows[i] = new MicrosRow(i + 1, milliseconds(micros.get(i)[0]), milliseconds(micros.get(i)[1]));
        }
        Properties info = new Properties();
        info.setProperty("caseSensitive", "true");
        connection = DriverManager.getConnection("jdbc:calcite:", info);
        CalciteConnection calcite = connection.unwrap(CalciteConnection.class);
        SchemaPlus schema = calcite.getRootSchema().add("o", new ReflectiveSchema(new Raw(text, rows)));
        view(
                schema,
                "ts_text",
                "SELECT \"id\", \"s\", \"st\", \"sd\", CAST(\"tm\" AS TIME(3)) AS \"tm\" FROM \"rawText\"");
        view(
                schema,
                "ts_micros",
                "SELECT \"id\", CAST(\"ts\" AS TIMESTAMP(3)) AS \"ts\", CAST(\"tm\" AS TIME(3)) AS \"tm\""
                        + " FROM \"rawMicros\"");
        calcite.setSchema("o");
    }

    private static void view(SchemaPlus schema, String name, String sql) {
        schema.add(name, ViewTable.viewMacro(schema, sql, List.of("o"), List.of("o", name), false));
    }

    /** {@code text} with its fraction cut to three digits, as Ossie reads the warehouse's value. */
    private static String milliseconds(String text) {
        return text.replaceAll("(\\.\\d{3})\\d+$", "$1");
    }

    /** A connection to plain Calcite whose default schema holds the tables. */
    Connection connection() {
        return connection;
    }

    @Override
    public void close() throws SQLException {
        connection.close();
    }
}
