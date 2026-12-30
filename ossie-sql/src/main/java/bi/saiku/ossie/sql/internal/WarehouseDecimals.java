/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.HashMap;
import java.util.Map;
import org.apache.calcite.adapter.jdbc.JdbcTable;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rel.type.RelDataTypeSystem;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * The DECIMAL columns of a warehouse table with the precision the warehouse declares.
 *
 * <p>Calcite's {@code JdbcSchema} reads column types with Calcite's default type system, whose
 * DECIMALs have at most 19 digits, whatever the connection's type system allows: a {@code
 * DECIMAL(30, 2)} column became {@code DECIMAL(19, 2)}, and a {@code numeric} column without a
 * precision (Postgres) {@code DECIMAL(19, 0)}. Calcite then writes that type into the SQL it pushes
 * down wherever it aligns types ({@code COALESCE(c, 0)} became {@code CAST(c AS DECIMAL(19, 2))}),
 * and MySQL clamps a value that does not fit to the largest the type holds ({@code
 * 99999999999999999.99}) without an error, while Postgres rounds a {@code numeric} value to the
 * scale 0 it was given.
 *
 * <p>So the columns Calcite typed with 19 digits are read again from the warehouse's metadata
 * (only those; other tables cost no extra catalog call), and each gets {@code DECIMAL(p, s)} with
 * the warehouse's precision and scale when the connection's type system allows {@code p} digits
 * (38 with {@link OssieTypeSystem}, 19 with Calcite's default type system). A column the connection cannot type
 * exactly is rejected with an error naming it, where pushing it down narrowed would change values
 * without an error:
 *
 * <ul>
 *   <li>a column without a declared precision (Postgres {@code numeric}), whose values have any
 *       scale;
 *   <li>on MySQL and MariaDB, a column with more digits than the connection allows, because their
 *       {@code CAST} clamps;
 *   <li>a column whose scale exceeds the connection's precision.
 * </ul>
 *
 * <p>On other warehouses a column with more digits than the connection allows keeps Calcite's
 * capped type: a value is still read whole, and a cast to the capped type fails on the warehouse
 * (numeric overflow) instead of changing the value.
 */
final class WarehouseDecimals {

    /** The precision Calcite's {@code JdbcSchema} gives every DECIMAL column it had to cap. */
    private static final int CALCITE_JDBC_CAP = RelDataTypeSystem.DEFAULT.getMaxPrecision(SqlTypeName.DECIMAL);

    // Columns of DatabaseMetaData.getColumns.
    private static final int COLUMN_NAME = 4;
    private static final int DATA_TYPE = 5;
    private static final int TYPE_NAME = 6;
    private static final int COLUMN_SIZE = 7;
    private static final int DECIMAL_DIGITS = 9;

    private WarehouseDecimals() {}

    /** A DECIMAL column as the warehouse's metadata declares it; precision 0 when it declares none. */
    record Declared(String typeName, int precision, int scale, boolean hasScale) {}

    /**
     * {@code rowType}, Calcite's row type of {@code table}, with each DECIMAL column that Calcite
     * typed with 19 digits typed as the warehouse declares it.
     *
     * @param castsClamp whether the warehouse's {@code CAST} to a narrower DECIMAL clamps instead of
     *     failing (MySQL, MariaDB)
     * @throws IllegalStateException for a column the connection cannot type exactly (see class docs)
     */
    static RelDataType exact(RelDataType rowType, JdbcTable table, RelDataTypeFactory typeFactory, boolean castsClamp) {
        if (rowType.getFieldList().stream().noneMatch(f -> isCapped(f.getType()))) return rowType;
        Map<String, Declared> declared = declaredDecimals(table);
        RelDataTypeFactory.Builder builder = typeFactory.builder();
        for (RelDataTypeField field : rowType.getFieldList()) {
            RelDataType type = field.getType();
            Declared column = declared.get(field.getName());
            builder.add(
                    field.getName(),
                    isCapped(type) && column != null
                            ? retyped(type, column, table, field.getName(), typeFactory, castsClamp)
                            : type);
        }
        return builder.build();
    }

    private static boolean isCapped(RelDataType type) {
        return type.getSqlTypeName() == SqlTypeName.DECIMAL && type.getPrecision() == CALCITE_JDBC_CAP;
    }

    static RelDataType retyped(
            RelDataType capped,
            Declared column,
            JdbcTable table,
            String name,
            RelDataTypeFactory typeFactory,
            boolean castsClamp) {
        int max = typeFactory.getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL);
        if (column.precision() <= 0 || !column.hasScale()) {
            throw unrepresentable(table, name, column.typeName() + " without a declared precision and scale", max);
        }
        if (column.scale() > max || (castsClamp && column.precision() > max)) {
            throw unrepresentable(
                    table, name, column.typeName() + "(" + column.precision() + ", " + column.scale() + ")", max);
        }
        int precision = Math.min(column.precision(), max);
        RelDataType exact = typeFactory.createSqlType(SqlTypeName.DECIMAL, precision, column.scale());
        return typeFactory.createTypeWithNullability(exact, capped.isNullable());
    }

    /**
     * {@code failure}, Calcite's error typing {@code table}, as the error for its first DECIMAL
     * column without a declared precision when it has one (Calcite 1.41 rejects such a column
     * itself, with a message that names no column); otherwise {@code failure} unchanged.
     */
    static RuntimeException explain(RuntimeException failure, JdbcTable table, RelDataTypeFactory typeFactory) {
        int max = typeFactory.getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL);
        for (Map.Entry<String, Declared> column : declaredDecimals(table).entrySet()) {
            Declared declared = column.getValue();
            if (declared.precision() <= 0 || !declared.hasScale()) {
                IllegalStateException e = unrepresentable(
                        table, column.getKey(), declared.typeName() + " without a declared precision and scale", max);
                e.initCause(failure);
                return e;
            }
        }
        return failure;
    }

    private static IllegalStateException unrepresentable(JdbcTable table, String column, String type, int max) {
        String advice = max < OssieTypeSystem.MAX_DECIMAL_PRECISION
                ? "; a connection with " + OssieSchemaFactory.TYPE_SYSTEM_PROPERTY + "="
                        + OssieSchemaFactory.TYPE_SYSTEM + " allows " + OssieTypeSystem.MAX_DECIMAL_PRECISION
                        + " digits"
                : "";
        return new IllegalStateException("Column " + column + " of warehouse table " + table.jdbcTableName + " is "
                + type + ", which this connection cannot type exactly (DECIMAL has at most " + max
                + " digits here), so its values could change without an error; declare the column as DECIMAL(p, s)"
                + " with p <= " + max + ", or read it through a view that casts it" + advice);
    }

    /** The DECIMAL and NUMERIC columns of {@code table}, by name, from the warehouse's metadata. */
    private static Map<String, Declared> declaredDecimals(JdbcTable table) {
        try (Connection connection = table.jdbcSchema.getDataSource().getConnection();
                ResultSet rs = connection
                        .getMetaData()
                        .getColumns(table.jdbcCatalogName, table.jdbcSchemaName, table.jdbcTableName, null)) {
            Map<String, Declared> columns = new HashMap<>();
            while (rs.next()) {
                int jdbcType = rs.getInt(DATA_TYPE);
                if (jdbcType != Types.DECIMAL && jdbcType != Types.NUMERIC) continue;
                int precision = rs.getInt(COLUMN_SIZE);
                int scale = rs.getInt(DECIMAL_DIGITS);
                boolean hasScale = !rs.wasNull();
                columns.put(
                        rs.getString(COLUMN_NAME), new Declared(rs.getString(TYPE_NAME), precision, scale, hasScale));
            }
            return columns;
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Cannot read the column types of warehouse table " + table.jdbcTableName + ": " + e.getMessage(),
                    e);
        }
    }
}
