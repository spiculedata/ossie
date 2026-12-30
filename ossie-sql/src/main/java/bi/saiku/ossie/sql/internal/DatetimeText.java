/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.util.List;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeSystem;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeFactoryImpl;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * A {@code TIME} or {@code TIMESTAMP} cast to {@code VARCHAR} or {@code CHAR} written so that each
 * warehouse returns Calcite's text: {@code HH:mm:ss} or {@code yyyy-MM-dd HH:mm:ss}, the
 * milliseconds dropped (not rounded) whatever the value's precision. The warehouses' own casts
 * print the fraction ({@code 10:11:12.789} on H2, DuckDB and Postgres, {@code 10:11:12.789000} on
 * MySQL and MariaDB for a {@code TIME(3)} or {@code DATETIME(6)}), and before they kept the
 * milliseconds a string cast had (WarehouseStrings), they rounded the value to whole seconds
 * instead ({@code 10:11:13}).
 *
 * <p>The value is formatted with the warehouse's format function and the result cast to the
 * target type as before, so the target's length applies as it does to any other text (DuckDB does
 * not shorten to a {@code VARCHAR(n)}; see {@code VarcharLength} in #48). The text is the
 * wall-clock value whatever the JVM's or the session's time zone:
 *
 * <ul>
 *   <li>Postgres: {@code TO_CHAR(x, 'YYYY-MM-DD HH24:MI:SS')}, {@code TO_CHAR(x, 'HH24:MI:SS')};
 *   <li>MySQL and MariaDB: {@code DATE_FORMAT(x, '%Y-%m-%d %H:%i:%s')}, {@code TIME_FORMAT(x,
 *       '%H:%i:%s')};
 *   <li>DuckDB: {@code strftime(x, '%Y-%m-%d %H:%M:%S')}, and for a time {@code strftime(DATE
 *       '1970-01-01' + x, '%H:%M:%S')} (DuckDB formats no {@code TIME});
 *   <li>H2: {@code FORMATDATETIME(x, 'yyyy-MM-dd HH:mm:ss', 'en', 'UTC')}, {@code
 *       FORMATDATETIME(x, 'HH:mm:ss', 'en', 'UTC')}; without the zone H2 reads the value in the
 *       session (JVM) zone and moves a time in a daylight-saving gap.
 * </ul>
 */
final class DatetimeText {

    private static final RexBuilder REX = new RexBuilder(new SqlTypeFactoryImpl(RelDataTypeSystem.DEFAULT));

    private DatetimeText() {}

    /**
     * {@code rex} with its operand formatted when it is a cast of a {@code TIME} or {@code
     * TIMESTAMP} to a character type; otherwise {@code rex} itself.
     */
    static RexNode prepare(RexNode rex, TargetEngine engine) {
        if (engine == TargetEngine.OTHER) return rex;
        if (!(rex instanceof RexCall call) || call.getOperator() != SqlStdOperatorTable.CAST) return rex;
        if (call.getOperands().size() != 1 || !SqlTypeFamily.CHARACTER.contains(call.getType())) return rex;
        RexNode value = call.getOperands().get(0);
        SqlTypeName from = value.getType().getSqlTypeName();
        if (from != SqlTypeName.TIME && from != SqlTypeName.TIMESTAMP) return rex;
        RelDataType text = REX.getTypeFactory()
                .createTypeWithNullability(
                        REX.getTypeFactory().createSqlType(SqlTypeName.VARCHAR),
                        value.getType().isNullable());
        RexNode formatted = REX.makeCall(text, new Format(engine, from == SqlTypeName.TIME), List.of(value));
        return REX.makeCall(call.getType(), SqlStdOperatorTable.CAST, List.of(formatted));
    }

    /** The warehouse's formatting of a time ({@code isTime}) or timestamp as Calcite's text. */
    private static final class Format extends SqlFunction {
        private final TargetEngine engine;
        private final boolean isTime;

        Format(TargetEngine engine, boolean isTime) {
            super(
                    "OSSIE_DATETIME_TEXT",
                    SqlKind.OTHER_FUNCTION,
                    ReturnTypes.VARCHAR_NULLABLE,
                    null,
                    OperandTypes.ANY,
                    SqlFunctionCategory.TIMEDATE);
            this.engine = engine;
            this.isTime = isTime;
        }

        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            String function =
                    switch (engine) {
                        case POSTGRES -> "TO_CHAR";
                        case MYSQL -> isTime ? "TIME_FORMAT" : "DATE_FORMAT";
                        case DUCKDB -> "strftime";
                        default -> "FORMATDATETIME";
                    };
            SqlWriter.Frame frame = writer.startFunCall(function);
            if (engine == TargetEngine.DUCKDB && isTime) {
                SqlWriter.Frame sum = writer.startList("(", ")");
                writer.literal("DATE '1970-01-01'");
                writer.sep("+");
                call.operand(0).unparse(writer, 0, 0);
                writer.endList(sum);
            } else {
                call.operand(0).unparse(writer, 0, 0);
            }
            writer.sep(",", true);
            writer.literal("'" + pattern() + "'");
            if (engine == TargetEngine.H2) {
                // Without a zone H2 reads the value as a time in the session (JVM) zone, which moves a
                // time in a daylight-saving gap (02:30 to 03:30); in UTC every wall-clock time exists.
                writer.sep(",", true);
                writer.literal("'en'");
                writer.sep(",", true);
                writer.literal("'UTC'");
            }
            writer.endFunCall(frame);
        }

        private String pattern() {
            return switch (engine) {
                case POSTGRES -> isTime ? "HH24:MI:SS" : "YYYY-MM-DD HH24:MI:SS";
                case MYSQL -> isTime ? "%H:%i:%s" : "%Y-%m-%d %H:%i:%s";
                case DUCKDB -> isTime ? "%H:%M:%S" : "%Y-%m-%d %H:%M:%S";
                default -> isTime ? "HH:mm:ss" : "yyyy-MM-dd HH:mm:ss";
            };
        }
    }
}
