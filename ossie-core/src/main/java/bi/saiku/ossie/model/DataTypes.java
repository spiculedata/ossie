/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.model;

import java.util.Set;

/** The {@code datatype} values upstream defines for fields and metrics. */
public final class DataTypes {
    public static final Set<String> ALL = Set.of(
            "String", "Integer", "Decimal", "Float", "Boolean", "Date", "Time", "DateTime", "DateTimeTz", "Opaque");
    public static final Set<String> TEMPORAL = Set.of("Date", "Time", "DateTime", "DateTimeTz");

    private DataTypes() {}

    public static boolean isTemporal(String datatype) {
        return datatype != null && TEMPORAL.contains(datatype);
    }
}
