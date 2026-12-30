/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.util.Map;
import org.apache.calcite.config.CalciteConnectionConfig;
import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.schema.Schema;
import org.apache.calcite.schema.Statistic;
import org.apache.calcite.schema.Statistics;
import org.apache.calcite.schema.TranslatableTable;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.type.SqlTypeName;
import org.junit.jupiter.api.Test;

/** How {@link WarehouseTable} exposes the character columns of each warehouse. */
class WarehouseTableTest {

    private static final RelDataTypeFactory TYPES = new JavaTypeFactoryImpl(OssieTypeSystem.INSTANCE);

    /** A JDBC table with columns {@code s VARCHAR(3)}, {@code c CHAR(5)} and {@code n INTEGER}. */
    private static final TranslatableTable JDBC_TABLE = new TranslatableTable() {
        @Override
        public RelDataType getRowType(RelDataTypeFactory typeFactory) {
            return typeFactory
                    .builder()
                    .add("s", typeFactory.createSqlType(SqlTypeName.VARCHAR, 3))
                    .add("c", typeFactory.createSqlType(SqlTypeName.CHAR, 5))
                    .add("n", typeFactory.createSqlType(SqlTypeName.INTEGER))
                    .build();
        }

        @Override
        public RelNode toRel(RelOptTable.ToRelContext context, RelOptTable relOptTable) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Statistic getStatistic() {
            return Statistics.UNKNOWN;
        }

        @Override
        public Schema.TableType getJdbcTableType() {
            return Schema.TableType.TABLE;
        }

        @Override
        public boolean isRolledUp(String column) {
            return false;
        }

        @Override
        public boolean rolledUpColumnValidInsideAgg(
                String column, SqlCall call, SqlNode parent, CalciteConnectionConfig config) {
            return true;
        }
    };

    @Test
    void duckDbVarcharColumnsHaveTheLongestLength() {
        // DuckDB keeps strings longer than a declared VARCHAR length, so no reported length is trusted
        assertEquals("VARCHAR(65536), CHAR(5), INTEGER", columnTypes(TargetEngine.DUCKDB));
    }

    @Test
    void mySqlCharColumnsAreVarcharOfTheSameLength() {
        assertEquals("VARCHAR(3), VARCHAR(5), INTEGER", columnTypes(TargetEngine.MYSQL));
    }

    @Test
    void otherWarehousesKeepTheirColumnTypes() {
        assertEquals("VARCHAR(3), CHAR(5), INTEGER", columnTypes(TargetEngine.H2));
        assertEquals("VARCHAR(3), CHAR(5), INTEGER", columnTypes(TargetEngine.POSTGRES));
    }

    private static String columnTypes(TargetEngine engine) {
        RelDataType rowType = new WarehouseTable(
                        JDBC_TABLE,
                        engine,
                        Map.of(),
                        new WarehouseDecimals.Cache(),
                        UntypedColumns.NONE,
                        MillisecondTruncation.TemporalColumns.NONE)
                .getRowType(TYPES);
        return String.join(
                ", ",
                rowType.getFieldList().stream()
                        .map(f -> f.getType().getFullTypeString().replace(" NOT NULL", ""))
                        .toList());
    }
}
