/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.rel.type.DelegatingTypeSystem;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeSystem;
import org.apache.calcite.rel.type.RelDataTypeSystemImpl;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;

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

    /** Fewest decimal places of the mean of an exact numeric ({@link #deriveAvgAggType}). */
    static final int MIN_AVG_SCALE = 6;

    private OssieTypeSystem() {}

    /**
     * {@code AVG} of an exact numeric (integer or DECIMAL) argument is a DECIMAL with the widest
     * precision and at least {@value #MIN_AVG_SCALE} decimal places, so the mean keeps its
     * fractional part: {@code AVG} of the integers 1, 2 and 5 is {@code 2.666667}, not {@code 2}.
     * Calcite's default is the argument type, which truncates the warehouse's mean. The rule is SQL
     * Server's ({@code DECIMAL(38, max(s, 6))}); the SQL standard leaves the scale to the
     * implementation. The added places never take integer digits from the argument: a mean of a
     * {@code DECIMAL(p, s)} keeps at least {@code p - s} integer digits, because Calcite casts the
     * sum to the mean's type before dividing ({@code DECIMAL(38, 0)} keeps scale 0, {@code
     * DECIMAL(36, 0)} gets scale 2). Approximate (REAL, FLOAT, DOUBLE) and other arguments keep
     * Calcite's default.
     */
    @Override
    public RelDataType deriveAvgAggType(RelDataTypeFactory typeFactory, RelDataType argumentType) {
        if (!SqlTypeUtil.isExactNumeric(argumentType)) return super.deriveAvgAggType(typeFactory, argumentType);
        int maxPrecision = getMaxPrecision(SqlTypeName.DECIMAL);
        int integerDigits = argumentType.getPrecision() - argumentType.getScale();
        int addedScale = Math.min(MIN_AVG_SCALE, Math.max(0, maxPrecision - integerDigits));
        int scale = Math.max(argumentType.getScale(), addedScale);
        RelDataType mean = typeFactory.createSqlType(SqlTypeName.DECIMAL, maxPrecision, scale);
        return typeFactory.createTypeWithNullability(mean, argumentType.isNullable());
    }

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
