/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.rel.type.DelegatingTypeSystem;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeSystem;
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
 *
 * <p>Works on Calcite 1.41 and 1.42. Calcite 1.42 made {@code
 * RelDataTypeSystemImpl.getMaxNumericPrecision()} final (it now returns {@code
 * getMaxPrecision(DECIMAL)}), so this class wraps a type system instead of extending {@code
 * RelDataTypeSystemImpl}. Both 1.41 and 1.42 still read {@code getMaxNumericPrecision()} when they
 * derive DECIMAL types (the {@code deriveDecimal*Type} defaults, {@code SqlTypeFactoryImpl}'s
 * least-restrictive type, {@code SqlTypeUtil.getMaxPrecisionScaleDecimal}), and on both {@link
 * DelegatingTypeSystem} forwards it to the wrapped type system, which answers 19. So it is redefined
 * here as {@code getMaxPrecision(DECIMAL)}: the 1.42 definition, not final in {@code
 * DelegatingTypeSystem} on either version. Keep this override even once 1.41 is no longer supported.
 */
public final class OssieTypeSystem extends DelegatingTypeSystem {

    /** Instance named by the {@code typeSystem} connection property ({@code <class>#INSTANCE}). */
    public static final RelDataTypeSystem INSTANCE = new OssieTypeSystem(RelDataTypeSystem.DEFAULT, true);

    /** Largest DECIMAL precision. */
    static final int MAX_DECIMAL_PRECISION = 38;

    /** Fewest decimal places of the mean of an exact numeric ({@link #deriveAvgAggType}). */
    static final int MIN_AVG_SCALE = 6;

    /** Whether a DECIMAL without a precision gets the widened maximum (as Calcite's default does). */
    private final boolean wideDefaultPrecision;

    private OssieTypeSystem(RelDataTypeSystem base, boolean wideDefaultPrecision) {
        super(base);
        this.wideDefaultPrecision = wideDefaultPrecision;
    }

    /**
     * {@code AVG} of an exact numeric (integer or DECIMAL) argument is a DECIMAL with the widest
     * precision and at least {@value #MIN_AVG_SCALE} decimal places, so the mean keeps its
     * fractional part: {@code AVG} of the integers 1, 2 and 5 is {@code 2.666667}, not {@code 2}.
     * Calcite's default is the argument type, which truncates the warehouse's mean. The rule is SQL
     * Server's ({@code DECIMAL(38, max(s, 6))}); the SQL standard leaves the scale to the
     * implementation. The places are kept even where the argument has more integer digits than are
     * left ({@code DECIMAL(38, 0)} gives {@code DECIMAL(38, 6)}): a mean that does not fit then
     * fails with the warehouse's overflow error rather than losing its fraction (MySQL, which would
     * clamp it, is given the wider DECIMAL it supports, {@link OssieMysqlSqlDialect}). STDDEV and VAR,
     * whose type Calcite derives the same way, keep their places too. Approximate (REAL, FLOAT,
     * DOUBLE) and other arguments keep
     * Calcite's default.
     */
    @Override
    public RelDataType deriveAvgAggType(RelDataTypeFactory typeFactory, RelDataType argumentType) {
        if (!SqlTypeUtil.isExactNumeric(argumentType)) return super.deriveAvgAggType(typeFactory, argumentType);
        int maxPrecision = getMaxPrecision(SqlTypeName.DECIMAL);
        int scale = Math.min(maxPrecision, Math.max(argumentType.getScale(), MIN_AVG_SCALE));
        RelDataType mean = typeFactory.createSqlType(SqlTypeName.DECIMAL, maxPrecision, scale);
        return typeFactory.createTypeWithNullability(mean, argumentType.isNullable());
    }

    /**
     * Whether {@code typeFactory}'s type system derives types as this one does: DECIMALs of at
     * least {@value #MAX_DECIMAL_PRECISION} digits, and an {@code AVG} of an integer that keeps at
     * least {@value #MIN_AVG_SCALE} decimal places. True for {@link #INSTANCE} and for any type
     * system that wraps it.
     */
    static boolean derivesTypesOf(RelDataTypeFactory typeFactory) {
        RelDataTypeSystem system = typeFactory.getTypeSystem();
        if (system.getMaxPrecision(SqlTypeName.DECIMAL) < MAX_DECIMAL_PRECISION) return false;
        RelDataType mean = system.deriveAvgAggType(typeFactory, typeFactory.createSqlType(SqlTypeName.INTEGER));
        return mean.getSqlTypeName() == SqlTypeName.DECIMAL && mean.getScale() >= MIN_AVG_SCALE;
    }

    /**
     * {@code base} with DECIMAL precision raised to at least 38 digits; everything else, including
     * the default precision of a DECIMAL, as base.
     */
    static RelDataTypeSystem wideDecimals(RelDataTypeSystem base) {
        return new OssieTypeSystem(base, false);
    }

    @Override
    public int getMaxPrecision(SqlTypeName typeName) {
        int max = super.getMaxPrecision(typeName);
        return typeName == SqlTypeName.DECIMAL ? Math.max(MAX_DECIMAL_PRECISION, max) : max;
    }

    @Override
    public int getDefaultPrecision(SqlTypeName typeName) {
        return wideDefaultPrecision && typeName == SqlTypeName.DECIMAL
                ? getMaxPrecision(SqlTypeName.DECIMAL)
                : super.getDefaultPrecision(typeName);
    }

    @SuppressWarnings("deprecation") // read by Calcite 1.41 and 1.42 DECIMAL type derivation
    @Override
    public int getMaxNumericPrecision() {
        return getMaxPrecision(SqlTypeName.DECIMAL);
    }
}
