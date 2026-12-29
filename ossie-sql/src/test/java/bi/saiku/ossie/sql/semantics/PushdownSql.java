/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import bi.saiku.ossie.sql.internal.OssieTypeSystem;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.rel2sql.RelToSqlConverter;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.schema.SchemaPlus;
import org.apache.calcite.schema.impl.AbstractTable;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.tools.FrameworkConfig;
import org.apache.calcite.tools.Frameworks;
import org.apache.calcite.tools.Planner;

/**
 * Test helper: plans a query over a typed table {@code T} with Calcite's standard operator table
 * (what an {@code OssieEngine} connection uses) and unparses it with a target dialect — i.e. the
 * SQL Calcite's JDBC adapter would push down to that warehouse.
 *
 * <p>Columns: {@code A}, {@code B} INTEGER; {@code X} DOUBLE; {@code DX} DECIMAL(10, 3);
 * {@code D1}, {@code D2} DATE; {@code TS1}, {@code TS2} TIMESTAMP; {@code BI} BIGINT. All
 * nullable. The type system is the engine connection's ({@link OssieTypeSystem}).
 */
final class PushdownSql {

    private PushdownSql() {}

    /** Pushed-down SQL for {@code SELECT <expression> AS R FROM T}. */
    static String select(String expression, SqlDialect dialect) {
        return query("SELECT " + expression + " AS R FROM T", dialect);
    }

    static String query(String sql, SqlDialect dialect) {
        try {
            Planner planner = Frameworks.getPlanner(config());
            SqlNode parsed = planner.parse(sql);
            SqlNode validated = planner.validate(parsed);
            RelNode rel = planner.rel(validated).project();
            return new RelToSqlConverter(dialect)
                    .visitRoot(rel)
                    .asStatement()
                    .toSqlString(dialect)
                    .getSql()
                    .replace('\n', ' ');
        } catch (Exception e) {
            throw new IllegalStateException("Could not plan: " + sql + " — " + e.getMessage(), e);
        }
    }

    private static FrameworkConfig config() {
        SchemaPlus root = Frameworks.createRootSchema(true);
        root.add("T", new AbstractTable() {
            @Override
            public RelDataType getRowType(RelDataTypeFactory f) {
                return f.builder()
                        .add("A", SqlTypeName.INTEGER)
                        .nullable(true)
                        .add("B", SqlTypeName.INTEGER)
                        .nullable(true)
                        .add("X", SqlTypeName.DOUBLE)
                        .nullable(true)
                        .add("DX", f.createSqlType(SqlTypeName.DECIMAL, 10, 3))
                        .nullable(true)
                        .add("D1", SqlTypeName.DATE)
                        .nullable(true)
                        .add("D2", SqlTypeName.DATE)
                        .nullable(true)
                        .add("TS1", SqlTypeName.TIMESTAMP)
                        .nullable(true)
                        .add("TS2", SqlTypeName.TIMESTAMP)
                        .nullable(true)
                        .add("BI", SqlTypeName.BIGINT)
                        .nullable(true)
                        .build();
            }
        });
        return Frameworks.newConfigBuilder()
                .defaultSchema(root)
                .parserConfig(SqlParser.config())
                .typeSystem(OssieTypeSystem.INSTANCE)
                .build();
    }
}
