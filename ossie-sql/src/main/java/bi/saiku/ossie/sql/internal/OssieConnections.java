/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.SemanticModel;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Properties;
import org.apache.calcite.jdbc.CalciteConnection;
import org.apache.calcite.jdbc.CalciteSchema;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlDialectFactory;
import org.apache.commons.dbcp2.BasicDataSource;

/**
 * The warehouse side of one {@link bi.saiku.ossie.sql.OssieEngine}: a connection pool the engine
 * owns, and one {@link OssieSchema} plus hidden warehouse sub-schema built on first use and
 * attached to every Calcite connection the engine opens. Sharing the schemas means the warehouse
 * catalog (which tables exist, their columns) is read once per engine instead of once per query;
 * {@link #close()} closes the pool, so the engine leaves no warehouse connections behind. The pool
 * keeps Calcite's size defaults (up to 8 connections), waits at most {@link
 * #MAX_WAIT_FOR_CONNECTION} for a free one, and closes connections idle for {@link #MAX_IDLE}.
 *
 * <p>Catalog metadata is therefore fixed for the engine's lifetime: build a new engine to pick up
 * warehouse schema changes.
 */
public final class OssieConnections implements AutoCloseable {

    /** Longest wait for a free pooled connection before a query fails, instead of hanging. */
    static final Duration MAX_WAIT_FOR_CONNECTION = Duration.ofSeconds(30);

    /** How often the pool checks for idle connections to close. */
    static final Duration IDLE_EVICTION_INTERVAL = Duration.ofMinutes(1);

    /** Idle time after which a pooled warehouse connection is closed. */
    static final Duration MAX_IDLE = Duration.ofMinutes(5);

    private final SemanticModel model;
    private final String documentVersion;
    private final String jdbcUrl;
    private final BasicDataSource pool;

    /** Built on the first connection, so building an engine never reaches the warehouse. */
    private Schemas schemas;

    private boolean closed;

    private record Schemas(ModelTablesJdbcSchema warehouse, OssieSchema ossie) {}

    static {
        OssieAutoJoinRule.installPlannerHook();
        ReadOnlyTables.install();
        UntypedGuard.install();
        ExactComparisons.install();
        UntypedColumnUses.install();
        ParameterFit.install();
        InListConversion.install();
        LiteralTimeTruncation.install();
        SubMillisecondLiterals.install();
        RowValueInRewrite.install();
        SubQueryFilters.install();
    }

    /**
     * @param documentVersion the Ossie document's {@code version}
     * @param user warehouse user, or null
     * @param password warehouse password, or null
     */
    public OssieConnections(SemanticModel model, String documentVersion, String jdbcUrl, String user, String password) {
        this(model, documentVersion, jdbcUrl, user, password, null);
    }

    /**
     * @param documentVersion the Ossie document's {@code version}
     * @param user warehouse user, or null for {@code driverProperties}' {@code user}
     * @param password warehouse password, or null for {@code driverProperties}' {@code password}
     * @param driverProperties properties the warehouse driver gets on every connection, or null
     */
    public OssieConnections(
            SemanticModel model,
            String documentVersion,
            String jdbcUrl,
            String user,
            String password,
            Properties driverProperties) {
        this.model = model;
        this.documentVersion = documentVersion;
        this.jdbcUrl = jdbcUrl;
        this.pool = new BasicDataSource();
        pool.setUrl(jdbcUrl);
        Properties driver = driverProperties == null ? new Properties() : driverProperties;
        pool.setUsername(user != null ? user : driver.getProperty("user"));
        pool.setPassword(password != null ? password : driver.getProperty("password"));
        for (String name : driver.stringPropertyNames()) {
            if (!name.equals("user") && !name.equals("password"))
                pool.addConnectionProperty(name, driver.getProperty(name));
        }
        pool.setMaxWait(MAX_WAIT_FOR_CONNECTION);
        pool.setDurationBetweenEvictionRuns(IDLE_EVICTION_INTERVAL);
        pool.setMinEvictableIdle(MAX_IDLE);
    }

    /** Name of the hidden sub-schema holding the warehouse tables the model reads. */
    public static String warehouseSchemaName(String modelName) {
        return "__" + modelName + "_jdbc";
    }

    /**
     * A new Calcite connection with the model's schema as its default schema and the warehouse
     * sub-schema beside it. Its prepared statements reject a time or timestamp parameter with more
     * than milliseconds ({@link MillisecondParameters}).
     *
     * @param calciteProperties Calcite connection properties (case sensitivity, type system)
     * @throws SQLException when this is closed or the warehouse can't be reached
     */
    public Connection connect(Properties calciteProperties) throws SQLException {
        Schemas shared = schemas();
        Connection connection = DriverManager.getConnection("jdbc:calcite:", calciteProperties);
        try {
            CalciteConnection calcite = connection.unwrap(CalciteConnection.class);
            SchemaPlus root = calcite.getRootSchema();
            root.add(warehouseSchemaName(model.getName()), shared.warehouse());
            root.add(model.getName(), shared.ossie());
            calcite.setSchema(model.getName());
            return MillisecondParameters.wrap(connection);
        } catch (SQLException | RuntimeException e) {
            connection.close();
            throw e;
        }
    }

    private synchronized Schemas schemas() throws SQLException {
        if (closed) throw new SQLException("OssieEngine is closed");
        if (schemas == null) schemas = buildSchemas();
        return schemas;
    }

    private Schemas buildSchemas() throws SQLException {
        String warehouseName = warehouseSchemaName(model.getName());
        // Calcite only uses the parent to address the sub-schema by name from generated code,
        // relative to each connection's root, so a detached root serves every connection.
        SchemaPlus detachedRoot = CalciteSchema.createRootSchema(false).plus();
        ModelTablesJdbcSchema warehouse = ModelTablesJdbcSchema.create(
                detachedRoot,
                warehouseName,
                WarehouseDatetimeBinds.wrap(DuckDbTimestampTzReads.wrapIfDuckDb(pool, jdbcUrl)),
                dialect(),
                model,
                documentVersion,
                TargetEngine.fromJdbcUrl(jdbcUrl));
        OssieSchema ossie =
                new OssieSchema(model, warehouse, warehouseName, documentVersion, TargetEngine.fromJdbcUrl(jdbcUrl));
        ossie.bindSchemaName(model.getName());
        return new Schemas(warehouse, ossie);
    }

    private SqlDialect dialect() throws SQLException {
        SqlDialectFactory factory = OssieSqlDialects.forJdbcUrl(jdbcUrl, documentVersion);
        try (Connection connection = pool.getConnection()) {
            return factory.create(connection.getMetaData());
        }
    }

    /** Closes the pool: idle warehouse connections now, borrowed ones as they are returned. */
    @Override
    public synchronized void close() throws SQLException {
        if (closed) return;
        closed = true;
        schemas = null;
        pool.close();
    }
}
