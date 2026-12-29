/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.rel.type.DelegatingTypeSystem;
import org.apache.calcite.rel.type.RelDataTypeSystem;
import org.apache.calcite.rel.type.RelDataTypeSystemImpl;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Calcite type system of an {@code OssieEngine} connection: Calcite's defaults, except that DECIMAL
 * may have up to 38 digits (the limit Postgres, DuckDB, MySQL, H2, Snowflake and most warehouses
 * accept) instead of Calcite's 19.
 *
 * <p>OSSIE_SQL_2026 true division rewrites {@code x / y} as {@code (x) * 1.0 / (y)}. Under a
 * 19-digit cap a BIGINT dividend became {@code DECIMAL(19, 1)}, which overflows from 10^18, and a
 * DECIMAL quotient lost scale. With 38 digits the dividend widens without overflow (a BIGINT
 * becomes {@code DECIMAL(21, 1)}) and the quotient keeps its scale. The wider cap applies to every
 * query on the connection; it only ever widens a DECIMAL type that Calcite derives. A pushdown
 * dialect caps the DECIMAL casts it emits at its own type system's limit, so {@link
 * OssieSqlDialects} gives the dialects it builds the same limit ({@link #wideDecimals}).
 */
public final class OssieTypeSystem extends RelDataTypeSystemImpl {

    /** Instance named by the {@code typeSystem} connection property ({@code <class>#INSTANCE}). */
    public static final RelDataTypeSystem INSTANCE = new OssieTypeSystem();

    /** Largest DECIMAL precision. */
    static final int MAX_DECIMAL_PRECISION = 38;

    private OssieTypeSystem() {}

    /** {@code base} with DECIMAL precision raised to at least 38 digits; everything else as base. */
    static RelDataTypeSystem wideDecimals(RelDataTypeSystem base) {
        return new DelegatingTypeSystem(base) {
            @Override
            public int getMaxPrecision(SqlTypeName typeName) {
                int max = base.getMaxPrecision(typeName);
                return typeName == SqlTypeName.DECIMAL ? Math.max(MAX_DECIMAL_PRECISION, max) : max;
            }

            @Override
            public int getMaxNumericPrecision() {
                return Math.max(MAX_DECIMAL_PRECISION, base.getMaxNumericPrecision());
            }
        };
    }

    @Override
    public int getMaxPrecision(SqlTypeName typeName) {
        return typeName == SqlTypeName.DECIMAL ? MAX_DECIMAL_PRECISION : super.getMaxPrecision(typeName);
    }

    @Override
    public int getMaxNumericPrecision() {
        return MAX_DECIMAL_PRECISION;
    }
}
