/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * The warehouse data source of an Ossie schema, with statements that bind each parameter {@link
 * DatetimeParameters} marked as the text of its date, time or timestamp ({@link
 * TemporalValues#text}): Calcite's number for it, a {@code java.time} or {@code java.sql} value,
 * or text. A value with a time zone, more than milliseconds, or text that is not a date or time is
 * rejected with an {@link SQLException}. A parameter marked ANY is bound as it is, unless it has
 * more than milliseconds. Other parameters and calls are passed to the driver.
 */
final class WarehouseDatetimeBinds {

    private static final Set<String> VALUE_SETTERS =
            Set.of("setInt", "setLong", "setObject", "setString", "setTimestamp", "setDate", "setTime");

    private WarehouseDatetimeBinds() {}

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
                List<SqlTypeName> kinds = DatetimeParameters.parameterKinds(sql);
                return kinds.stream().anyMatch(k -> k != null) ? statement(statement, kinds) : statement;
            }
            return result;
        });
    }

    private static PreparedStatement statement(PreparedStatement statement, List<SqlTypeName> kinds) {
        return (PreparedStatement) Proxy.newProxyInstance(
                WarehouseDatetimeBinds.class.getClassLoader(),
                new Class<?>[] {PreparedStatement.class},
                (proxy, method, args) -> {
                    SqlTypeName kind = markedKind(method, args, kinds);
                    if (kind == SqlTypeName.ANY) {
                        TemporalValues.requireUntypedMilliseconds(args[1]);
                    } else if (kind != null && args[1] != null) {
                        statement.setString((Integer) args[0], TemporalValues.text(kind, args[1]));
                        return null;
                    }
                    return invoke(method, statement, args);
                });
    }

    /** The marked type of the parameter a value setter call binds; null for any other call. */
    private static SqlTypeName markedKind(Method method, Object[] args, List<SqlTypeName> kinds) {
        if (!VALUE_SETTERS.contains(method.getName()) || args == null || args.length < 2) return null;
        if (!(args[0] instanceof Integer index) || index < 1 || index > kinds.size()) return null;
        return kinds.get(index - 1);
    }

    private interface ResultWrapper {
        Object wrap(Method method, Object[] args, Object result) throws SQLException;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, T target, ResultWrapper wrapper) {
        return (T) Proxy.newProxyInstance(
                WarehouseDatetimeBinds.class.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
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
