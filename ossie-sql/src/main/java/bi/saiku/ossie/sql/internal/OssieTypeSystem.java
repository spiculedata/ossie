/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.rel.type.DelegatingTypeSystem;
import org.apache.calcite.rel.type.RelDataTypeSystem;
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

    /** Whether a DECIMAL without a precision gets the widened maximum (as Calcite's default does). */
    private final boolean wideDefaultPrecision;

    private OssieTypeSystem(RelDataTypeSystem base, boolean wideDefaultPrecision) {
        super(base);
        this.wideDefaultPrecision = wideDefaultPrecision;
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
