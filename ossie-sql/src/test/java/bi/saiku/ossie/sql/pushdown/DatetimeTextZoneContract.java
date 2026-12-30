/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.pushdown;

import java.util.List;

/**
 * A TIMESTAMP or TIME cast to text is the wall-clock value Calcite writes, whatever the JVM's or the
 * warehouse session's time zone. The values fall in daylight-saving gaps and overlaps of
 * America/New_York and Europe/London, where a formatter that reads the value as an instant in a zone
 * shifts it (H2's {@code FORMATDATETIME} gave 03:30:00 for 02:30:00 on 2024-03-10 in New York). The
 * pom runs these tests again with the JVM in each of those zones; the server-zone subclasses set the
 * warehouse session's zone.
 */
public abstract class DatetimeTextZoneContract extends ExpressionRoundTripContract {

    private static final String NEW_YORK_GAP = "2024-03-10 02:30:00";
    private static final String NEW_YORK_OVERLAP = "2024-11-03 01:30:00";
    private static final String LONDON_GAP = "2024-03-31 01:30:00";

    @Override
    protected String table() {
        return "dt_zone_vals";
    }

    @Override
    protected List<Column> columns() {
        return List.of(
                new Column("gny", "TIMESTAMP", "TIMESTAMP '" + NEW_YORK_GAP + "'"),
                new Column("ony", "TIMESTAMP", "TIMESTAMP '" + NEW_YORK_OVERLAP + "'"),
                new Column("glon", "TIMESTAMP", "TIMESTAMP '" + LONDON_GAP + "'"),
                new Column("sny", "VARCHAR(30)", "'" + NEW_YORK_GAP + ".5'"),
                new Column("slon", "VARCHAR(30)", "'" + LONDON_GAP + "'"),
                new Column("tm", "TIME", "TIME '02:30:00'"));
    }

    @Override
    protected List<Case> cases() {
        return List.of(
                new Case("CAST(gny AS VARCHAR(30))", NEW_YORK_GAP),
                new Case("CAST(ony AS VARCHAR(30))", NEW_YORK_OVERLAP),
                new Case("CAST(glon AS VARCHAR(30))", LONDON_GAP),
                new Case("CAST(CAST(sny AS TIMESTAMP) AS VARCHAR(30))", NEW_YORK_GAP),
                new Case("CAST(CAST(sny AS TIMESTAMP(3)) AS VARCHAR(30))", NEW_YORK_GAP),
                new Case("CAST(CAST(slon AS TIMESTAMP) AS VARCHAR(30))", LONDON_GAP),
                new Case("CAST(tm AS VARCHAR(30))", "02:30:00"));
    }
}
