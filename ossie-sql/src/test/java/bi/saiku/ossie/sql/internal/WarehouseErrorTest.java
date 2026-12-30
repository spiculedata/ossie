/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.dialect.MysqlSqlDialect;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.SqlTypeName;
import org.junit.jupiter.api.Test;

class WarehouseErrorTest {

    private static final RelDataTypeFactory TYPES = new JavaTypeFactoryImpl();

    private static String mysql(RelDataType type) {
        SqlParserPos pos = SqlParserPos.ZERO;
        return WarehouseError.function(TargetEngine.MYSQL, type)
                .createCall(pos, SqlLiteral.createCharString("bad ", pos), new SqlIdentifier("s", pos))
                .toSqlString(MysqlSqlDialect.DEFAULT)
                .getSql();
    }

    @Test
    void mysqlErrorKeepsTheTypeOfADatetimeOrDecimalCase() {
        // MySQL and MariaDB type CASE WHEN ... THEN <DATE> ELSE <BIGINT> END as VARCHAR
        String error = "(-9223372036854775807 - CHAR_LENGTH(CONCAT('bad ', `s`)))";
        assertEquals("CAST(" + error + " AS DATE)", mysql(TYPES.createSqlType(SqlTypeName.DATE)));
        assertEquals("CAST(" + error + " AS DATETIME)", mysql(TYPES.createSqlType(SqlTypeName.TIMESTAMP, 0)));
        assertEquals("CAST(" + error + " AS TIME(3))", mysql(TYPES.createSqlType(SqlTypeName.TIME, 3)));
        assertEquals("CAST(" + error + " AS DOUBLE)", mysql(TYPES.createSqlType(SqlTypeName.DOUBLE)));
        assertEquals("CAST(" + error + " AS DECIMAL(12, 4))", mysql(TYPES.createSqlType(SqlTypeName.DECIMAL, 12, 4)));
        assertEquals(error, mysql(TYPES.createSqlType(SqlTypeName.INTEGER)));
    }
}
