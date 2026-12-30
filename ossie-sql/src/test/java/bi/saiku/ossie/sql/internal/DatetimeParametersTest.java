/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.List;
import org.apache.calcite.sql.type.SqlTypeName;
import org.junit.jupiter.api.Test;

class DatetimeParametersTest {

    @Test
    void markedParametersAreFoundInOrder() {
        String sql = "SELECT 1 FROM t WHERE a = ? AND b = CAST(/* ossie:timestamp */ ? AS TIMESTAMP(3)) AND c ="
                + " CAST(/* ossie:time */ ? AS TIME(3)) AND d = CAST(/* ossie:date */ ? AS DATE)";
        assertEquals(
                Arrays.asList(null, SqlTypeName.TIMESTAMP, SqlTypeName.TIME, SqlTypeName.DATE),
                DatetimeParameters.parameterKinds(sql));
    }

    @Test
    void quotedTextAndOtherCommentsAreSkipped() {
        String sql = "SELECT '?', \"a?\", `b?`, 'it''s ?' /* ossie:date */ FROM t /* other ? */ WHERE x = ?"
                + " AND y = /* ossie:date */ 1 + ?";
        assertEquals(Arrays.asList(null, null), DatetimeParameters.parameterKinds(sql));
    }

    @Test
    void unmarkedSqlHasNoKinds() {
        assertEquals(List.of(), DatetimeParameters.parameterKinds("SELECT 1"));
    }

    @Test
    void parametersWithMoreThanMillisecondsAreRejected() throws SQLException {
        TemporalValues.requireMilliseconds(Timestamp.valueOf("2024-01-01 10:00:00.123"));
        TemporalValues.requireMilliseconds(LocalTime.parse("10:00:00.123"));
        TemporalValues.requireMilliseconds("2024-01-01 10:00:00.123456");
        SQLException e = assertThrows(
                SQLException.class,
                () -> TemporalValues.requireMilliseconds(LocalDateTime.parse("2024-01-01T10:00:00.1234")));
        assertEquals(true, e.getMessage().contains("millisecond"));
    }
}
