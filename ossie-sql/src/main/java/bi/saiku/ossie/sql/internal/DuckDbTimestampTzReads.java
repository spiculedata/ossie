/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Calendar;
import java.util.Locale;
import javax.sql.DataSource;

/**
 * Reads DuckDB {@code TIMESTAMPTZ} values as the instant DuckDB stores.
 *
 * <p>DuckDB's JDBC driver in versions after 1.1.3 (seen with 2.0.1) returns a {@code TIMESTAMPTZ}
 * from {@code getObject} as an {@code OffsetDateTime} in the JVM's default time zone, but takes the
 * offset at the wrong instant (the local wall-clock time read as UTC). Near a daylight-saving
 * transition it then returns another instant: in Europe/London {@code 2024-10-27 00:30Z} (01:30
 * BST, in the repeated hour) was read as {@code 01:30Z}; in Europe/Berlin {@code 2024-10-26 23:30Z}
 * was read as {@code 00:30Z}. {@code getString} and {@code getTimestamp} are wrong the same way.
 * {@code getLong} returns the stored microseconds since the epoch on every driver version.
 *
 * <p>{@link #wrap} returns a data source whose result sets compute {@code getObject} of a {@code
 * TIMESTAMP WITH TIME ZONE} column from those microseconds. The value keeps the offset the driver
 * presents (UTC from 1.1.3; the JVM zone's offset at that instant from later ones),
 * so only a wrong instant changes.
 *
 * <p>The driver's {@code getTime} also drops a TIME value's fraction ({@code 10:00:00.123} is read
 * as {@code 10:00:00}, though {@code getObject} keeps it); the wrapped result sets return it with its
 * milliseconds. Every other call is passed to the driver.
 */
final class DuckDbTimestampTzReads {

    private static final long MICROS_PER_SECOND = 1_000_000L;
    private static final long NANOS_PER_MICRO = 1_000L;

    private DuckDbTimestampTzReads() {}

    /** {@code dataSource} wrapped for an embedded DuckDB URL ({@code jdbc:duckdb:}); otherwise itself. */
    static DataSource wrapIfDuckDb(DataSource dataSource, String jdbcUrl) {
        boolean isDuckDb = jdbcUrl != null && jdbcUrl.toLowerCase(Locale.ROOT).startsWith("jdbc:duckdb:");
        return isDuckDb ? wrap(dataSource) : dataSource;
    }

    static DataSource wrap(DataSource dataSource) {
        return proxy(
                DataSource.class,
                dataSource,
                (method, args, result) -> result instanceof Connection c
                        ? proxy(Connection.class, c, DuckDbTimestampTzReads::wrapStatement)
                        : result);
    }

    private static Object wrapStatement(Method method, Object[] args, Object result) {
        if (result instanceof CallableStatement s) {
            return proxy(CallableStatement.class, s, DuckDbTimestampTzReads::wrapResultSet);
        }
        if (result instanceof PreparedStatement s) {
            return proxy(PreparedStatement.class, s, DuckDbTimestampTzReads::wrapResultSet);
        }
        if (result instanceof Statement s) return proxy(Statement.class, s, DuckDbTimestampTzReads::wrapResultSet);
        return result;
    }

    private static Object wrapResultSet(Method method, Object[] args, Object result) {
        return result instanceof ResultSet rs ? proxy(ResultSet.class, rs, new TimestampTzColumns(rs)) : result;
    }

    /** What a proxy does with the result of a delegated call. */
    @FunctionalInterface
    private interface ResultWrapper {
        Object wrap(Method method, Object[] args, Object result) throws SQLException;
    }

    private static <T> T proxy(Class<T> type, T target, ResultWrapper wrapper) {
        InvocationHandler handler = (p, method, args) -> {
            if (method.getName().equals("unwrap") || method.getName().equals("isWrapperFor")) {
                return invoke(method, target, args);
            }
            return wrapper.wrap(method, args, invoke(method, target, args));
        };
        return type.cast(
                Proxy.newProxyInstance(DuckDbTimestampTzReads.class.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /** Replaces {@code getObject} of a TIMESTAMPTZ column with the value from its microseconds. */
    private static final class TimestampTzColumns implements ResultWrapper {
        private final ResultSet rs;
        private boolean[] timestampTz;

        TimestampTzColumns(ResultSet rs) {
            this.rs = rs;
        }

        @Override
        public Object wrap(Method method, Object[] args, Object result) throws SQLException {
            if (result instanceof Time && method.getName().equals("getTime")) {
                return timeWithFraction(column(args), args.length > 1 ? (Calendar) args[1] : null, (Time) result);
            }
            if (!(result instanceof OffsetDateTime driverValue)
                    || !method.getName().equals("getObject")) {
                return result;
            }
            int column = column(args);
            return isTimestampTz(column) ? stored(column, driverValue) : result;
        }

        private int column(Object[] args) throws SQLException {
            return args[0] instanceof Integer index ? index : rs.findColumn((String) args[0]);
        }

        /**
         * {@code getTime} of a TIME column with its milliseconds: DuckDB's driver drops the fraction
         * ({@code 10:00:00.123} read as {@code 10:00:00}); {@code getObject} keeps it.
         */
        private Time timeWithFraction(int column, Calendar calendar, Time driverValue) throws SQLException {
            if (!(rs.getObject(column) instanceof LocalTime value)) return driverValue;
            ZoneId zone = calendar == null
                    ? ZoneId.systemDefault()
                    : calendar.getTimeZone().toZoneId();
            return new Time(
                    value.atDate(LocalDate.EPOCH).atZone(zone).toInstant().toEpochMilli());
        }

        private boolean isTimestampTz(int column) throws SQLException {
            if (timestampTz == null) {
                ResultSetMetaData md = rs.getMetaData();
                timestampTz = new boolean[md.getColumnCount() + 1];
                for (int i = 1; i < timestampTz.length; i++) {
                    timestampTz[i] = md.getColumnType(i) == Types.TIMESTAMP_WITH_TIMEZONE;
                }
            }
            return column > 0 && column < timestampTz.length && timestampTz[column];
        }

        private OffsetDateTime stored(int column, OffsetDateTime driverValue) throws SQLException {
            long micros = rs.getLong(column);
            Instant instant = Instant.ofEpochSecond(
                    Math.floorDiv(micros, MICROS_PER_SECOND),
                    Math.floorMod(micros, MICROS_PER_SECOND) * NANOS_PER_MICRO);
            ZoneOffset offset = driverValue.getOffset().equals(ZoneOffset.UTC)
                    ? ZoneOffset.UTC
                    : ZoneId.systemDefault().getRules().getOffset(instant);
            return instant.atOffset(offset);
        }
    }
}
