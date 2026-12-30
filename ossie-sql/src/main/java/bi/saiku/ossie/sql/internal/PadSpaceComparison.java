/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import java.util.List;
import org.apache.calcite.jdbc.JavaTypeFactoryImpl;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlFunctionCategory;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.util.NlsString;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Makes trailing characters count when MySQL or MariaDB compares two strings, as in Calcite. A PAD
 * SPACE collation (every MariaDB default, MySQL's {@code utf8mb4_bin} and its pre-8.0 collations)
 * compares strings as if the shorter were padded with spaces, so {@code v = 'abc'} also holds for
 * {@code 'abc  '}, and {@code 'abc'} + TAB sorts below {@code 'abc'}.
 *
 * <ul>
 *   <li>{@code =}, {@code <>} and {@code IS [NOT] DISTINCT FROM} get the lengths as a tie-break:
 *       {@code a = b AND CHAR_LENGTH(a) = CHAR_LENGTH(b)}.
 *   <li>{@code <}, {@code <=}, {@code >} and {@code >=} decide by length when one string's bytes
 *       begin the other's (Calcite's rule: a proper prefix is smaller), and by the collation
 *       otherwise: {@code CASE WHEN INSTR(CAST(b AS BINARY), CAST(a AS BINARY)) = 1 OR INSTR(CAST(a
 *       AS BINARY), CAST(b AS BINARY)) = 1 THEN CHAR_LENGTH(a) < CHAR_LENGTH(b) ELSE a < b END}. So a
 *       case- or accent-insensitive collation still orders {@code 'ß'} and {@code 'ss'}, or {@code
 *       'Abc '} and {@code 'abc'}, as it does without this rewrite. The bytes are compared as
 *       UTF-8 ({@code CAST(CONVERT(a USING utf8mb4) AS BINARY)}), so a latin1 column is compared on
 *       characters too. Against a literal of printable ASCII the comparison also keeps a plain range
 *       on the other operand, so MySQL can still read an index range; against another literal or a
 *       column it reads the whole index.
 *   <li>An IN list or range over strings is expanded into comparisons first.
 * </ul>
 *
 * <p>Grouping, {@code DISTINCT}, {@code UNION} and joins evaluated by the warehouse, and every
 * comparison of strings that are not a prefix of one another, follow the column's collation: its
 * case, accent and pad rules (MySQL 8.4's default {@code utf8mb4_0900_ai_ci} takes {@code 'abc'} and
 * {@code 'ABC'}, or {@code 'e'} and {@code 'é'}, as one value).
 */
final class PadSpaceComparison {

    private static final RexBuilder REX = new RexBuilder(new JavaTypeFactoryImpl());

    private static final SqlFunction INSTR = new SqlFunction(
            "INSTR",
            SqlKind.OTHER_FUNCTION,
            ReturnTypes.INTEGER_NULLABLE,
            null,
            OperandTypes.ANY_ANY,
            SqlFunctionCategory.STRING);

    /**
     * {@code CAST(CONVERT(value USING utf8mb4) AS BINARY)}: the string's characters as UTF-8 bytes,
     * whatever the column's character set, compared without collation.
     */
    private static final SqlFunction BINARY =
            new SqlFunction(
                    "CAST",
                    SqlKind.OTHER_FUNCTION,
                    ReturnTypes.ARG0,
                    null,
                    OperandTypes.ANY,
                    SqlFunctionCategory.STRING) {
                @Override
                public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
                    SqlWriter.Frame cast = writer.startFunCall("CAST");
                    SqlWriter.Frame convert = writer.startFunCall("CONVERT");
                    call.operand(0).unparse(writer, 0, 0);
                    writer.sep("USING");
                    writer.keyword("utf8mb4");
                    writer.endFunCall(convert);
                    writer.sep("AS");
                    writer.keyword("BINARY");
                    writer.endFunCall(cast);
                }
            };

    private PadSpaceComparison() {}

    /** {@code rex} with trailing spaces counted, when it compares two strings; else {@code rex}. */
    static RexNode prepare(RexNode rex) {
        if (rex.getClass() != RexCall.class) return rex;
        RexCall call = (RexCall) rex;
        if (call.getKind() == SqlKind.SEARCH) {
            return isString(call.getOperands().get(0)) ? RexUtil.expandSearch(REX, null, call) : rex;
        }
        if (call.getOperands().size() != 2) return rex;
        RexNode a = call.getOperands().get(0);
        RexNode b = call.getOperands().get(1);
        if (!isString(a) || !isString(b)) return rex;
        return switch (call.getKind()) {
            case EQUALS -> and(same(call, SqlStdOperatorTable.EQUALS, a, b), lengths(SqlStdOperatorTable.EQUALS, a, b));
            case NOT_EQUALS ->
                or(same(call, SqlStdOperatorTable.NOT_EQUALS, a, b), lengths(SqlStdOperatorTable.NOT_EQUALS, a, b));
            case LESS_THAN, LESS_THAN_OR_EQUAL, GREATER_THAN, GREATER_THAN_OR_EQUAL -> ordered(call, a, b);
            case IS_NOT_DISTINCT_FROM ->
                and(same(call, call.getOperator(), a, b), or(isNull(a), lengths(SqlStdOperatorTable.EQUALS, a, b)));
            case IS_DISTINCT_FROM ->
                or(
                        same(call, call.getOperator(), a, b),
                        and(
                                REX.makeCall(SqlStdOperatorTable.IS_NOT_NULL, a),
                                lengths(SqlStdOperatorTable.NOT_EQUALS, a, b)));
            default -> rex;
        };
    }

    /**
     * By length when one string's bytes begin the other's, else by the collation; against a literal,
     * also within a plain range on the other operand (see {@link #range}).
     */
    private static RexNode ordered(RexCall call, RexNode a, RexNode b) {
        RexNode prefix = or(begins(b, a), begins(a, b));
        RexNode byLength = lengths(call.getOperator(), a, b);
        RexNode collated = same(call, call.getOperator(), a, b);
        RexNode decided = REX.makeCall(call.getType(), SqlStdOperatorTable.CASE, List.of(prefix, byLength, collated));
        RexNode range = b instanceof RexLiteral literal
                ? range(call, call.getKind(), a, literal)
                : a instanceof RexLiteral literal ? range(call, call.getKind().reverse(), b, literal) : null;
        return range == null ? decided : and(range, decided);
    }

    /**
     * A range, as the collation compares, holding every row that {@code value kind literal} keeps,
     * which MySQL can read from an index on {@code value}; null if there is none to give. Only for a
     * literal of printable ASCII characters (0x20 to 0x7E), each of which every MySQL and MariaDB
     * collation sorts at or above a space, and the same in every character set:
     *
     * <ul>
     *   <li>{@code value <= literal} for {@code <} and {@code <=}: a string the collation puts below
     *       the literal, or a prefix of it (the literal's other characters sort at or above the
     *       spaces it is padded with).
     *   <li>{@code value >= start} for {@code >} and {@code >=}, {@code start} being the literal
     *       without trailing spaces and without its last other character {@code c}: a string the
     *       collation puts above the literal (which is above {@code start}), or one the literal
     *       begins, which continues {@code start} with {@code c}, above a space, even when a TAB
     *       follows.
     * </ul>
     */
    private static @Nullable RexNode range(RexCall call, SqlKind kind, RexNode value, RexLiteral literal) {
        NlsString nls = literal.getValueAs(NlsString.class);
        if (nls == null || !printableAscii(nls.getValue())) return null;
        String text = nls.getValue();
        return switch (kind) {
            case LESS_THAN, LESS_THAN_OR_EQUAL -> same(call, SqlStdOperatorTable.LESS_THAN_OR_EQUAL, value, literal);
            case GREATER_THAN, GREATER_THAN_OR_EQUAL -> {
                String trimmed = text.replaceAll(" +$", "");
                if (trimmed.length() < 2) yield null;
                NlsString start = new NlsString(
                        trimmed.substring(0, trimmed.length() - 1), nls.getCharsetName(), nls.getCollation());
                yield same(call, SqlStdOperatorTable.GREATER_THAN_OR_EQUAL, value, REX.makeCharLiteral(start));
            }
            default -> null;
        };
    }

    private static boolean printableAscii(String text) {
        return text.chars().allMatch(ch -> ch >= ' ' && ch <= '~');
    }

    /** {@code INSTR(CAST(value AS BINARY), CAST(start AS BINARY)) = 1}. */
    private static RexNode begins(RexNode value, RexNode start) {
        RelDataType integer = REX.getTypeFactory().createSqlType(SqlTypeName.INTEGER);
        RexNode position = REX.makeCall(integer, INSTR, List.of(binary(value), binary(start)));
        return REX.makeCall(SqlStdOperatorTable.EQUALS, position, REX.makeExactLiteral(BigDecimal.ONE));
    }

    private static RexNode binary(RexNode value) {
        RelDataType varbinary = REX.getTypeFactory().createSqlType(SqlTypeName.VARBINARY);
        return REX.makeCall(varbinary, BINARY, List.of(value));
    }

    /** {@code a op b} as the collation compares them; not rewritten again. */
    private static RexNode same(RexCall call, SqlOperator op, RexNode a, RexNode b) {
        return new Collated(call.getType(), op, List.of(a, b));
    }

    private static RexNode lengths(SqlOperator op, RexNode a, RexNode b) {
        return REX.makeCall(
                op, REX.makeCall(SqlStdOperatorTable.CHAR_LENGTH, a), REX.makeCall(SqlStdOperatorTable.CHAR_LENGTH, b));
    }

    private static RexNode isNull(RexNode a) {
        return REX.makeCall(SqlStdOperatorTable.IS_NULL, a);
    }

    private static RexNode and(RexNode x, RexNode y) {
        return REX.makeCall(SqlStdOperatorTable.AND, x, y);
    }

    private static RexNode or(RexNode x, RexNode y) {
        return REX.makeCall(SqlStdOperatorTable.OR, x, y);
    }

    private static boolean isString(RexNode node) {
        RelDataType type = node.getType();
        return SqlTypeFamily.CHARACTER.contains(type) && type.getSqlTypeName() != SqlTypeName.ANY;
    }

    /** A comparison already written with the tie-break around it. */
    private static final class Collated extends RexCall {
        Collated(RelDataType type, SqlOperator op, List<RexNode> operands) {
            super(type, op, operands);
        }
    }
}
