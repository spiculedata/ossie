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
import java.sql.SQLNonTransientException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Prepares a shelf query on a Calcite connection with its filter values passed so that each
 * compares with the type of its column and reaches the warehouse unchanged.
 *
 * <p>The query is translated once, with each filter value (and each IN list) written as a unique
 * marker; a translation may copy a marker into several places. Markers are then replaced in order
 * of appearance, first by {@code ?} to learn from Calcite the type it infers for each place from
 * the column or expression it is compared with, then by the SQL for that type:
 *
 * <ul>
 *   <li>A single value compared with a character column stays a bind parameter: Calcite's JDBC
 *       adapter passes it on to the warehouse, so any character (including those outside
 *       ISO-8859-1, which Calcite string literals cannot hold) round-trips.
 *   <li>An IN list on a character column is written as string literals, which the pushdown
 *       dialects escape for each warehouse and which Calcite plans as one IN/range predicate
 *       whatever the list's length. Values that cannot be a literal (characters outside
 *       ISO-8859-1, or U+0000) are bound as {@code col = ?} terms instead, at most {@value
 *       #MAX_BOUND_IN_VALUES} per list. The literals then go in IN terms of at most {@value
 *       #MAX_LITERALS_PER_IN_TERM}, and all terms are joined as a balanced tree of ORs: Calcite
 *       converts a predicate recursively, so a flat chain of thousands of terms would exhaust the
 *       stack.
 *   <li>Values compared with other columns are written as literals of the column's type, checked
 *       first ({@link FilterValueKind}): Calcite 1.41 hands the warehouse its internal form of a
 *       non-character parameter (a DATE as an int day number, a String as VARCHAR even against a
 *       numeric column).
 * </ul>
 *
 * <p>The query is prepared once when every value is a single value on a character column, and
 * twice otherwise.
 */
public final class FilterParameters {

    /** Most values an IN list may bind as parameters. */
    static final int MAX_BOUND_IN_VALUES = 500;

    /**
     * Most literals per IN term when an IN list also has bound values. With Calcite's default
     * threshold an IN list of 20 or more values under an OR is planned as a join with VALUES, which
     * some dialects unparse as a chain of UNION ALLs as deep as the list is long; {@link
     * InListConversion} lifts that threshold on Ossie connections, and the terms stay short anyway.
     */
    static final int MAX_LITERALS_PER_IN_TERM = 19;

    private FilterParameters() {}

    /**
     * Prepare the SQL that {@code translate} produces for a filter value writer, with the filter
     * values bound or written as described on the class. The caller closes the statement.
     *
     * @throws IllegalArgumentException when a filter value is not valid for the type of the field
     *     it filters, or an IN list has too many values that must be bound
     */
    public static PreparedStatement prepare(Connection connection, Function<FilterValueWriter, String> translate)
            throws SQLException {
        return prepare(connection, translate, value -> false);
    }

    /**
     * As {@link #prepare(Connection, Function)}; a single value that {@code asLiterals} accepts, on a
     * character column is written as a string literal, as IN lists are. Postgres needs that for its
     * ENUM columns, which Calcite sees as VARCHAR: it gives a bare literal the column's type, but has
     * no comparison between an ENUM and a VARCHAR parameter. Values with a backslash, or that cannot
     * be a literal, stay bound. Leave out the bounds of a range: Calcite compares two literals in
     * its own order and drops a range it finds empty.
     */
    public static PreparedStatement prepare(
            Connection connection, Function<FilterValueWriter, String> translate, Predicate<String> asLiterals)
            throws SQLException {
        try {
            return prepareOnce(connection, translate, asLiterals);
        } catch (StackOverflowError e) {
            throw new SQLNonTransientException(
                    "Filter too large to plan: reduce the number of filter values, or run the query on a thread with"
                            + " a larger stack",
                    e);
        }
    }

    private static PreparedStatement prepareOnce(
            Connection connection, Function<FilterValueWriter, String> translate, Predicate<String> asLiterals)
            throws SQLException {
        Markers markers = new Markers(asLiterals);
        String template = translate.apply(markers);
        List<Entry> occurrences = new ArrayList<>();
        String probeSql = markers.substitute(template, (i, entry) -> {
            occurrences.add(entry);
            return entry.probeSql();
        });
        PreparedStatement probe = connection.prepareStatement(probeSql);
        if (occurrences.isEmpty()) return probe;
        List<FilterValueKind> kinds;
        try {
            kinds = kinds(probe.getParameterMetaData(), occurrences.size());
            if (onlyCharacterValues(occurrences, kinds)) {
                return bind(
                        probe,
                        occurrences.stream().map(e -> ((Scalar) e).value()).toList());
            }
        } catch (SQLException | RuntimeException e) {
            probe.close();
            throw e;
        }
        probe.close();
        List<String> bound = new ArrayList<>();
        String sql = markers.substitute(template, (i, entry) -> entry.sql(kinds.get(i), bound));
        return bind(connection.prepareStatement(sql), bound);
    }

    private static boolean onlyCharacterValues(List<Entry> occurrences, List<FilterValueKind> kinds) {
        return occurrences.stream().allMatch(e -> e instanceof Scalar scalar && !scalar.asLiteral())
                && kinds.stream().allMatch(k -> k == FilterValueKind.CHARACTER);
    }

    private static List<FilterValueKind> kinds(ParameterMetaData metaData, int expected) throws SQLException {
        int count = metaData.getParameterCount();
        if (count != expected) {
            throw new IllegalStateException("Shelf query has " + expected + " filter placeholders but Calcite reports "
                    + count + " parameters");
        }
        List<FilterValueKind> kinds = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) kinds.add(FilterValueKind.of(metaData.getParameterType(i)));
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

    /** Whether {@code value} can be a SQL string literal on every pushdown dialect. */
    private static boolean literalSafe(String value) {
        return value.chars().allMatch(c -> c > 0 && c <= 0xFF);
    }

    /** A filter value, or an IN list, written as a marker. */
    private sealed interface Entry permits Scalar, InList {
        /** SQL with one {@code ?}, whose type Calcite infers. */
        String probeSql();

        /** Final SQL for a place of {@code kind}; values to bind are added to {@code bound}. */
        String sql(FilterValueKind kind, List<String> bound);
    }

    /** @param asLiteral whether the value is written as a literal on a character column, not bound */
    private record Scalar(String value, boolean asLiteral) implements Entry {
        @Override
        public String probeSql() {
            return "?";
        }

        @Override
        public String sql(FilterValueKind kind, List<String> bound) {
            if (kind != FilterValueKind.CHARACTER) return kind.inline(value);
            if (asLiteral) return OssieShelfSqlTranslator.stringLiteral(value);
            bound.add(value);
            return "?";
        }
    }

    private record InList(String column, List<String> values) implements Entry {
        @Override
        public String probeSql() {
            return column + " IN (?)";
        }

        @Override
        public String sql(FilterValueKind kind, List<String> bound) {
            if (kind != FilterValueKind.CHARACTER) return column + " IN (" + join(values, kind::inline) + ")";
            List<String> literals =
                    values.stream().filter(FilterParameters::literalSafe).toList();
            List<String> parameters =
                    values.stream().filter(v -> !literalSafe(v)).toList();
            if (parameters.size() > MAX_BOUND_IN_VALUES) {
                throw new IllegalArgumentException("IN filter on " + column + " has " + parameters.size()
                        + " values with characters outside ISO-8859-1 (or U+0000); at most "
                        + MAX_BOUND_IN_VALUES + " are supported");
            }
            List<String> terms = new ArrayList<>();
            int chunk = parameters.isEmpty() ? Math.max(literals.size(), 1) : MAX_LITERALS_PER_IN_TERM;
            for (int i = 0; i < literals.size(); i += chunk) {
                List<String> part = literals.subList(i, Math.min(i + chunk, literals.size()));
                terms.add(column + " IN (" + join(part, OssieShelfSqlTranslator::stringLiteral) + ")");
            }
            for (String v : parameters) {
                bound.add(v);
                terms.add(column + " = ?");
            }
            return anyOf(terms, 0, terms.size());
        }

        /** {@code terms[from, to)} joined with OR as a balanced tree, so its depth is logarithmic. */
        private static String anyOf(List<String> terms, int from, int to) {
            if (to - from == 1) return terms.get(from);
            int middle = (from + to) >>> 1;
            return "(" + anyOf(terms, from, middle) + " OR " + anyOf(terms, middle, to) + ")";
        }

        private static String join(List<String> values, Function<String, String> sql) {
            return String.join(", ", values.stream().map(sql).toList());
        }
    }

    /** Writes each value or IN list as a unique marker and replaces markers in text order. */
    private static final class Markers implements FilterValueWriter {
        private static final char DELIMITER = '\u0001';

        private final String nonce = UUID.randomUUID().toString().replace("-", "");
        private final Pattern marker = Pattern.compile(DELIMITER + nonce + "_(\\d+)" + DELIMITER);
        private final List<Entry> entries = new ArrayList<>();
        private final Predicate<String> asLiterals;

        Markers(Predicate<String> asLiterals) {
            this.asLiterals = asLiterals;
        }

        @Override
        public String write(String value) {
            boolean asLiteral =
                    value != null && asLiterals.test(value) && literalSafe(value) && value.indexOf('\\') < 0;
            return add(new Scalar(value, asLiteral));
        }

        @Override
        public String writeIn(String column, List<String> values) {
            List<String> nonNull = values.stream().filter(v -> v != null).toList();
            if (nonNull.isEmpty()) return "1 = 0";
            return add(new InList(column, nonNull));
        }

        private String add(Entry entry) {
            entries.add(entry);
            return DELIMITER + nonce + "_" + (entries.size() - 1) + DELIMITER;
        }

        /** {@code template} with each marker replaced by {@code sql(occurrence, entry)}. */
        String substitute(String template, BiFunction<Integer, Entry, String> sql) {
            Matcher m = marker.matcher(template);
            StringBuilder out = new StringBuilder();
            int occurrence = 0;
            while (m.find()) {
                Entry entry = entries.get(Integer.parseInt(m.group(1)));
                m.appendReplacement(out, Matcher.quoteReplacement(sql.apply(occurrence++, entry)));
            }
            m.appendTail(out);
            return out.toString();
        }
    }
}
