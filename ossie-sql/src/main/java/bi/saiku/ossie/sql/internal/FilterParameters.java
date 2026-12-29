/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.internal.OssieShelfSqlTranslator.FilterValueWriter;
import java.sql.Connection;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Prepares a shelf query on a Calcite connection with its filter values passed so that each
 * compares with the type of its column and reaches the warehouse unchanged.
 *
 * <p>The query is first prepared with every filter value as a {@code ?} parameter, and Calcite
 * reports the type it infers for each parameter from the column or expression it is compared
 * with. Values compared with character columns stay bound parameters: Calcite's JDBC adapter
 * passes them on to the warehouse as parameters, so no quoting or escaping is involved and any
 * character (including those outside ISO-8859-1) round-trips.
 *
 * <p>Other values are written into the SQL text instead, because Calcite 1.41 hands the
 * warehouse its internal form of a non-character parameter (a DATE as an int day number, a String
 * as VARCHAR even against a numeric column). A value compared with a numeric column is written as
 * a numeric literal when it is a plain number, and every other value as a string literal that
 * Calcite converts to the column type ({@code '2024-01-31'} against a DATE column). When any value
 * is written this way the query is prepared a second time.
 */
public final class FilterParameters {

    private static final Pattern PLAIN_NUMBER = Pattern.compile("-?\\d+(\\.\\d+)?");

    private static final Set<Integer> CHARACTER_TYPES = Set.of(
            Types.CHAR,
            Types.VARCHAR,
            Types.LONGVARCHAR,
            Types.NCHAR,
            Types.NVARCHAR,
            Types.LONGNVARCHAR,
            Types.CLOB,
            Types.NCLOB);

    private static final Set<Integer> NUMERIC_TYPES = Set.of(
            Types.TINYINT,
            Types.SMALLINT,
            Types.INTEGER,
            Types.BIGINT,
            Types.DECIMAL,
            Types.NUMERIC,
            Types.REAL,
            Types.FLOAT,
            Types.DOUBLE);

    private FilterParameters() {}

    /**
     * Prepare the SQL that {@code translate} produces for a filter value writer, with the filter
     * values bound or written as described on the class. The caller closes the statement.
     */
    public static PreparedStatement prepare(Connection connection, Function<FilterValueWriter, String> translate)
            throws SQLException {
        Collector probe = new Collector();
        String probeSql = translate.apply(probe);
        PreparedStatement statement = connection.prepareStatement(probeSql);
        if (probe.values.isEmpty()) return statement;
        List<ValueKind> kinds;
        try {
            kinds = kinds(statement.getParameterMetaData(), probe.values.size());
            if (kinds.stream().allMatch(k -> k == ValueKind.CHARACTER)) return bind(statement, probe.values);
        } catch (SQLException | RuntimeException e) {
            statement.close();
            throw e;
        }
        statement.close();
        Mixed mixed = new Mixed(probe.values, kinds);
        String sql = translate.apply(mixed);
        mixed.requireAllWritten();
        return bind(connection.prepareStatement(sql), mixed.bound);
    }

    private static List<ValueKind> kinds(ParameterMetaData metaData, int expected) throws SQLException {
        int count = metaData.getParameterCount();
        if (count != expected) {
            throw new IllegalStateException(
                    "Shelf query has " + expected + " filter values but Calcite reports " + count + " parameters");
        }
        List<ValueKind> kinds = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) kinds.add(ValueKind.of(metaData.getParameterType(i)));
        return kinds;
    }

    private static PreparedStatement bind(PreparedStatement statement, List<String> values) throws SQLException {
        try {
            for (int i = 0; i < values.size(); i++) statement.setString(i + 1, values.get(i));
            return statement;
        } catch (SQLException | RuntimeException e) {
            statement.close();
            throw e;
        }
    }

    /** How a filter value is passed, from the type Calcite infers for its parameter. */
    private enum ValueKind {
        CHARACTER,
        NUMERIC,
        OTHER;

        static ValueKind of(int jdbcType) {
            if (CHARACTER_TYPES.contains(jdbcType)) return CHARACTER;
            if (NUMERIC_TYPES.contains(jdbcType)) return NUMERIC;
            return OTHER;
        }

        String inline(String value) {
            if (this == NUMERIC && PLAIN_NUMBER.matcher(value).matches()) return value;
            return OssieShelfSqlTranslator.stringLiteral(value);
        }
    }

    /** Writes every value as a parameter and records it. */
    private static final class Collector implements FilterValueWriter {
        private final List<String> values = new ArrayList<>();

        @Override
        public String write(String value) {
            values.add(value);
            return "?";
        }

        @Override
        public boolean bindsParameters() {
            return true;
        }
    }

    /** Keeps character values as parameters and writes the others into the text. */
    private static final class Mixed implements FilterValueWriter {
        private final List<String> values;
        private final List<ValueKind> kinds;
        private final List<String> bound = new ArrayList<>();
        private int next;

        Mixed(List<String> values, List<ValueKind> kinds) {
            this.values = List.copyOf(values);
            this.kinds = List.copyOf(kinds);
        }

        @Override
        public String write(String value) {
            if (next >= values.size() || !values.get(next).equals(value)) {
                throw new IllegalStateException("Shelf query filter values changed between translations");
            }
            ValueKind kind = kinds.get(next++);
            if (kind != ValueKind.CHARACTER) return kind.inline(value);
            bound.add(value);
            return "?";
        }

        @Override
        public boolean bindsParameters() {
            return true;
        }

        void requireAllWritten() {
            if (next != values.size()) {
                throw new IllegalStateException("Shelf query filter values changed between translations");
            }
        }
    }
}
