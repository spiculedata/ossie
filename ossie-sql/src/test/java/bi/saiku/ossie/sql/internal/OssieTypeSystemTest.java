/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.List;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeSystem;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.dialect.MysqlSqlDialect;
import org.apache.calcite.sql.dialect.PostgresqlSqlDialect;
import org.apache.calcite.sql.type.SqlTypeFactoryImpl;
import org.apache.calcite.sql.type.SqlTypeName;
import org.junit.jupiter.api.Test;

/**
 * 38-digit DECIMALs on every supported Calcite version. Calcite 1.42 made {@code
 * RelDataTypeSystemImpl.getMaxNumericPrecision()} final (derived from {@code
 * getMaxPrecision(DECIMAL)}); Calcite 1.41 still reads it directly in type derivation. These tests
 * load the classes and check both the precision accessors and the types Calcite derives with them.
 */
class OssieTypeSystemTest {

    private static final RelDataTypeSystem TYPES = OssieTypeSystem.INSTANCE;
    private static final RelDataTypeFactory FACTORY = new SqlTypeFactoryImpl(TYPES);

    @SuppressWarnings("deprecation") // the accessor Calcite 1.41 itself reads
    private static int maxNumericPrecision(RelDataTypeSystem types) {
        return types.getMaxNumericPrecision();
    }

    private static RelDataType decimal(int precision, int scale) {
        return FACTORY.createSqlType(SqlTypeName.DECIMAL, precision, scale);
    }

    @Test
    void instanceAllows38DigitDecimals() {
        assertEquals(38, TYPES.getMaxPrecision(SqlTypeName.DECIMAL));
        assertEquals(38, maxNumericPrecision(TYPES));
        assertEquals(38, TYPES.getDefaultPrecision(SqlTypeName.DECIMAL));
    }

    @Test
    void instanceKeepsCalciteDefaultsForEverythingElse() {
        RelDataTypeSystem calcite = RelDataTypeSystem.DEFAULT;
        assertEquals(calcite.getMaxScale(SqlTypeName.DECIMAL), TYPES.getMaxScale(SqlTypeName.DECIMAL));
        for (SqlTypeName name : List.of(SqlTypeName.VARCHAR, SqlTypeName.TIMESTAMP, SqlTypeName.BIGINT)) {
            assertEquals(calcite.getMaxPrecision(name), TYPES.getMaxPrecision(name), name.getName());
            assertEquals(calcite.getDefaultPrecision(name), TYPES.getDefaultPrecision(name), name.getName());
        }
        assertEquals(calcite.isSchemaCaseSensitive(), TYPES.isSchemaCaseSensitive());
        assertEquals(calcite.roundingMode(), TYPES.roundingMode());
    }

    @Test
    void decimalTypesAreNotCappedAt19Digits() {
        assertEquals(38, decimal(38, 2).getPrecision());
        // BIGINT * 1.0, the true-division dividend: DECIMAL(19, 0) * DECIMAL(2, 1).
        RelDataType product = TYPES.deriveDecimalMultiplyType(FACTORY, decimal(19, 0), decimal(2, 1));
        assertNotNull(product);
        assertEquals(21, product.getPrecision());
        assertEquals(1, product.getScale());
        RelDataType sum = TYPES.deriveDecimalPlusType(FACTORY, decimal(37, 2), decimal(37, 2));
        assertNotNull(sum);
        assertEquals(38, sum.getPrecision());
        RelDataType widest =
                FACTORY.leastRestrictive(List.of(decimal(30, 2), FACTORY.createSqlType(SqlTypeName.INTEGER)));
        assertNotNull(widest);
        assertEquals(30, widest.getPrecision());
    }

    @Test
    void wideDecimalsRaisesADialectTypeSystemTo38Digits() {
        RelDataTypeSystem postgres = PostgresqlSqlDialect.POSTGRESQL_TYPE_SYSTEM;
        RelDataTypeSystem wide = OssieTypeSystem.wideDecimals(postgres);
        assertEquals(38, wide.getMaxPrecision(SqlTypeName.DECIMAL));
        assertEquals(38, maxNumericPrecision(wide));
        assertEquals(postgres.getDefaultPrecision(SqlTypeName.DECIMAL), wide.getDefaultPrecision(SqlTypeName.DECIMAL));
        assertEquals(postgres.getMaxPrecision(SqlTypeName.VARCHAR), wide.getMaxPrecision(SqlTypeName.VARCHAR));
    }

    @Test
    void wideDecimalsKeepsAWiderLimit() {
        RelDataTypeSystem mysql = MysqlSqlDialect.MYSQL_TYPE_SYSTEM;
        int mysqlMax = mysql.getMaxPrecision(SqlTypeName.DECIMAL);
        assertEquals(mysqlMax, OssieTypeSystem.wideDecimals(mysql).getMaxPrecision(SqlTypeName.DECIMAL));
        assertEquals(mysqlMax, maxNumericPrecision(OssieTypeSystem.wideDecimals(mysql)));
    }

    @Test
    void ossieDialectsLoadWith38DigitDecimals() {
        for (SqlDialect dialect : List.of(OssieSqlDialects.H2, OssieSqlDialects.DUCKDB)) {
            assertEquals(38, dialect.getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL));
            assertEquals(38, maxNumericPrecision(dialect.getTypeSystem()));
        }
        assertSame(TYPES, OssieSqlDialects.H2.getTypeSystem());
    }
}
