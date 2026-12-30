/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.TimeZone;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/**
 * {@link DuckDbTimestampTzReads} against a stand-in for DuckDB's 2.0.1 driver: {@code getObject} of
 * a TIMESTAMPTZ column returns another instant, {@code getLong} the stored microseconds. The
 * repository's DuckDB driver does not localize, so {@code DuckDbTimestampTzTest} only fails with a
 * newer one; this test covers the correction with any driver.
 */
class DuckDbTimestampTzReadsTest {

    /** 2024-10-27T00:30:00.123456Z, in Europe/London's repeated hour. */
    private static final long STORED_MICROS = 1_729_989_000_123_456L;

    private static final OffsetDateTime DRIVER_VALUE = OffsetDateTime.parse("2024-10-27T01:30:00.123456Z");

    @Test
    void timestampTzIsReadFromTheStoredMicroseconds() throws Exception {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/London"));
            ResultSet rs = read(fakeResultSet(Types.TIMESTAMP_WITH_TIMEZONE, DRIVER_VALUE));
            assertEquals(OffsetDateTime.parse("2024-10-27T00:30:00.123456Z"), rs.getObject(1));
            assertEquals(OffsetDateTime.parse("2024-10-27T00:30:00.123456Z"), rs.getObject("t"));
            OffsetDateTime localized = DRIVER_VALUE.withOffsetSameInstant(ZoneOffset.ofHours(1));
            ResultSet rsLocal = read(fakeResultSet(Types.TIMESTAMP_WITH_TIMEZONE, localized));
            assertEquals(OffsetDateTime.parse("2024-10-27T01:30:00.123456+01:00"), rsLocal.getObject(1));
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    void otherColumnsAreLeftAlone() throws Exception {
        ResultSet rs = read(fakeResultSet(Types.TIMESTAMP, DRIVER_VALUE));
        assertSame(DRIVER_VALUE, rs.getObject(1));
    }

    private static ResultSet read(ResultSet driverResultSet) throws Exception {
        Statement statement =
                fake(Statement.class, (method, args) -> method.equals("executeQuery") ? driverResultSet : null);
        Connection connection =
                fake(Connection.class, (method, args) -> method.equals("createStatement") ? statement : null);
        DataSource dataSource =
                fake(DataSource.class, (method, args) -> method.equals("getConnection") ? connection : null);
        return DuckDbTimestampTzReads.wrap(dataSource)
                .getConnection()
                .createStatement()
                .executeQuery("SELECT t");
    }

    private static ResultSet fakeResultSet(int columnType, OffsetDateTime driverValue) {
        ResultSetMetaData md = fake(ResultSetMetaData.class, (method, args) -> switch (method) {
            case "getColumnCount" -> 1;
            case "getColumnType" -> columnType;
            default -> null;
        });
        return fake(ResultSet.class, (method, args) -> switch (method) {
            case "getMetaData" -> md;
            case "getObject" -> driverValue;
            case "getLong" -> STORED_MICROS;
            case "findColumn" -> 1;
            default -> null;
        });
    }

    @FunctionalInterface
    private interface Answer {
        Object answer(String method, Object[] args);
    }

    private static <T> T fake(Class<T> type, Answer answer) {
        return type.cast(Proxy.newProxyInstance(
                DuckDbTimestampTzReadsTest.class.getClassLoader(),
                new Class<?>[] {type},
                (p, method, args) -> answer.answer(method.getName(), args)));
    }
}
