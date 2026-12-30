/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.Map;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Warehouse columns of an unsigned integer type (MySQL's and MariaDB's {@code ... UNSIGNED}), typed
 * so that Calcite never handles them as unsigned. Calcite holds an unsigned value it computes
 * itself (under an {@code ORDER BY} on a column not selected, say) as an unsigned Java number and
 * hands it to the JDBC result as a signed one: a {@code BIGINT UNSIGNED} of 2^63 or more came back
 * negative (2^64 - 1 as -1), and a NULL {@code INT UNSIGNED} as 0.
 *
 * <ul>
 *   <li>{@code TINYINT}, {@code SMALLINT} and {@code INT UNSIGNED} become the signed type that holds
 *       every value: SMALLINT, INTEGER, BIGINT.
 *   <li>{@code BIGINT UNSIGNED} becomes DECIMAL(20, 0), so every value is exact. Documents of every
 *       version have the 38-digit DECIMAL of {@link OssieTypeSystem}, which {@link WarehouseTable}
 *       requires before it reads a row type.
 * </ul>
 */
final class UnsignedColumns {

    private static final Map<SqlTypeName, SqlTypeName> SIGNED = Map.of(
            SqlTypeName.UTINYINT, SqlTypeName.SMALLINT,
            SqlTypeName.USMALLINT, SqlTypeName.INTEGER,
            SqlTypeName.UINTEGER, SqlTypeName.BIGINT);

    /** Digits of the largest BIGINT UNSIGNED value, 2^64 - 1. */
    private static final int UNSIGNED_BIGINT_DIGITS = 20;

    private UnsignedColumns() {}

    /** {@code rowType} with its unsigned columns retyped, or {@code rowType} if it has none. */
    static RelDataType signed(RelDataType rowType, RelDataTypeFactory typeFactory) {
        if (rowType.getFieldList().stream().noneMatch(f -> isUnsigned(f.getType()))) return rowType;
        RelDataTypeFactory.Builder builder = typeFactory.builder();
        for (RelDataTypeField field : rowType.getFieldList()) {
            builder.add(field.getName(), signedType(field.getType(), typeFactory));
        }
        return builder.build();
    }

    private static boolean isUnsigned(RelDataType type) {
        return SIGNED.containsKey(type.getSqlTypeName()) || type.getSqlTypeName() == SqlTypeName.UBIGINT;
    }

    private static RelDataType signedType(RelDataType type, RelDataTypeFactory typeFactory) {
        SqlTypeName name = type.getSqlTypeName();
        RelDataType signed;
        if (SIGNED.containsKey(name)) {
            signed = typeFactory.createSqlType(SIGNED.get(name));
        } else if (name == SqlTypeName.UBIGINT) {
            signed = typeFactory.createSqlType(SqlTypeName.DECIMAL, UNSIGNED_BIGINT_DIGITS, 0);
        } else {
            return type;
        }
        return typeFactory.createTypeWithNullability(signed, type.isNullable());
    }
}
