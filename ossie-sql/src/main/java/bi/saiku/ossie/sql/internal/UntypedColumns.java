/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import javax.sql.DataSource;
import org.apache.calcite.adapter.jdbc.JdbcTable;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.sql.type.SqlTypeName;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The columns of a warehouse table that Calcite's JDBC adapter types as {@code ANY}: the JDBC type
 * the driver reports has no Calcite type. Calcite then pushes a cast, comparison or arithmetic on
 * such a column down unguarded, and the warehouse applies its own rules for its type: MySQL cast
 * the {@code TEXT} value {@code 'abc'} to the integer 0, where a {@code VARCHAR} column with the
 * same value fails ({@link UntypedColumnUses}).
 *
 * <p>Where a type is known exactly, the column is given it ({@link #typeOf}):
 *
 * <ul>
 *   <li>MySQL and MariaDB {@code TEXT}, {@code MEDIUMTEXT} and {@code LONGTEXT} (and MariaDB's
 *       {@code JSON}, an alias of {@code LONGTEXT}), reported as {@code LONGVARCHAR}, become {@code
 *       VARCHAR} of the reported length, as {@code TINYTEXT} and Postgres's {@code text} already
 *       are. The warehouse compares and casts them as it does {@code VARCHAR}.
 *   <li>MySQL and MariaDB {@code DECIMAL(p, s) UNSIGNED} becomes {@code DECIMAL(p, s)}: it holds
 *       the non-negative values of {@code DECIMAL(p, s)}, and the warehouse computes with it as
 *       with {@code DECIMAL}.
 * </ul>
 *
 * <p>MySQL's own {@code JSON} (reported as {@code LONGVARCHAR} with type name {@code JSON}) is not
 * text: MySQL compares and casts it as JSON ({@code CAST(json AS SIGNED)} reads {@code "7abc"} as
 * 7). It and every other column Calcite types as {@code ANY} stays {@code ANY}: binary large
 * objects, H2's {@code CLOB} (which H2 will not cast to a number), Postgres's {@code json}, {@code
 * uuid} and {@code inet}, MariaDB's {@code UUID} and {@code INET6}, H2's {@code UUID} and {@code ENUM}, DuckDB's
 * {@code UUID}, time zone columns. {@link UntypedColumnUses} refuses the uses whose result the
 * warehouse's type would decide.
 */
final class UntypedColumns {

    private static final Logger log = LoggerFactory.getLogger(UntypedColumns.class);

    /** No column with a known type, and no warehouse type names. */
    static final UntypedColumns NONE = new UntypedColumns(Map.of(), Map.of(), TargetEngine.OTHER);

    private final Map<String, KnownType> knownTypes;
    private final Map<String, String> typeNames;
    private final TargetEngine engine;

    /** A Calcite type for a column the JDBC adapter types as {@code ANY}. */
    record KnownType(SqlTypeName name, int precision, int scale) {}

    private UntypedColumns(Map<String, KnownType> knownTypes, Map<String, String> typeNames, TargetEngine engine) {
        this.knownTypes = knownTypes;
        this.typeNames = typeNames;
        this.engine = engine;
    }

    /** The warehouse whose table these columns are of ({@code OTHER} for {@link #NONE}). */
    TargetEngine engine() {
        return engine;
    }

    /** Whether the columns of {@code engine}'s tables are read for {@link #of}. */
    static boolean typesColumnsOf(TargetEngine engine) {
        return engine != TargetEngine.OTHER;
    }

    /**
     * The known types ({@link #typeOf}) and warehouse type names ({@link #typeName}) of {@code
     * table}'s columns; {@link #NONE} when the warehouse's metadata cannot be read, so every such
     * column stays {@code ANY} and its uses are refused ({@link UntypedColumnUses}).
     */
    static UntypedColumns of(DataSource dataSource, JdbcTable table, TargetEngine engine) {
        Map<String, KnownType> knownTypes = new HashMap<>();
        Map<String, String> typeNames = new HashMap<>();
        try (Connection connection = dataSource.getConnection();
                ResultSet columns = connection
                        .getMetaData()
                        .getColumns(table.jdbcCatalogName, table.jdbcSchemaName, table.jdbcTableName, null)) {
            while (columns.next()) {
                String name = columns.getString("COLUMN_NAME");
                String typeName = columns.getString("TYPE_NAME");
                if (typeName != null) typeNames.put(name, typeName);
                KnownType known = knownType(engine, columns.getInt("DATA_TYPE"), typeName, columns);
                if (known != null) knownTypes.put(name, known);
            }
        } catch (SQLException e) {
            log.warn(
                    "Could not read the column types of warehouse table {}; columns Calcite types as ANY keep"
                            + " that type",
                    table.jdbcTableName,
                    e);
            return NONE;
        }
        return new UntypedColumns(Map.copyOf(knownTypes), Map.copyOf(typeNames), engine);
    }

    private static KnownType knownType(TargetEngine engine, int dataType, String typeName, ResultSet column)
            throws SQLException {
        String upper = typeName == null ? "" : typeName.toUpperCase(Locale.ROOT);
        boolean mysql = engine == TargetEngine.MYSQL;
        if (mysql && dataType == Types.LONGVARCHAR && !upper.equals("JSON")) {
            return new KnownType(SqlTypeName.VARCHAR, length(column), RelDataType.SCALE_NOT_SPECIFIED);
        }
        if (mysql && dataType == Types.DECIMAL && upper.equals("DECIMAL UNSIGNED")) {
            return new KnownType(SqlTypeName.DECIMAL, column.getInt("COLUMN_SIZE"), column.getInt("DECIMAL_DIGITS"));
        }
        return null;
    }

    /** A text column's reported length, or none when the driver reports none. */
    private static int length(ResultSet column) throws SQLException {
        int size = column.getInt("COLUMN_SIZE");
        return column.wasNull() || size <= 0 ? RelDataType.PRECISION_NOT_SPECIFIED : size;
    }

    /**
     * The type of {@code column}, which the JDBC adapter typed as {@code untyped} ({@code ANY}), or
     * null when none is known or the connection has no DECIMAL as wide. A length above the type
     * system's largest is capped there, as the JDBC adapter caps the columns it types.
     */
    RelDataType typeOf(String column, RelDataType untyped, RelDataTypeFactory typeFactory) {
        KnownType known = knownTypes.get(column);
        if (known == null) return null;
        // No DECIMAL the connection has holds the column's values: capping it would change them.
        if (known.name() == SqlTypeName.DECIMAL
                && known.precision() > typeFactory.getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL)) {
            return null;
        }
        RelDataType type;
        if (known.precision() == RelDataType.PRECISION_NOT_SPECIFIED) {
            type = typeFactory.createSqlType(known.name());
        } else if (known.scale() == RelDataType.SCALE_NOT_SPECIFIED) {
            type = typeFactory.createSqlType(known.name(), known.precision());
        } else {
            type = typeFactory.createSqlType(known.name(), known.precision(), known.scale());
        }
        return typeFactory.createTypeWithNullability(type, untyped.isNullable());
    }

    /** Whether some column has a type other than the JDBC adapter's. */
    boolean hasOwnTypes() {
        return !knownTypes.isEmpty() || typeNames.keySet().stream().anyMatch(this::isMistyped);
    }

    /**
     * Whether the JDBC adapter gives {@code column} a type that is not the warehouse's: H2 reports a
     * {@code UUID} as {@code BINARY}, so a UUID compared with its text matched nothing, with no
     * error. Such a column is {@code ANY}, as other warehouses' {@code UUID} columns are.
     */
    boolean isMistyped(String column) {
        return engine == TargetEngine.H2 && "UUID".equalsIgnoreCase(typeNames.get(column));
    }

    /** The warehouse's name for {@code column}'s type, or null when not read. */
    String typeName(String column) {
        return typeNames.get(column);
    }
}
