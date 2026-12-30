/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlDialectFactoryImpl;
import org.apache.calcite.sql.SqlDialects;
import org.apache.calcite.sql.dialect.AnsiSqlDialect;
import org.apache.calcite.sql.dialect.BigQuerySqlDialect;
import org.apache.calcite.sql.dialect.ClickHouseSqlDialect;
import org.apache.calcite.sql.dialect.FireboltSqlDialect;
import org.apache.calcite.sql.dialect.HiveSqlDialect;
import org.apache.calcite.sql.dialect.NetezzaSqlDialect;
import org.apache.calcite.sql.dialect.ParaccelSqlDialect;
import org.apache.calcite.sql.dialect.PhoenixSqlDialect;
import org.apache.calcite.sql.dialect.RedshiftSqlDialect;
import org.apache.calcite.sql.dialect.SnowflakeSqlDialect;
import org.apache.calcite.sql.dialect.SparkSqlDialect;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The pushdown dialect of a warehouse whose JDBC URL does not name an engine Ossie knows, chosen
 * from the database product the driver reports.
 *
 * <p>Calcite's dialects double the quotes in a string literal but write a backslash as it is, which
 * changes the value on an engine that reads backslash escapes. So:
 *
 * <ul>
 *   <li>MySQL and MariaDB, reached through another driver's URL, get {@link OssieMysqlSqlDialect},
 *       which escapes backslashes as the server reads them.
 *   <li>Engines that read backslash escapes, or are not known not to, keep Calcite's dialect but
 *       refuse a literal that contains a backslash, with an error saying so.
 *   <li>Other engines keep Calcite's dialect as it is.
 * </ul>
 */
final class UnrecognisedWarehouse {

    /** Products Calcite has no dialect for whose string literals have no backslash escapes. */
    private static final Set<String> STANDARD_LITERALS = Set.of("TRINO", "DUCKDB", "SQLITE");

    private UnrecognisedWarehouse() {}

    static SqlDialect dialect(DatabaseMetaData metaData) {
        String product = product(metaData);
        if (product.contains("MYSQL") || product.contains("MARIADB")) return OssieMysqlSqlDialect.create(metaData);
        SqlDialect detected = SqlDialectFactoryImpl.INSTANCE.create(metaData);
        Class<?> type = detected.getClass();
        if (type == ClickHouseSqlDialect.class) return rebuilt(detected, metaData, ClickHouse::new);
        if (type == HiveSqlDialect.class) return rebuilt(detected, metaData, Hive::new);
        if (type == SparkSqlDialect.class) return rebuilt(detected, metaData, Spark::new);
        if (type == SnowflakeSqlDialect.class) return rebuilt(detected, metaData, Snowflake::new);
        if (type == RedshiftSqlDialect.class) return rebuilt(detected, metaData, Redshift::new);
        if (type == BigQuerySqlDialect.class) return rebuilt(detected, metaData, BigQuery::new);
        if (type == ParaccelSqlDialect.class) return rebuilt(detected, metaData, Paraccel::new);
        if (type == FireboltSqlDialect.class) return rebuilt(detected, metaData, Firebolt::new);
        if (type == PhoenixSqlDialect.class) return rebuilt(detected, metaData, Phoenix::new);
        if (type == NetezzaSqlDialect.class) return rebuilt(detected, metaData, Netezza::new);
        if (type == AnsiSqlDialect.class && !STANDARD_LITERALS.contains(product)) {
            return rebuilt(detected, metaData, Ansi::new);
        }
        return detected;
    }

    private static SqlDialect rebuilt(
            SqlDialect detected, DatabaseMetaData metaData, Function<SqlDialect.Context, SqlDialect> constructor) {
        return constructor.apply(SqlDialects.createContext(metaData).withDataTypeSystem(detected.getTypeSystem()));
    }

    private static String product(DatabaseMetaData metaData) {
        try {
            return String.valueOf(metaData.getDatabaseProductName()).trim().toUpperCase(Locale.ROOT);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read the warehouse's product name: " + e.getMessage(), e);
        }
    }

    /**
     * {@code value} when it has no backslash.
     *
     * @throws IllegalArgumentException when it has one, which the warehouse could read as an escape
     */
    private static String requireNoBackslash(String value) {
        if (value.indexOf('\\') < 0) return value;
        throw new IllegalArgumentException("A text value with a backslash cannot be sent to this warehouse, which may"
                + " read the backslash as an escape character");
    }

    /** ClickHouse with {@link #requireNoBackslash}. */
    static final class ClickHouse extends ClickHouseSqlDialect {
        public ClickHouse(SqlDialect.Context context) {
            super(context);
        }

        @Override
        public void quoteStringLiteral(StringBuilder buf, @Nullable String charsetName, String val) {
            super.quoteStringLiteral(buf, charsetName, requireNoBackslash(val));
        }
    }

    /** Hive with {@link #requireNoBackslash}. */
    static final class Hive extends HiveSqlDialect {
        public Hive(SqlDialect.Context context) {
            super(context);
        }

        @Override
        public void quoteStringLiteral(StringBuilder buf, @Nullable String charsetName, String val) {
            super.quoteStringLiteral(buf, charsetName, requireNoBackslash(val));
        }
    }

    /** Spark with {@link #requireNoBackslash}. */
    static final class Spark extends SparkSqlDialect {
        public Spark(SqlDialect.Context context) {
            super(context);
        }

        @Override
        public void quoteStringLiteral(StringBuilder buf, @Nullable String charsetName, String val) {
            super.quoteStringLiteral(buf, charsetName, requireNoBackslash(val));
        }
    }

    /** Snowflake with {@link #requireNoBackslash}. */
    static final class Snowflake extends SnowflakeSqlDialect {
        public Snowflake(SqlDialect.Context context) {
            super(context);
        }

        @Override
        public void quoteStringLiteral(StringBuilder buf, @Nullable String charsetName, String val) {
            super.quoteStringLiteral(buf, charsetName, requireNoBackslash(val));
        }
    }

    /** Redshift with {@link #requireNoBackslash}. */
    static final class Redshift extends RedshiftSqlDialect {
        public Redshift(SqlDialect.Context context) {
            super(context);
        }

        @Override
        public void quoteStringLiteral(StringBuilder buf, @Nullable String charsetName, String val) {
            super.quoteStringLiteral(buf, charsetName, requireNoBackslash(val));
        }
    }

    /** BigQuery with {@link #requireNoBackslash}. */
    static final class BigQuery extends BigQuerySqlDialect {
        public BigQuery(SqlDialect.Context context) {
            super(context);
        }

        @Override
        public void quoteStringLiteral(StringBuilder buf, @Nullable String charsetName, String val) {
            super.quoteStringLiteral(buf, charsetName, requireNoBackslash(val));
        }
    }

    /** Paraccel with {@link #requireNoBackslash}. */
    static final class Paraccel extends ParaccelSqlDialect {
        public Paraccel(SqlDialect.Context context) {
            super(context);
        }

        @Override
        public void quoteStringLiteral(StringBuilder buf, @Nullable String charsetName, String val) {
            super.quoteStringLiteral(buf, charsetName, requireNoBackslash(val));
        }
    }

    /** Firebolt with {@link #requireNoBackslash}. */
    static final class Firebolt extends FireboltSqlDialect {
        public Firebolt(SqlDialect.Context context) {
            super(context);
        }

        @Override
        public void quoteStringLiteral(StringBuilder buf, @Nullable String charsetName, String val) {
            super.quoteStringLiteral(buf, charsetName, requireNoBackslash(val));
        }
    }

    /** Phoenix with {@link #requireNoBackslash}. */
    static final class Phoenix extends PhoenixSqlDialect {
        public Phoenix(SqlDialect.Context context) {
            super(context);
        }

        @Override
        public void quoteStringLiteral(StringBuilder buf, @Nullable String charsetName, String val) {
            super.quoteStringLiteral(buf, charsetName, requireNoBackslash(val));
        }
    }

    /** Netezza with {@link #requireNoBackslash}. */
    static final class Netezza extends NetezzaSqlDialect {
        public Netezza(SqlDialect.Context context) {
            super(context);
        }

        @Override
        public void quoteStringLiteral(StringBuilder buf, @Nullable String charsetName, String val) {
            super.quoteStringLiteral(buf, charsetName, requireNoBackslash(val));
        }
    }

    /** Ansi with {@link #requireNoBackslash}. */
    static final class Ansi extends AnsiSqlDialect {
        public Ansi(SqlDialect.Context context) {
            super(context);
        }

        @Override
        public void quoteStringLiteral(StringBuilder buf, @Nullable String charsetName, String val) {
            super.quoteStringLiteral(buf, charsetName, requireNoBackslash(val));
        }
    }
}
