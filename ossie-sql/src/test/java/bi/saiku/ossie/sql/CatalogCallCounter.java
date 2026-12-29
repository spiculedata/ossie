/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/**
 * Test JDBC driver for {@code jdbc:counting:<url>} that delegates to the driver of {@code
 * jdbc:<url>} and counts the catalog metadata calls ({@code getTables}, {@code getColumns}) the
 * engine makes against the warehouse, plus the physical connections it opens and closes.
 */
final class CatalogCallCounter implements Driver {

    static final String PREFIX = "jdbc:counting:";

    static final AtomicInteger GET_TABLES = new AtomicInteger();
    static final AtomicInteger GET_COLUMNS = new AtomicInteger();
    static final AtomicInteger OPENED = new AtomicInteger();
    static final AtomicInteger CLOSED = new AtomicInteger();

    private static final CatalogCallCounter INSTANCE = new CatalogCallCounter();

    static {
        try {
            DriverManager.registerDriver(INSTANCE);
        } catch (SQLException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private CatalogCallCounter() {}

    /** The counting form of a warehouse URL, registering the driver on first use. */
    static String wrap(String jdbcUrl) {
        return PREFIX + jdbcUrl.substring("jdbc:".length());
    }

    static void reset() {
        GET_TABLES.set(0);
        GET_COLUMNS.set(0);
        OPENED.set(0);
        CLOSED.set(0);
    }

    static int catalogCalls() {
        return GET_TABLES.get() + GET_COLUMNS.get();
    }

    @Override
    public Connection connect(String url, Properties info) throws SQLException {
        if (!acceptsURL(url)) return null;
        Connection target = DriverManager.getConnection("jdbc:" + url.substring(PREFIX.length()), info);
        OPENED.incrementAndGet();
        return proxy(Connection.class, target, (method, args) -> {
            if (method.getName().equals("close")) CLOSED.incrementAndGet();
            if (method.getName().equals("getMetaData")) {
                DatabaseMetaData md = target.getMetaData();
                return proxy(DatabaseMetaData.class, md, (m, a) -> {
                    if (m.getName().equals("getTables")) GET_TABLES.incrementAndGet();
                    if (m.getName().equals("getColumns")) GET_COLUMNS.incrementAndGet();
                    return invoke(m, md, a);
                });
            }
            return invoke(method, target, args);
        });
    }

    private interface Call {
        Object handle(Method method, Object[] args) throws Throwable;
    }

    private static <T> T proxy(Class<T> type, T target, Call call) {
        InvocationHandler handler = (p, method, args) -> call.handle(method, args);
        return type.cast(
                Proxy.newProxyInstance(CatalogCallCounter.class.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Override
    public boolean acceptsURL(String url) {
        return url != null && url.startsWith(PREFIX);
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
        return new DriverPropertyInfo[0];
    }

    @Override
    public int getMajorVersion() {
        return 1;
    }

    @Override
    public int getMinorVersion() {
        return 0;
    }

    @Override
    public boolean jdbcCompliant() {
        return false;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException();
    }
}
