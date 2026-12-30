/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.calcite.adapter.jdbc.JdbcTable;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Finds the warehouse's DECIMAL columns that have no declared precision (Postgres and H2 {@code
 * NUMERIC}), whose values can have any number of decimal places.
 *
 * <p>Calcite types such a column {@code DECIMAL(19, 0)} and rounds what it is compared with to match:
 * {@code v = 20.5} reached the warehouse as {@code v = 20}. No DECIMAL type describes the column, so
 * a query that reads it fails with an error naming it ({@link UntypedGuard}) where it would
 * otherwise return wrong rows.
 */
final class UndeclaredDecimals {

    /** The size H2 reports for a NUMERIC without a precision. */
    private static final int H2_UNDECLARED_PRECISION = 100_000;

    // Columns of DatabaseMetaData.getColumns.
    private static final int COLUMN_NAME = 4;
    private static final int DATA_TYPE = 5;
    private static final int COLUMN_SIZE = 7;
    private static final int DECIMAL_DIGITS = 9;

    /** The error for each such column, by table; read from the warehouse once per table. */
    private final Map<List<String>, Map<String, String>> tables = new ConcurrentHashMap<>();

    /**
     * The error for each column of {@code table} without a declared precision, by column name. Costs
     * no catalog call when no column has the type Calcite gives such a column.
     */
    Map<String, String> in(RelDataType rowType, JdbcTable table) {
        if (rowType.getFieldList().stream().noneMatch(UndeclaredDecimals::mayBeUndeclared)) return Map.of();
        List<String> key = Arrays.asList(table.jdbcCatalogName, table.jdbcSchemaName, table.jdbcTableName);
        return tables.computeIfAbsent(key, k -> read(table));
    }

    private static boolean mayBeUndeclared(RelDataTypeField field) {
        return field.getType().getSqlTypeName() == SqlTypeName.DECIMAL
                && field.getType().getScale() == 0;
    }

    private static Map<String, String> read(JdbcTable table) {
        try (Connection connection = table.jdbcSchema.getDataSource().getConnection();
                ResultSet rs = connection
                        .getMetaData()
                        .getColumns(table.jdbcCatalogName, table.jdbcSchemaName, table.jdbcTableName, null)) {
            Map<String, String> columns = new LinkedHashMap<>();
            while (rs.next()) {
                String name = rs.getString(COLUMN_NAME);
                int type = rs.getInt(DATA_TYPE);
                int precision = rs.getInt(COLUMN_SIZE);
                rs.getInt(DECIMAL_DIGITS);
                boolean hasScale = !rs.wasNull();
                boolean decimal = type == Types.DECIMAL || type == Types.NUMERIC;
                if (decimal && (precision <= 0 || precision >= H2_UNDECLARED_PRECISION || !hasScale)) {
                    columns.put(name, message(table, name));
                }
            }
            return Map.copyOf(columns);
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Cannot read the column types of warehouse table " + table.jdbcTableName + ": " + e.getMessage(),
                    e);
        }
    }

    private static String message(JdbcTable table, String column) {
        return "Column " + column + " of warehouse table " + table.jdbcTableName
                + " is a NUMERIC without a declared precision and scale, so its values would be rounded without an"
                + " error; declare it as NUMERIC(p, s), or read it through a view that casts it";
    }
}
