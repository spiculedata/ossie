/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlJoin;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.util.SqlShuttle;

/**
 * Rewrites a row-value {@code IN} / {@code NOT IN} subquery, {@code (a, b) [NOT] IN (SELECT c, d
 * ...)}, so that it follows SQL's three-valued logic when a compared column is NULL.
 *
 * <p>The row comparison {@code (a, b) = (c, d)} is FALSE as soon as one pair of non-null values
 * differs, UNKNOWN if no pair differs but one value is NULL, and TRUE if every pair is equal.
 * Calcite's {@code SubQueryRemoveRule} instead returns UNKNOWN whenever any column of the left row
 * is NULL. So {@code NOT IN} dropped a row whose NULL column did not matter because another column
 * already differed from every subquery row, and {@code IN} as a value gave NULL for FALSE, with no
 * error (checked on Calcite 1.41 and 1.42 without Ossie). Single-column {@code IN} is right and is
 * left alone, as are IN lists of values, which Calcite expands to {@code OR} / {@code AND}.
 *
 * <p>With {@code q} the subquery, aliased {@code q(c0, c1, ...)}:
 *
 * <ul>
 *   <li>{@code (a, b) IN q} as a value becomes {@code CASE WHEN EXISTS (SELECT 1 FROM q WHERE a =
 *       c0 AND b = c1) THEN TRUE WHEN EXISTS (SELECT 1 FROM q WHERE (a = c0 OR a IS NULL OR c0 IS
 *       NULL) AND (b = c1 OR b IS NULL OR c1 IS NULL)) THEN NULL ELSE FALSE END}, and {@code NOT
 *       IN} its negation.
 *   <li>Where UNKNOWN and FALSE act the same (a {@code WHERE}, {@code HAVING} or {@code ON}
 *       condition, reached through {@code AND} / {@code OR} only), {@code NOT IN} becomes {@code
 *       NOT EXISTS} of the second subquery, and {@code IN}, which Calcite already gets right there,
 *       is kept.
 * </ul>
 *
 * <p>The rewrite runs on the parse tree, through the global {@link Hook#PARSE_TREE}, only for
 * statements prepared on a connection that holds an Ossie schema (engine or {@code
 * OssieSchemaFactory}). The hook gives no way to return a new tree, so the IN calls are replaced
 * in place in Calcite's own per-statement parse tree; every inserted operand is a fresh copy.
 */
final class RowValueInRewrite {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private static final SqlParserPos POS = SqlParserPos.ZERO;

    private RowValueInRewrite() {}

    /** Registers the hook once per JVM. */
    static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        Hook.PARSE_TREE.add((Consumer<Object[]>) args -> {
            if (args.length > 1 && args[1] instanceof SqlNode tree && InListConversion.preparingOnOssieConnection()) {
                rewrite(tree);
            }
        });
        Hook.CONVERTED.add((Consumer<Object>) rel -> {
            if (rel instanceof RelNode node && InListConversion.preparingOnOssieConnection()) {
                RowValueInCheck.check(node);
            }
        });
    }

    /** Rewrites every row-value IN subquery in {@code tree}, in place. */
    static void rewrite(SqlNode tree) {
        new Rewriter().children(tree, false);
    }

    /**
     * Whether {@code node} is {@code (a, b, ...) [NOT] IN (query)} with two or more columns and no
     * aggregate or window on the left. An aggregate cannot move into the rewrite's subquery, so
     * that form is left to Calcite and to {@link RowValueInCheck}, which refuses it when a compared
     * column can be NULL.
     */
    private static boolean isRowValueIn(SqlNode node) {
        if (!(node instanceof SqlCall call)) return false;
        if (call.getKind() != SqlKind.IN && call.getKind() != SqlKind.NOT_IN) return false;
        SqlNode left = call.operand(0);
        return left.getKind() == SqlKind.ROW
                && ((SqlCall) left).operandCount() >= 2
                && call.operand(1).isA(SqlKind.QUERY)
                && !hasAggregate(left);
    }

    /** Names of the standard aggregate functions, upper case. */
    private static final Set<String> AGGREGATES = SqlStdOperatorTable.instance().getOperatorList().stream()
            .filter(SqlOperator::isAggregator)
            .map(op -> op.getName().toUpperCase(Locale.ROOT))
            .collect(Collectors.toUnmodifiableSet());

    /** Whether {@code node} holds an aggregate call or a window. */
    private static boolean hasAggregate(SqlNode node) {
        if (!(node instanceof SqlCall call)) return false;
        SqlOperator op = call.getOperator();
        if (op.isAggregator()
                || call.getKind() == SqlKind.OVER
                || AGGREGATES.contains(op.getName().toUpperCase(Locale.ROOT))) {
            return true;
        }
        for (SqlNode operand : call.getOperandList()) {
            if (hasAggregate(operand)) return true;
        }
        return false;
    }

    /** Walks a parse tree and replaces its row-value IN calls. */
    private static final class Rewriter {

        private int aliases;

        /** Rewrites the operands of {@code node}; {@code filter} if UNKNOWN acts as FALSE there. */
        void children(SqlNode node, boolean filter) {
            if (node instanceof SqlNodeList list) {
                for (int i = 0; i < list.size(); i++) {
                    SqlNode item = list.get(i);
                    if (item != null) list.set(i, visit(item, false));
                }
            } else if (node instanceof SqlSelect select) {
                children(select);
            } else if (node instanceof SqlJoin join) {
                join.setLeft(visit(join.getLeft(), false));
                join.setRight(visit(join.getRight(), false));
                if (join.getCondition() != null) join.setOperand(5, visit(join.getCondition(), true));
            } else if (node instanceof SqlCall call) {
                boolean logical = filter && (call.getKind() == SqlKind.AND || call.getKind() == SqlKind.OR);
                List<SqlNode> operands = call.getOperandList();
                for (int i = 0; i < operands.size(); i++) {
                    SqlNode operand = operands.get(i);
                    if (operand == null) continue;
                    SqlNode rewritten = visit(operand, logical);
                    if (rewritten != operand) call.setOperand(i, rewritten);
                }
            }
        }

        private void children(SqlSelect select) {
            children(select.getSelectList(), false);
            if (select.getFrom() != null) select.setFrom(visit(select.getFrom(), false));
            if (select.getWhere() != null) select.setWhere(visit(select.getWhere(), true));
            if (select.getGroup() != null) children(select.getGroup(), false);
            if (select.getHaving() != null) select.setHaving(visit(select.getHaving(), true));
            if (select.getQualify() != null) select.setQualify(visit(select.getQualify(), true));
            if (select.getOrderList() != null) children(select.getOrderList(), false);
        }

        /** {@code node} with its row-value IN calls rewritten. */
        SqlNode visit(SqlNode node, boolean filter) {
            if (!isRowValueIn(node)) {
                children(node, filter);
                return node;
            }
            SqlCall in = (SqlCall) node;
            children(in, false);
            // a plain IN in a condition is right: it is TRUE exactly when a row is equal
            if (filter && in.getKind() == SqlKind.IN) return in;
            SqlNode value = value(in);
            return in.getKind() == SqlKind.IN ? value : SqlStdOperatorTable.NOT.createCall(POS, value);
        }

        /**
         * {@code (a, b) IN q} as TRUE, NULL or FALSE: with {@code r = (SELECT MAX(CASE WHEN <equal>
         * THEN 2 WHEN <not different> THEN 1 ELSE 0 END) FROM q)}, {@code CASE WHEN r = 2 THEN TRUE
         * WHEN r = 1 THEN NULL ELSE FALSE END} (an empty {@code q} gives a NULL {@code r}: FALSE).
         * A scalar aggregate, not EXISTS: Calcite 1.42 decorrelates two correlated EXISTS over the
         * same row wrongly when a correlated value is NULL.
         */
        private SqlNode value(SqlCall in) {
            List<SqlNode> left = ((SqlCall) in.operand(0)).getOperandList();
            String alias = "ossie_in_q" + ++aliases;
            List<SqlNode> asOperands = new ArrayList<>();
            asOperands.add(copy(in.operand(1)));
            asOperands.add(new SqlIdentifier(alias, POS));
            for (int i = 0; i < left.size(); i++) asOperands.add(new SqlIdentifier(column(i), POS));
            SqlNode from = SqlStdOperatorTable.AS.createCall(POS, asOperands);
            SqlNode equal = null;
            SqlNode notDifferent = null;
            for (int i = 0; i < left.size(); i++) {
                SqlIdentifier right = new SqlIdentifier(List.of(alias, column(i)), POS);
                equal = and(equal, pair(left.get(i), right, true));
                notDifferent = and(notDifferent, pair(left.get(i), right, false));
            }
            SqlNode rank = caseOf(
                    null, SqlNodeList.of(equal, notDifferent), SqlNodeList.of(number("2"), number("1")), number("0"));
            SqlSelect select = new SqlSelect(
                    POS,
                    null,
                    SqlNodeList.of(SqlStdOperatorTable.MAX.createCall(POS, rank)),
                    from,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
            // the parse tree has no simple CASE: compare a copy of the subquery with each rank
            return caseOf(
                    null,
                    SqlNodeList.of(
                            SqlStdOperatorTable.EQUALS.createCall(POS, select, number("2")),
                            SqlStdOperatorTable.EQUALS.createCall(POS, copy(select), number("1"))),
                    SqlNodeList.of(SqlLiteral.createBoolean(true, POS), SqlLiteral.createNull(POS)),
                    SqlLiteral.createBoolean(false, POS));
        }

        private static SqlNode caseOf(SqlNode value, SqlNodeList whens, SqlNodeList thens, SqlNode otherwise) {
            return SqlStdOperatorTable.CASE.createCall(null, POS, value, whens, thens, otherwise);
        }

        private static SqlNode and(SqlNode left, SqlNode right) {
            return left == null ? right : SqlStdOperatorTable.AND.createCall(POS, left, right);
        }

        private static SqlNode number(String digits) {
            return SqlLiteral.createExactNumeric(digits, POS);
        }

        /** {@code a = c}, or {@code (a = c OR a IS NULL OR c IS NULL)}. */
        private static SqlNode pair(SqlNode left, SqlIdentifier right, boolean equal) {
            SqlNode eq = SqlStdOperatorTable.EQUALS.createCall(POS, copy(left), right.clone(POS));
            if (equal) return eq;
            SqlNode leftNull = SqlStdOperatorTable.IS_NULL.createCall(POS, copy(left));
            SqlNode rightNull = SqlStdOperatorTable.IS_NULL.createCall(POS, right.clone(POS));
            return SqlStdOperatorTable.OR.createCall(
                    POS, SqlStdOperatorTable.OR.createCall(POS, eq, leftNull), rightNull);
        }

        private static String column(int i) {
            return "ossie_c" + i;
        }
    }

    /** A deep copy of {@code node}, so that no parse-tree node appears twice. */
    private static SqlNode copy(SqlNode node) {
        return node.accept(new SqlShuttle() {
            @Override
            public SqlNode visit(SqlIdentifier id) {
                return id.clone(id.getParserPosition());
            }

            @Override
            public SqlNode visit(SqlLiteral literal) {
                return literal.clone(literal.getParserPosition());
            }

            @Override
            public SqlNode visit(SqlNodeList list) {
                List<SqlNode> items = new ArrayList<>();
                for (SqlNode item : list) items.add(item == null ? null : item.accept(this));
                return new SqlNodeList(items, list.getParserPosition());
            }

            @Override
            public SqlNode visit(SqlCall call) {
                CallCopyingArgHandler handler = new CallCopyingArgHandler(call, true);
                call.getOperator().acceptCall(this, call, false, handler);
                return handler.result();
            }
        });
    }
}
