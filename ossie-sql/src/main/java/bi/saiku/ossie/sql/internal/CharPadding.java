/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlBasicTypeNameSpec;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * Keeps the trailing pad of CHAR(n) values inside expressions, as Calcite and standard SQL do: a
 * CHAR(5) {@code 'ab'} is {@code 'ab   '}, so {@code c || '|'} is {@code 'ab   |'}, {@code
 * CHAR_LENGTH(c)} is 5, and {@code CAST(s AS CHAR(2))} of {@code 'abc'} is {@code 'ab'}.
 *
 * <p>Calcite types such an expression from its CHAR operands and pads the value it reads back to
 * that type's length. Warehouses drop the pad first: Postgres converts a bpchar to text, without
 * the pad, when it reaches a text function, {@code ||}, a CASE or a cast to VARCHAR; MySQL and
 * DuckDB do not pad a {@code CAST(x AS CHAR(n))}. The pad then came back in the wrong place ({@code
 * 'ab|   '}) or not at all.
 *
 * <ul>
 *   <li>{@link #prepare} (the dialects' {@code prepareUnparse}, where types are known): every
 *       non-literal CHAR(n) operand of a call becomes {@code RPAD(operand, n, ' ')}, a padded
 *       character string on every warehouse. Comparisons, {@code IS [NOT] NULL} and {@code IN} keep
 *       their operands: Postgres compares bpchar values pad-insensitively, as Calcite does.
 *   <li>{@link #writeDuckDbCast}: DuckDB ignores the length of CHAR(n), so {@code CAST(x AS
 *       CHAR(n))} is written {@code RPAD(CAST(x AS VARCHAR), n, ' ')}, which pads and truncates.
 * </ul>
 *
 * <p>A CHAR column only has a pad where the warehouse stores one (H2, Postgres). MySQL CHAR columns
 * are exposed as VARCHAR ({@link ModelTablesJdbcSchema}), and DuckDB has no CHAR type.
 */
final class CharPadding {

    private static final SqlParserPos POS = SqlParserPos.ZERO;

    private static final RexBuilder REX = new RexBuilder(new JavaTypeFactoryImpl());

    /** Calls whose operands keep their CHAR type. */
    private static final Set<SqlKind> KEEP_OPERANDS = EnumSet.of(
            SqlKind.EQUALS,
            SqlKind.NOT_EQUALS,
            SqlKind.LESS_THAN,
            SqlKind.LESS_THAN_OR_EQUAL,
            SqlKind.GREATER_THAN,
            SqlKind.GREATER_THAN_OR_EQUAL,
            SqlKind.IS_DISTINCT_FROM,
            SqlKind.IS_NOT_DISTINCT_FROM,
            SqlKind.SEARCH,
            SqlKind.IN,
            SqlKind.NOT_IN,
            SqlKind.BETWEEN,
            SqlKind.IS_NULL,
            SqlKind.IS_NOT_NULL);

    /** {@code RPAD(value, length, pad)}; written as a plain function call on every warehouse. */
    static final SqlFunction RPAD = new SqlFunction(
            "RPAD",
            SqlKind.OTHER_FUNCTION,
            ReturnTypes.ARG0_NULLABLE,
            null,
            OperandTypes.VARIADIC,
            SqlFunctionCategory.STRING);

    private CharPadding() {}

    /**
     * {@code rex} with each non-literal CHAR(n) operand padded to n, when it is a plain call other
     * than a comparison; otherwise {@code rex} itself.
     */
    static RexNode prepare(RexNode rex) {
        if (rex.getClass() != RexCall.class) return rex;
        RexCall call = (RexCall) rex;
        if (call.getOperator() == RPAD || call.getOperator() == CharComparison.RTRIM) return rex;
        if (KEEP_OPERANDS.contains(call.getKind())) return rex;
        List<RexNode> operands = new ArrayList<>(call.getOperands());
        boolean changed = false;
        for (int i = 0; i < operands.size(); i++) {
            RexNode operand = operands.get(i);
            if (isPaddedChar(operand)) {
                operands.set(i, padded(operand));
                changed = true;
            }
        }
        return changed ? call.clone(call.getType(), operands) : rex;
    }

    private static boolean isPaddedChar(RexNode operand) {
        RelDataType type = operand.getType();
        return !(operand instanceof RexLiteral) && type.getSqlTypeName() == SqlTypeName.CHAR && type.getPrecision() > 0;
    }

    private static RexNode padded(RexNode operand) {
        RelDataType type = operand.getType();
        RexNode length = REX.makeExactLiteral(BigDecimal.valueOf(type.getPrecision()));
        return REX.makeCall(type, RPAD, List.of(operand, length, REX.makeLiteral(" ")));
    }

    /**
     * Writes {@code call} as {@code RPAD(CAST(x AS VARCHAR), n, ' ')} when it is a cast to CHAR(n),
     * for DuckDB.
     *
     * @return whether {@code call} was written; when false the caller writes it as usual
     */
    static boolean writeDuckDbCast(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
        if (call.getKind() != SqlKind.CAST || call.operandCount() != 2) return false;
        if (!(call.operand(1) instanceof SqlDataTypeSpec spec)) return false;
        if (!(spec.getTypeNameSpec() instanceof SqlBasicTypeNameSpec typeName)) return false;
        if (!"CHAR".equalsIgnoreCase(typeName.getTypeName().getSimple()) || typeName.getPrecision() <= 0) return false;
        SqlDataTypeSpec varchar = new SqlDataTypeSpec(new SqlBasicTypeNameSpec(SqlTypeName.VARCHAR, POS), POS);
        SqlNode text = SqlStdOperatorTable.CAST.createCall(POS, call.operand(0), varchar);
        SqlNode length = SqlLiteral.createExactNumeric(String.valueOf(typeName.getPrecision()), POS);
        RPAD.createCall(POS, text, length, SqlLiteral.createCharString(" ", POS))
                .unparse(writer, leftPrec, rightPrec);
        return true;
    }
}
