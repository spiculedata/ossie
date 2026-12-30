/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZonedDateTime;
import java.util.Set;

/**
 * A connection whose prepared statements reject a time or timestamp parameter with more than
 * milliseconds.
 *
 * <p>Avatica keeps a bound {@code java.sql.Timestamp} as epoch milliseconds, and a {@code
 * java.time} value at millisecond precision too, so {@code 10:00:00.123456} would be compared as
 * {@code 10:00:00.123} without an error. Calcite offers no hook on bound values (the fraction is
 * gone when the value is set), so the check is on the statement: {@code setTimestamp} and {@code
 * setObject} with a {@code Timestamp}, {@code LocalDateTime}, {@code LocalTime}, {@code
 * OffsetDateTime}, {@code OffsetTime} or {@code ZonedDateTime} whose nanoseconds are not whole
 * milliseconds throw an {@link SQLException}. A {@code java.sql.Time} holds milliseconds only.
 * {@code setObject} of a {@code LocalDate}, {@code LocalTime} or {@code LocalDateTime} binds the
 * {@code java.sql} value ({@link #setLocal}).
 * {@code unwrap} still returns the Calcite connection and statement, unchecked.
 */
final class MillisecondParameters {

    private static final int NANOS_PER_MILLI = 1_000_000;
    private static final Set<String> STATEMENT_FACTORIES = Set.of("prepareStatement", "prepareCall");
    private static final Set<String> SETTERS = Set.of("setTimestamp", "setObject");

    private MillisecondParameters() {}

    /** {@code connection} with its prepared statements checked. */
    static Connection wrap(Connection connection) {
        return proxy(
                Connection.class,
                connection,
                (method, args, result) ->
                        STATEMENT_FACTORIES.contains(method.getName()) && result instanceof PreparedStatement statement
                                ? checked(statement)
                                : result);
    }

    private static PreparedStatement checked(PreparedStatement statement) {
        if (statement instanceof CallableStatement callable) {
            return proxy(CallableStatement.class, callable, (method, args, result) -> result);
        }
        return proxy(PreparedStatement.class, statement, (method, args, result) -> result);
    }

    /** Throws when {@code value} is a time or timestamp with more than milliseconds. */
    static void requireMilliseconds(Object value) throws SQLException {
        int nanos;
        if (value instanceof Timestamp t) nanos = t.getNanos();
        else if (value instanceof LocalDateTime t) nanos = t.getNano();
        else if (value instanceof LocalTime t) nanos = t.getNano();
        else if (value instanceof OffsetDateTime t) nanos = t.getNano();
        else if (value instanceof OffsetTime t) nanos = t.getNano();
        else if (value instanceof ZonedDateTime t) nanos = t.getNano();
        else return;
        if (nanos % NANOS_PER_MILLI != 0) {
            throw new SQLException("Time or timestamp parameter '" + value
                    + "' has more than 3 fractional digits; Calcite compares times and timestamps at"
                    + " millisecond precision and would truncate it. Bind at most milliseconds.");
        }
    }

    /**
     * Binds a {@code LocalDate}, {@code LocalTime} or {@code LocalDateTime} as the {@code java.sql}
     * value and returns true; false for any other value. Avatica keeps a {@code java.time} value as
     * it is, and Calcite's JDBC adapter would pass it to the warehouse where it expects the internal
     * number it gets from {@code setDate}, {@code setTime} and {@code setTimestamp}.
     */
    private static boolean setLocal(PreparedStatement statement, int index, Object value) throws SQLException {
        if (value instanceof LocalDateTime t) {
            statement.setTimestamp(index, Timestamp.valueOf(t));
        } else if (value instanceof LocalDate d) {
            statement.setDate(index, Date.valueOf(d));
        } else if (value instanceof LocalTime t) {
            statement.setTime(index, new Time(Time.valueOf(t.withNano(0)).getTime() + t.getNano() / NANOS_PER_MILLI));
        } else {
            return false;
        }
        return true;
    }

    private interface ResultWrapper {
        Object wrap(Method method, Object[] args, Object result) throws SQLException;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, T target, ResultWrapper wrapper) {
        return (T) Proxy.newProxyInstance(
                MillisecondParameters.class.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
                    if (SETTERS.contains(method.getName()) && args != null && args.length > 1) {
                        requireMilliseconds(args[1]);
                        if (method.getName().equals("setObject")
                                && target instanceof PreparedStatement statement
                                && setLocal(statement, (Integer) args[0], args[1])) {
                            return null;
                        }
                    }
                    Object result;
                    try {
                        result = method.invoke(target, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (method.getName().equals("unwrap") || method.getName().equals("isWrapperFor")) return result;
                    return wrapper.wrap(method, args, result);
                });
    }
}
