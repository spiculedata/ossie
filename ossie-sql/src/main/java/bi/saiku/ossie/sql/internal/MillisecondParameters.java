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
import java.sql.PreparedStatement;
import java.sql.SQLException;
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
 * milliseconds throw an {@link SQLException}, as do {@code setTimestamp}, {@code setDate} and
 * {@code setObject} with a {@code java.sql} value before year 1, whose era Avatica would lose. A
 * {@code java.sql.Time} holds milliseconds only.
 * {@code java.time} values, text and values with a time zone reach the warehouse statement as
 * they are, where {@link WarehouseDatetimeBinds} binds them as wall-clock text. A {@code
 * java.time} value is not turned into a {@code java.sql} one here: that conversion goes through
 * the Julian calendar before 15 October 1582 and would move the date. {@code unwrap} still
 * returns the Calcite connection and statement, unchecked.
 */
final class MillisecondParameters {

    private static final Set<String> STATEMENT_FACTORIES = Set.of("prepareStatement", "prepareCall");
    private static final Set<String> SETTERS = Set.of("setTimestamp", "setDate", "setObject");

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

    private interface ResultWrapper {
        Object wrap(Method method, Object[] args, Object result) throws SQLException;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, T target, ResultWrapper wrapper) {
        return (T) Proxy.newProxyInstance(
                MillisecondParameters.class.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
                    if (SETTERS.contains(method.getName()) && args != null && args.length > 1) {
                        TemporalValues.requireMilliseconds(args[1]);
                        TemporalValues.requireCommonEra(args[1]);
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
