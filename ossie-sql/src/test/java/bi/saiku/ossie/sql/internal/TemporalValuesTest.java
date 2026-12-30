/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import org.apache.calcite.sql.type.SqlTypeName;
import org.junit.jupiter.api.Test;

class TemporalValuesTest {

    private static final SqlTypeName TS = SqlTypeName.TIMESTAMP;

    @Test
    void calciteNumbersAreWallClockText() throws SQLException {
        assertEquals("2024-03-10 02:30:00.123", TemporalValues.text(TS, 1710037800123L));
        assertEquals("1969-12-31 23:59:59.999", TemporalValues.text(TS, -1L));
        assertEquals("2024-01-02", TemporalValues.text(SqlTypeName.DATE, 19724));
        assertEquals("10:00:00.123", TemporalValues.text(SqlTypeName.TIME, 36_000_123));
    }

    @Test
    void localValuesAndTextKeepTheirFields() throws SQLException {
        assertEquals("2024-03-10 02:30:00.000", TemporalValues.text(TS, LocalDateTime.parse("2024-03-10T02:30")));
        assertEquals("2024-01-01 00:00:00.000", TemporalValues.text(TS, LocalDate.parse("2024-01-01")));
        assertEquals("2024-01-01 10:00:00.120", TemporalValues.text(TS, "2024-01-01 10:00:00.12"));
        assertEquals("2024-01-01 10:00:00.123", TemporalValues.text(TS, "2024-01-01T10:00:00.123000"));
        assertEquals("2024-01-01 10:00:00.000", TemporalValues.text(TS, "2024-01-01 10:00"));
        assertEquals("10:00:00.500", TemporalValues.text(SqlTypeName.TIME, LocalTime.parse("10:00:00.5")));
        assertEquals("2024-01-01 10:00:00.123", TemporalValues.text(TS, Timestamp.valueOf("2024-01-01 10:00:00.123")));
    }

    @Test
    void moreThanMillisecondsIsRejected() {
        assertRejected(TS, "2024-01-01 10:00:00.1234", "millisecond");
        assertRejected(TS, LocalDateTime.parse("2024-01-01T10:00:00.000001"), "millisecond");
        assertRejected(SqlTypeName.TIME, "10:00:00.1236", "millisecond");
    }

    @Test
    void zonesAndOtherValuesAreRejected() {
        assertRejected(TS, OffsetDateTime.parse("2024-01-01T10:00:00Z"), "time zone");
        assertRejected(TS, "2024-01-01 10:00:00+02:00", "is not a TIMESTAMP");
        assertRejected(TS, "yesterday", "is not a TIMESTAMP");
        assertRejected(SqlTypeName.DATE, "2024-01-01 10:00", "is not a DATE");
        assertRejected(TS, 1.5d, "is not a TIMESTAMP");
    }

    private static void assertRejected(SqlTypeName kind, Object value, String text) {
        SQLException e =
                assertThrows(SQLException.class, () -> TemporalValues.text(kind, value), String.valueOf(value));
        assertTrue(e.getMessage().contains(text), e.getMessage());
    }
}
