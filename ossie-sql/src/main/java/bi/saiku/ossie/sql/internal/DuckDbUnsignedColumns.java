/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import org.apache.calcite.adapter.jdbc.JdbcTable;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.sql.SqlAlienSystemTypeNameSpec;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.SqlTypeName;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The Calcite types of a DuckDB table's unsigned integer columns. DuckDB's JDBC driver reports
 * {@code UTINYINT}, {@code USMALLINT}, {@code UINTEGER} and {@code UBIGINT} columns with data type
 * {@code JAVA_OBJECT}, which Calcite reads as {@code ANY}: such a column could not be summed, and
 * Calcite had no integer division for it, so DuckDB divided it exactly. The type name still says
 * which it is. The three narrower types become the signed type that holds every value ({@code
 * SMALLINT}, {@code INTEGER}, {@code BIGINT}); {@code UBIGINT} becomes Calcite's {@code UBIGINT},
 * as MySQL's {@code BIGINT UNSIGNED} does.
 */
final class DuckDbUnsignedColumns {

    private static final Map<String, SqlTypeName> TYPES = Map.of(
            "UTINYINT", SqlTypeName.SMALLINT,
            "USMALLINT", SqlTypeName.INTEGER,
            "UINTEGER", SqlTypeName.BIGINT,
            "UBIGINT", SqlTypeName.UBIGINT);

    /** DuckDB's names of Calcite's unsigned types, which Calcite writes as MySQL's {@code ... UNSIGNED}. */
    private static final Map<SqlTypeName, String> DUCKDB_NAMES = Map.of(
            SqlTypeName.UTINYINT, "UTINYINT",
            SqlTypeName.USMALLINT, "USMALLINT",
            SqlTypeName.UINTEGER, "UINTEGER",
            SqlTypeName.UBIGINT, "UBIGINT");

    private DuckDbUnsignedColumns() {}

    /**
     * For a DuckDB dialect's {@code getCastSpec}: the DuckDB name of an unsigned type (a cast of a
     * literal compared with a {@code UBIGINT} column), or null for any other type.
     */
    static @Nullable SqlNode castSpec(RelDataType type) {
        String name = DUCKDB_NAMES.get(type.getSqlTypeName());
        if (name == null) return null;
        return new SqlDataTypeSpec(
                new SqlAlienSystemTypeNameSpec(name, type.getSqlTypeName(), SqlParserPos.ZERO), SqlParserPos.ZERO);
    }

    /**
     * The Calcite type of each unsigned integer column of {@code table}, by column name; empty if it
     * has none.
     *
     * @throws IllegalStateException if the warehouse's metadata cannot be read
     */
    static Map<String, SqlTypeName> of(DataSource dataSource, JdbcTable table) {
        Map<String, SqlTypeName> types = new HashMap<>();
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData metaData = connection.getMetaData();
            try (ResultSet columns =
                    metaData.getColumns(table.jdbcCatalogName, table.jdbcSchemaName, table.jdbcTableName, null)) {
                while (columns.next()) {
                    String typeName = columns.getString("TYPE_NAME");
                    SqlTypeName type = typeName == null ? null : TYPES.get(typeName.toUpperCase(Locale.ROOT));
                    if (type != null) types.put(columns.getString("COLUMN_NAME"), type);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Could not read the column types of DuckDB table " + table.jdbcTableName + ": " + e.getMessage(),
                    e);
        }
        return Map.copyOf(types);
    }
}
