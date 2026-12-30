/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexDynamicParam;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Bound DATE, TIME and TIMESTAMP parameters in SQL pushed to the warehouse.
 *
 * <p>Calcite's JDBC adapter binds a parameter of the pushed-down statement with the value Calcite
 * holds. For a value set with {@code setDate}, {@code setTime} or {@code setTimestamp} that is a
 * number: days since 1970-01-01, milliseconds of the day, or milliseconds since 1970-01-01 00:00:00
 * of the wall-clock time. Bound as numbers, PostgreSQL, H2 and DuckDB rejected the comparison, and
 * MySQL compared the column with the number, matching no row for {@code =} and every row for
 * {@code >}. A value set as a {@code java.time} object or a string is held as it is.
 *
 * <p>{@link #prepare} (from each pushdown dialect's {@code prepareUnparse}) writes such a parameter
 * as a cast of text after a comment naming its type ({@code CAST(/* ossie:timestamp *}{@code / ?
 * AS TIMESTAMP(3))}). {@link WarehouseDatetimeBinds} binds the text of the value for a marked
 * parameter ({@link TemporalValues#text}), which involves no time zone. A parameter of a type with
 * fewer than three fractional digits ({@code CAST(? AS TIMESTAMP(0))}) is also truncated to them,
 * as Calcite truncates. A parameter Calcite types as ANY (compared with a time zone or nanosecond
 * column, read at milliseconds) is only marked ({@code /* ossie:any *}{@code / ?}): its value is
 * bound as it is, after {@link TemporalValues#requireUntypedMilliseconds}.
 */
final class DatetimeParameters {

    static final String MARKER = "ossie:";

    private DatetimeParameters() {}

    /** {@code rex} written as described above if it is a datetime parameter; otherwise {@code rex}. */
    static RexNode prepare(TargetEngine engine, RexNode rex) {
        if (!(rex instanceof RexDynamicParam param) || rex instanceof WrittenParam) return rex;
        SqlTypeName type = param.getType().getSqlTypeName();
        if (type == SqlTypeName.ANY) return new Marked(param, new MarkedFunction(engine, type));
        if (type != SqlTypeName.DATE && type != SqlTypeName.TIME && type != SqlTypeName.TIMESTAMP) return rex;
        RexNode marked = new Marked(param, new MarkedFunction(engine, type));
        int precision = param.getType().getPrecision();
        boolean isCoarser = type != SqlTypeName.DATE && precision >= 0 && precision < MillisecondTruncation.MAX_DIGITS;
        return isCoarser ? MillisecondTruncation.truncation(engine, param.getType(), marked, precision) : marked;
    }

    /**
     * Whether SQL written by {@code dialect} marks {@code param}, so that its value is bound as text. A
     * dialect without that step (an unrecognised warehouse's) binds Calcite's number for it.
     */
    static boolean isMarkedBy(SqlDialect dialect, RexDynamicParam param) {
        boolean[] found = {false};
        dialect.prepareUnparse(param).accept(new RexShuttle() {
            @Override
            public RexNode visitCall(RexCall call) {
                if (call instanceof Marked) found[0] = true;
                return super.visitCall(call);
            }
        });
        return found[0];
    }

    /** The marked parameter, with the parameter's type. */
    private static final class Marked extends RexCall {
        Marked(RexDynamicParam param, SqlFunction function) {
            super(param.getType(), function, List.of(new WrittenParam(param)));
        }
    }

    /** A parameter already marked, which {@link #prepare} leaves as it is. */
    private static final class WrittenParam extends RexDynamicParam {
        WrittenParam(RexDynamicParam param) {
            super(param.getType(), param.getIndex());
        }
    }

    /** Writes {@code CAST(/* ossie:type *}{@code / ? AS type)}. */
    private static final class MarkedFunction extends SqlFunction {
        private final TargetEngine engine;
        private final SqlTypeName type;

        MarkedFunction(TargetEngine engine, SqlTypeName type) {
            super(
                    "OSSIE_MARKED_PARAMETER",
                    SqlKind.OTHER_FUNCTION,
                    ReturnTypes.ARG0,
                    null,
                    OperandTypes.ANY,
                    SqlFunctionCategory.TIMEDATE);
            this.engine = engine;
            this.type = type;
        }

        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            if (type == SqlTypeName.ANY) {
                writer.print("/* " + MARKER + "any */ ");
                call.operand(0).unparse(writer, 0, 0);
                return;
            }
            SqlWriter.Frame frame = writer.startFunCall("CAST");
            writer.print("/* " + MARKER + type.getName().toLowerCase(Locale.ROOT) + " */ ");
            call.operand(0).unparse(writer, 0, 0);
            writer.print("AS " + castType());
            writer.endFunCall(frame);
        }

        /** The warehouse type the text is cast to. DuckDB's parser rejects TIME(p) and TIMESTAMP(p). */
        private String castType() {
            return switch (type) {
                case DATE -> "DATE";
                case TIME -> engine == TargetEngine.DUCKDB ? "TIME" : "TIME(3)";
                default ->
                    switch (engine) {
                        case DUCKDB -> "TIMESTAMP";
                        case MYSQL -> "DATETIME(3)";
                        default -> "TIMESTAMP(3)";
                    };
            };
        }
    }

    /**
     * The type each {@code ?} of {@code sql} is marked with, in order; null for an unmarked one.
     * Quoted strings, quoted identifiers and other comments are skipped.
     */
    static List<SqlTypeName> parameterKinds(String sql) {
        List<SqlTypeName> kinds = new ArrayList<>();
        SqlTypeName pending = null;
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"' || c == '`') {
                i = closing(sql, i, c);
                pending = null;
            } else if (sql.startsWith("/*", i)) {
                int end = sql.indexOf("*/", i + 2);
                if (end < 0) break;
                pending = marked(sql.substring(i + 2, end).trim());
                i = end + 2;
            } else if (c == '?') {
                kinds.add(pending);
                pending = null;
                i++;
            } else {
                if (!Character.isWhitespace(c)) pending = null;
                i++;
            }
        }
        return kinds;
    }

    /** The index after the quote that closes the one at {@code start} (a doubled quote is part of it). */
    private static int closing(String sql, int start, char quote) {
        int i = start + 1;
        while (i < sql.length()) {
            if (sql.charAt(i) == quote) {
                if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
                    i += 2;
                    continue;
                }
                return i + 1;
            }
            i++;
        }
        return i;
    }

    private static SqlTypeName marked(String comment) {
        if (!comment.startsWith(MARKER)) return null;
        return switch (comment.substring(MARKER.length())) {
            case "date" -> SqlTypeName.DATE;
            case "time" -> SqlTypeName.TIME;
            case "timestamp" -> SqlTypeName.TIMESTAMP;
            case "any" -> SqlTypeName.ANY;
            default -> null;
        };
    }
}
