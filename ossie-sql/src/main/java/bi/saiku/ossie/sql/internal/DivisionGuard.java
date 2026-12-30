/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlBinaryOperator;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNumericLiteral;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.InferTypes;
import org.apache.calcite.sql.type.OperandTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeFactoryImpl;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;

/**
 * Division on MySQL and DuckDB, written so that it gives Calcite's value or fails where Calcite's
 * value does not exist (see {@link ArithmeticUnparse}).
 *
 * <p>A division {@code a / b} whose divisor is not a non-zero literal is written as
 *
 * <pre>COALESCE((a) OP NULLIF((b), 0), CASE WHEN x IS NOT NULL AND ... THEN &lt;error&gt; END)</pre>
 *
 * <p>where {@code OP} is MySQL's {@code DIV} or DuckDB's {@code //} (both truncate toward zero) when
 * both operands have an integer type, otherwise {@code /}. On MySQL an unsigned operand gives {@code
 * TRUNCATE((a) / NULLIF((b), 0), 0)} instead, as DIV rejects an unsigned dividend whose quotient is
 * negative. The quotient is NULL exactly when
 * {@code a} or {@code b} is NULL or {@code b} is zero, so the second argument, evaluated only then,
 * raises the error when neither operand is NULL: a NULL operand still gives NULL, as in standard
 * SQL. {@code a} and {@code b} are each written once, so nested divisions grow the SQL linearly.
 * The {@code x} are the nullable leaves of {@code a} and {@code b}: an operand built only from
 * {@code + - *}, division, XOR and numeric casts is NULL exactly when one of its leaves is, so
 * {@code (i / j) / j} tests {@code i} and {@code j}, not a copy of {@code i / j}; any other
 * operand is its own leaf. Operands that cannot be NULL need no test.
 *
 * <p>{@code MOD(a, b)} is guarded the same way, as {@code COALESCE(MOD((a), NULLIF((b), 0)), ...)}:
 * MySQL and DuckDB return NULL for a zero divisor where PostgreSQL and H2 raise the error.
 *
 * <p>The error is DuckDB's {@code error('Division by zero')}. MySQL and MariaDB (which share this
 * dialect) have no function that raises an error in a query; {@code ~0 + CHAR_LENGTH('Division by
 * zero')} overflows BIGINT UNSIGNED on both, and the error message quotes the expression, text
 * included: {@code BIGINT UNSIGNED value is out of range in '(~(0) + char_length('Division by
 * zero'))'}. MySQL evaluates it only when it is reached, and does not fold it out of the message in
 * a WHERE (it does fold {@code 'Division by zero' IS NOT NULL} to {@code true}). Every function and
 * operator the guard uses exists in MariaDB as in MySQL. The {@code IF(..., NULL, NULL)} around it
 * is cast to the type of the quotient ({@link #mysqlErrorType}): MariaDB types a COALESCE of a
 * number and an untyped NULL as a string, which MAX, MIN and ORDER BY then compare as text.
 *
 * <p>A guard does not see the condition of a surrounding CASE, FILTER or AND: those are kept
 * around the division by {@link DivisionGuardRules} (CASE and FILTER in aggregates) and by writing
 * the other conjuncts of an AND first ({@link #prepare}).
 */
final class DivisionGuard {

    /** Text every division-by-zero error raised by a guard contains. */
    static final String DIVISION_BY_ZERO = "Division by zero";

    private static final String MYSQL_ERROR = "IF(~0 + CHAR_LENGTH('" + DIVISION_BY_ZERO + "') > 0, NULL, NULL)";

    private static final String DUCKDB_ERROR = "error('" + DIVISION_BY_ZERO + "')";

    /** MySQL's largest DECIMAL precision and scale. */
    private static final int MYSQL_MAX_PRECISION = 65;

    private static final int MYSQL_MAX_SCALE = 30;

    /** The MySQL cast type of a guard whose operand types are not known: any number widens it. */
    private static final String MYSQL_UNKNOWN_TYPE = "SIGNED";

    private static final String MOD = "MOD";

    /** MySQL's {@code TRUNCATE((a) / (b), 0)}: integer division with an unsigned operand. */
    private static final String TRUNCATE = "TRUNCATE";

    /** MySQL's integer division, which truncates toward zero. */
    static final SqlBinaryOperator MYSQL_DIV = integerDivision("DIV");

    /** DuckDB's integer division, which truncates toward zero. */
    static final SqlBinaryOperator DUCKDB_DIV = integerDivision("//");

    private static final Set<SqlTypeName> SIGNED_INTEGERS =
            Set.of(SqlTypeName.TINYINT, SqlTypeName.SMALLINT, SqlTypeName.INTEGER, SqlTypeName.BIGINT);

    private static final GuardedQuotient DUCKDB_GUARDED_QUOTIENT = new GuardedQuotient(DUCKDB_ERROR);

    private DivisionGuard() {}

    /**
     * For {@code prepareUnparse} on MySQL ({@code mysql} true) or DuckDB: rewrites a DIVIDE or MOD
     * call, and moves the operands of an AND or OR that divide after the others.
     */
    static RexNode prepare(RexNode rex, boolean mysql) {
        if (!(rex instanceof RexCall call)) return rex;
        if (call.getKind() == SqlKind.AND || call.getKind() == SqlKind.OR) return dividingOperandsLast(call);
        if (!isDivision(call)) return rex;
        RexNode untyped = mysql ? null : DuckDbUnsignedColumns.untypedDivision(call);
        if (untyped != null) return untyped;
        RexNode dividend = call.getOperands().get(0);
        RexNode divisor = call.getOperands().get(1);
        boolean modulo = call.getKind() == SqlKind.MOD;
        boolean integer = SqlTypeUtil.isIntType(dividend.getType()) && SqlTypeUtil.isIntType(divisor.getType());
        boolean signed = isSignedInteger(dividend.getType()) && isSignedInteger(divisor.getType());
        // MySQL's DIV rejects an unsigned dividend whose quotient is negative: truncate instead
        String integerOperator = !mysql ? "//" : signed ? "DIV" : TRUNCATE;
        if (isNonZeroLiteral(divisor)) {
            if (modulo || !integer) return rex;
            if (integerOperator.equals(TRUNCATE)) {
                return new DivisionCall(call.getType(), new GuardedDivision(TRUNCATE, null), call.getOperands());
            }
            return new DivisionCall(call.getType(), mysql ? MYSQL_DIV : DUCKDB_DIV, call.getOperands());
        }
        Set<RexNode> leaves = new LinkedHashSet<>();
        addNullableLeaves(dividend, leaves);
        addNullableLeaves(divisor, leaves);
        List<RexNode> operands = new ArrayList<>(List.of(dividend, divisor));
        operands.addAll(leaves);
        String operator = modulo ? MOD : integer ? integerOperator : "/";
        String error = mysql ? mysqlError(mysqlErrorType(call.getType())) : DUCKDB_ERROR;
        return new DivisionCall(call.getType(), new GuardedDivision(operator, error), operands);
    }

    /**
     * For DuckDB: {@code quotient}, a form of {@code divide} that is NULL exactly when the dividend
     * or the divisor is NULL or the divisor is zero (NumericUnparse's exact DECIMAL quotient), guarded
     * as {@link #prepare} guards a division: {@code COALESCE(quotient, CASE WHEN x IS NOT NULL AND
     * ... THEN <error> END)}. A non-zero literal divisor needs no guard.
     */
    static RexNode guardQuotient(RexCall divide, RexNode quotient) {
        RexNode divisor = divide.getOperands().get(1);
        if (isNonZeroLiteral(divisor)) return quotient;
        Set<RexNode> leaves = new LinkedHashSet<>();
        addNullableLeaves(divide.getOperands().get(0), leaves);
        addNullableLeaves(divisor, leaves);
        List<RexNode> operands = new ArrayList<>(List.of(quotient));
        operands.addAll(leaves);
        return new DivisionCall(divide.getType(), DUCKDB_GUARDED_QUOTIENT, operands);
    }

    private static final RelDataTypeFactory TYPES = new SqlTypeFactoryImpl(OssieTypeSystem.INSTANCE);

    /**
     * For {@code prepareUnparse} on H2: {@code MOD(a, b)} with {@code b} cast so that it keeps the
     * fraction of {@code a}. H2 gives MOD the type of its divisor, so {@code MOD(2.50, 2)} is
     * {@code MOD(3, 2)} = 1 there, where Calcite and the other warehouses give 0.50. {@code b} is
     * cast to DOUBLE when {@code a} is approximate and {@code b} is not, and to a DECIMAL with
     * {@code b}'s integer digits and {@code a}'s scale when {@code a} has more decimal places.
     */
    static RexNode h2Modulo(RexNode rex) {
        if (!(rex instanceof RexCall call)
                || call.getKind() != SqlKind.MOD
                || call.getOperands().size() != 2) {
            return rex;
        }
        RexNode dividend = call.getOperands().get(0);
        RexNode divisor = call.getOperands().get(1);
        RelDataType a = dividend.getType();
        RelDataType b = divisor.getType();
        RelDataType target = null;
        if (SqlTypeUtil.isApproximateNumeric(a) && !SqlTypeUtil.isApproximateNumeric(b)) {
            target = TYPES.createSqlType(SqlTypeName.DOUBLE);
        } else if (SqlTypeUtil.isExactNumeric(a) && SqlTypeUtil.isExactNumeric(b) && a.getScale() > b.getScale()) {
            int max = TYPES.getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL);
            int scale = a.getScale();
            int precision = Math.min(b.getPrecision() - b.getScale() + scale, max);
            target = TYPES.createSqlType(SqlTypeName.DECIMAL, precision, Math.min(scale, precision));
        }
        if (target == null) return rex;
        RexNode cast = new DivisionCall(
                TYPES.createTypeWithNullability(target, b.isNullable()), SqlStdOperatorTable.CAST, List.of(divisor));
        return new DivisionCall(call.getType(), call.getOperator(), List.of(dividend, cast));
    }

    /**
     * The MySQL error expression, of SQL type {@code type}. It maps onto a typed warehouse error
     * text, {@code WarehouseError.text(engine, message, type)}: DuckDB's {@code error(...)} needs no
     * type.
     */
    private static String mysqlError(String type) {
        return "CAST(" + MYSQL_ERROR + " AS " + type + ")";
    }

    /**
     * The MySQL cast type for a value of Calcite type {@code type}: DOUBLE for an approximate
     * number, DECIMAL(p, s) for a decimal (within MySQL's limits), otherwise SIGNED (BIGINT).
     */
    static String mysqlErrorType(RelDataType type) {
        if (SqlTypeUtil.isApproximateNumeric(type)) return "DOUBLE";
        if (type.getSqlTypeName() == SqlTypeName.DECIMAL) {
            int precision = Math.min(type.getPrecision(), MYSQL_MAX_PRECISION);
            int scale = Math.min(Math.min(type.getScale(), MYSQL_MAX_SCALE), precision);
            return "DECIMAL(" + precision + ", " + scale + ")";
        }
        return MYSQL_UNKNOWN_TYPE;
    }

    /**
     * Guards a division that reached SQL without passing {@link #prepare} (so no operand types or
     * leaves are known: both operands are tested). Returns false, writing nothing, for anything else.
     */
    static boolean unparseUnprepared(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec, boolean mysql) {
        if (!isUnguardedDivision(call)) return false;
        SqlOperator op = call.getOperator();
        String operator = call.getKind() == SqlKind.MOD
                ? MOD
                : op == MYSQL_DIV || op == DUCKDB_DIV ? (mysql ? "DIV" : "//") : "/";
        GuardedDivision guarded = new GuardedDivision(operator, mysql ? mysqlError(MYSQL_UNKNOWN_TYPE) : DUCKDB_ERROR);
        SqlNode dividend = call.operand(0);
        SqlNode divisor = call.operand(1);
        guarded.createCall(call.getParserPosition(), dividend, divisor, dividend, divisor)
                .unparse(writer, leftPrec, rightPrec);
        return true;
    }

    /**
     * An AND or OR whose operands include a division, with the other operands first. MySQL tests them
     * in the order written and stops at the first that decides the result, so {@code i / z <> 99 AND
     * z <> 0} would otherwise divide by zero where PostgreSQL and H2 (which order conjuncts by cost)
     * do not, and {@code i / z > 4 OR z = 0} where MySQL returned rows before division by zero
     * raised an error. AND and OR are commutative, so the result is unchanged.
     */
    private static RexNode dividingOperandsLast(RexCall and) {
        List<RexNode> ordered = new ArrayList<>();
        List<RexNode> dividing = new ArrayList<>();
        for (RexNode conjunct : and.getOperands()) {
            (containsDivision(conjunct) ? dividing : ordered).add(conjunct);
        }
        if (ordered.isEmpty() || dividing.isEmpty()) return and;
        ordered.addAll(dividing);
        if (ordered.equals(and.getOperands())) return and;
        return new DivisionCall(and.getType(), and.getOperator(), ordered);
    }

    private static boolean containsDivision(RexNode node) {
        if (!(node instanceof RexCall call)) return false;
        if (isDivision(call) && !isNonZeroLiteral(call.getOperands().get(1))) return true;
        return call.getOperands().stream().anyMatch(DivisionGuard::containsDivision);
    }

    /** A DIVIDE or MOD call with two operands. */
    private static boolean isDivision(RexCall call) {
        return (call.getKind() == SqlKind.DIVIDE || call.getKind() == SqlKind.MOD)
                && call.getOperands().size() == 2;
    }

    /** A plain division or MOD whose divisor is not a non-zero literal. */
    private static boolean isUnguardedDivision(SqlCall call) {
        SqlOperator op = call.getOperator();
        if (call.operandCount() != 2) return false;
        if (call.getKind() != SqlKind.DIVIDE && call.getKind() != SqlKind.MOD && op != MYSQL_DIV && op != DUCKDB_DIV)
            return false;
        return !(call.operand(1) instanceof SqlNumericLiteral lit
                && lit.getValueAs(BigDecimal.class).signum() != 0);
    }

    private static boolean isSignedInteger(RelDataType type) {
        return SIGNED_INTEGERS.contains(type.getSqlTypeName());
    }

    private static boolean isNonZeroLiteral(RexNode node) {
        if (!(node instanceof RexLiteral lit) || lit.isNull() || !SqlTypeUtil.isNumeric(lit.getType())) return false;
        BigDecimal value = lit.getValueAs(BigDecimal.class);
        return value != null && value.signum() != 0;
    }

    /**
     * Adds to {@code out} the nullable leaves of {@code node}: it is NULL exactly when one of them is.
     */
    private static void addNullableLeaves(RexNode node, Set<RexNode> out) {
        if (!node.getType().isNullable()) return;
        if (node instanceof RexCall call && isNullOnlyFromOperands(call)) {
            for (RexNode operand : call.getOperands()) addNullableLeaves(operand, out);
            return;
        }
        out.add(node);
    }

    /** A call that is NULL if and only if one of its operands is (or that fails). */
    private static boolean isNullOnlyFromOperands(RexCall call) {
        return switch (call.getKind()) {
            case PLUS, MINUS, TIMES, DIVIDE, MOD, MINUS_PREFIX, PLUS_PREFIX, BITXOR -> true;
            case CAST ->
                SqlTypeUtil.isNumeric(call.getType())
                        && SqlTypeUtil.isNumeric(call.getOperands().get(0).getType());
            default -> false;
        };
    }

    private static SqlBinaryOperator integerDivision(String name) {
        return new SqlBinaryOperator(
                name,
                SqlKind.OTHER,
                60,
                true,
                ReturnTypes.ARG0_NULLABLE,
                InferTypes.FIRST_KNOWN,
                OperandTypes.EXACT_NUMERIC_EXACT_NUMERIC);
    }

    /**
     * Operands: the dividend, the divisor, then the leaves that must not be NULL for a zero divisor
     * to raise the error. {@code operator} is an infix division operator or {@code MOD}; {@code
     * error} is the SQL that raises the error, typed like the quotient, or null for a divisor
     * that is a non-zero literal (no guard).
     */
    private static final class GuardedDivision extends SqlSpecialOperator {
        private final String operator;
        private final String error;

        GuardedDivision(String operator, String error) {
            super("GUARDED_DIVISION", SqlKind.OTHER, 100);
            this.operator = operator;
            this.error = error;
        }

        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            if (error == null) {
                quotient(writer, call, false);
                return;
            }
            SqlWriter.Frame coalesce = writer.startFunCall("COALESCE");
            quotient(writer, call, true);
            writer.sep(",", true);
            if (call.operandCount() == 2) {
                writer.literal(error);
            } else {
                writer.keyword("CASE WHEN");
                for (int k = 2; k < call.operandCount(); k++) {
                    if (k > 2) writer.keyword("AND");
                    parenthesized(writer, call.operand(k));
                    writer.keyword("IS NOT NULL");
                }
                writer.keyword("THEN");
                writer.literal(error);
                writer.keyword("END");
            }
            writer.endFunCall(coalesce);
        }

        /**
         * {@code (a) OP (b)}, {@code MOD((a), (b))} or {@code TRUNCATE((a) / (b), 0)}, the divisor
         * in {@code NULLIF(..., 0)} when {@code guarded}.
         */
        private void quotient(SqlWriter writer, SqlCall call, boolean guarded) {
            boolean modulo = operator.equals(MOD);
            boolean truncated = operator.equals(TRUNCATE);
            SqlWriter.Frame outer = modulo || truncated ? writer.startFunCall(operator) : writer.startList("", "");
            SqlWriter.Frame inner = truncated ? writer.startList("", "") : null;
            parenthesized(writer, call.operand(0));
            writer.sep(modulo ? "," : truncated ? "/" : operator);
            if (guarded) {
                SqlWriter.Frame nullif = writer.startFunCall("NULLIF");
                parenthesized(writer, call.operand(1));
                writer.sep(",", true);
                writer.literal("0");
                writer.endFunCall(nullif);
            } else {
                parenthesized(writer, call.operand(1));
            }
            if (inner != null) {
                writer.endList(inner);
                writer.sep(",", true);
                writer.literal("0");
            }
            if (modulo || truncated) {
                writer.endFunCall(outer);
            } else {
                writer.endList(outer);
            }
        }
    }

    /** Operands: a quotient that is NULL for a zero divisor, then the leaves to test as above. */
    private static final class GuardedQuotient extends SqlSpecialOperator {
        private final String error;

        GuardedQuotient(String error) {
            super("GUARDED_QUOTIENT", SqlKind.OTHER, 100);
            this.error = error;
        }

        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            SqlWriter.Frame coalesce = writer.startFunCall("COALESCE");
            call.operand(0).unparse(writer, 0, 0);
            writer.sep(",", true);
            if (call.operandCount() == 1) {
                writer.literal(error);
            } else {
                writer.keyword("CASE WHEN");
                for (int k = 1; k < call.operandCount(); k++) {
                    if (k > 1) writer.keyword("AND");
                    parenthesized(writer, call.operand(k));
                    writer.keyword("IS NOT NULL");
                }
                writer.keyword("THEN");
                writer.literal(error);
                writer.keyword("END");
            }
            writer.endFunCall(coalesce);
        }
    }

    /** Writes {@code operand} in parentheses, so no warehouse precedence splits it. */
    static void parenthesized(SqlWriter writer, SqlNode operand) {
        SqlWriter.Frame frame = writer.startList("(", ")");
        operand.unparse(writer, 0, 0);
        writer.endList(frame);
    }

    /** A call of another operator with the type and operands given, for {@code prepareUnparse}. */
    private static final class DivisionCall extends RexCall {
        DivisionCall(RelDataType type, SqlOperator operator, List<? extends RexNode> operands) {
            super(type, operator, operands);
        }
    }
}
