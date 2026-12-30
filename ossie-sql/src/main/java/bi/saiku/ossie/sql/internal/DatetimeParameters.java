/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.sql.DataSource;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexDynamicParam;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Bound DATE, TIME and TIMESTAMP parameters in SQL pushed to the warehouse.
 *
 * <p>Calcite's JDBC adapter binds a parameter of the pushed-down statement with the value Calcite
 * holds. For a value set with {@code setDate}, {@code setTime} or {@code setTimestamp} that is a
 * number: days since 1970-01-01, milliseconds of the day, or milliseconds since 1970-01-01 00:00:00
 * of the wall-clock time. Bound as numbers, PostgreSQL, H2 and DuckDB rejected the comparison, and
 * MySQL compared the column with the number, matching no row for {@code =} and every row for
 * {@code >}. A value set as a {@code java.time} object or a string is held as it is.
 *
 * <p>{@link #prepare} (from each pushdown dialect's {@code prepareUnparse}) writes such a parameter
 * after a comment naming its type ({@code /* ossie:timestamp *}{@code / ?}); a TIME parameter
 * is bound as text and cast to TIME in the SQL. {@link #wrap} returns
 * the warehouse data source with statements that bind a number for a marked parameter as the
 * {@code java.sql} date, time or timestamp it stands for; any other value is bound as it is.
 */
final class DatetimeParameters {

    private static final String MARKER = "ossie:";
    private static final DateTimeFormatter TIME_TEXT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT);
    private static final int MILLIS_PER_SECOND = 1000;
    private static final int NANOS_PER_MILLI = 1_000_000;
    private static final Set<String> NUMBER_SETTERS = Set.of("setInt", "setLong", "setObject");

    private DatetimeParameters() {}

    /** {@code rex} written after a type comment if it is a datetime parameter; otherwise {@code rex}. */
    static RexNode prepare(TargetEngine engine, RexNode rex) {
        if (!(rex instanceof RexDynamicParam param) || rex instanceof WrittenParam) return rex;
        SqlTypeName type = param.getType().getSqlTypeName();
        return switch (type) {
            case DATE, TIME, TIMESTAMP -> new Marked(param, new MarkedFunction(engine, type));
            default -> rex;
        };
    }

    /** The parameter after its type comment, with the parameter's type. */
    private static final class Marked extends RexCall {
        Marked(RexDynamicParam param, SqlFunction function) {
            super(param.getType(), function, List.of(new WrittenParam(param)));
        }
    }

    /** A parameter already marked, which {@link #prepare} leaves as it is. */
    private static final class WrittenParam extends RexDynamicParam {
        WrittenParam(RexDynamicParam param) {
            super(param.getType(), param.getIndex());
        }
    }

    /** Writes {@code /* ossie:type *}{@code /} and its one operand. */
    private static final class MarkedFunction extends SqlFunction {
        private final TargetEngine engine;
        private final SqlTypeName type;

        MarkedFunction(TargetEngine engine, SqlTypeName type) {
            super(
                    "OSSIE_MARKED_PARAMETER",
                    SqlKind.OTHER_FUNCTION,
                    ReturnTypes.ARG0,
                    null,
                    OperandTypes.ANY,
                    SqlFunctionCategory.TIMEDATE);
            this.engine = engine;
            this.type = type;
        }

        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            boolean isTime = type == SqlTypeName.TIME;
            SqlWriter.Frame frame = isTime ? writer.startFunCall("CAST") : null;
            writer.print("/* " + MARKER + type.getName().toLowerCase(Locale.ROOT) + " */ ");
            call.operand(0).unparse(writer, 0, 0);
            if (isTime) {
                // DuckDB's parser rejects TIME(p); its TIME holds microseconds.
                writer.print(engine == TargetEngine.DUCKDB ? "AS TIME" : "AS TIME(3)");
                writer.endFunCall(frame);
            }
        }
    }

    /** {@code dataSource} with its statements binding marked parameters as described above. */
    static DataSource wrap(DataSource dataSource) {
        return proxy(
                DataSource.class,
                dataSource,
                (method, args, result) -> result instanceof Connection connection ? connection(connection) : result);
    }

    private static Connection connection(Connection connection) {
        return proxy(Connection.class, connection, (method, args, result) -> {
            if (method.getName().equals("prepareStatement")
                    && result instanceof PreparedStatement statement
                    && args[0] instanceof String sql) {
                List<SqlTypeName> kinds = parameterKinds(sql);
                return kinds.stream().anyMatch(k -> k != null) ? statement(statement, kinds) : statement;
            }
            return result;
        });
    }

    private static PreparedStatement statement(PreparedStatement statement, List<SqlTypeName> kinds) {
        return (PreparedStatement) Proxy.newProxyInstance(
                DatetimeParameters.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class},
                (proxy, method, args) -> {
                    if (NUMBER_SETTERS.contains(method.getName())
                            && args != null
                            && args.length == 2
                            && args[0] instanceof Integer index
                            && args[1] instanceof Number number
                            && index >= 1
                            && index <= kinds.size()
                            && kinds.get(index - 1) != null) {
                        bind(statement, index, kinds.get(index - 1), number.longValue());
                        return null;
                    }
                    return invoke(method, statement, args);
                });
    }

    /** Binds Calcite's number for a DATE, TIME or TIMESTAMP as the {@code java.sql} value. */
    private static void bind(PreparedStatement statement, int index, SqlTypeName kind, long value) throws SQLException {
        switch (kind) {
            case DATE -> statement.setDate(index, Date.valueOf(LocalDate.ofEpochDay(value)));
            // Text cast to TIME in the SQL: Connector/J drops the fraction of a java.sql.Time and the
            // DuckDB driver binds neither a java.sql.Time nor a LocalTime.
            case TIME ->
                statement.setString(
                        index, LocalTime.ofNanoOfDay(value * NANOS_PER_MILLI).format(TIME_TEXT));
            default ->
                statement.setTimestamp(
                        index,
                        Timestamp.valueOf(LocalDateTime.ofEpochSecond(
                                Math.floorDiv(value, MILLIS_PER_SECOND),
                                (int) Math.floorMod(value, MILLIS_PER_SECOND) * NANOS_PER_MILLI,
                                ZoneOffset.UTC)));
        }
    }

    /**
     * The type each {@code ?} of {@code sql} is marked with, in order; null for an unmarked one.
     * Quoted strings, quoted identifiers and other comments are skipped.
     */
    static List<SqlTypeName> parameterKinds(String sql) {
        List<SqlTypeName> kinds = new ArrayList<>();
        SqlTypeName pending = null;
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"' || c == '`') {
                i = closing(sql, i, c);
                pending = null;
            } else if (sql.startsWith("/*", i)) {
                int end = sql.indexOf("*/", i + 2);
                if (end < 0) break;
                pending = marked(sql.substring(i + 2, end).trim());
                i = end + 2;
            } else if (c == '?') {
                kinds.add(pending);
                pending = null;
                i++;
            } else {
                if (!Character.isWhitespace(c)) pending = null;
                i++;
            }
        }
        return kinds;
    }

    /** The index after the quote that closes the one at {@code start} (a doubled quote is part of it). */
    private static int closing(String sql, int start, char quote) {
        int i = start + 1;
        while (i < sql.length()) {
            if (sql.charAt(i) == quote) {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return i;
    }

    private static SqlTypeName marked(String comment) {
        if (!comment.startsWith(MARKER)) return null;
        return switch (comment.substring(MARKER.length())) {
            case "date" -> SqlTypeName.DATE;
            case "time" -> SqlTypeName.TIME;
            case "timestamp" -> SqlTypeName.TIMESTAMP;
            default -> null;
        };
    }

    private interface ResultWrapper {
        Object wrap(Method method, Object[] args, Object result) throws SQLException;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, T target, ResultWrapper wrapper) {
        return (T) Proxy.newProxyInstance(
                DatetimeParameters.class.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
                    Object result = invoke(method, target, args);
                    if (method.getName().equals("unwrap") || method.getName().equals("isWrapperFor")) return result;
                    return wrapper.wrap(method, args, result);
                });
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
