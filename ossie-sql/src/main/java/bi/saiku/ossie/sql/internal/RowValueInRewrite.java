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
import org.apache.calcite.sql.fun.SqlQuantifyOperator;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.util.SqlShuttle;
import org.apache.calcite.util.Litmus;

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
 *   <li>{@code (a, b) IN q} as a value becomes {@code CASE WHEN r = 2 THEN TRUE WHEN r = 1 THEN NULL
 *       ELSE FALSE END}, with {@code r} the scalar subquery {@code SELECT MAX(CASE WHEN a = c0 AND b
 *       = c1 THEN 2 WHEN <not different> THEN 1 ELSE 0 END) FROM q}, where {@code <not different>}
 *       is {@code (a = c0 OR a IS NULL OR c0 IS NULL) AND (b = c1 OR b IS NULL OR c1 IS NULL)};
 *       {@code NOT IN} is its negation.
 *   <li>Where UNKNOWN and FALSE act the same (a {@code WHERE} or {@code ON} condition, reached
 *       through {@code AND} / {@code OR} only), {@code IN}, which Calcite already gets right there,
 *       is kept, and {@code NOT IN} becomes {@code NOT EXISTS (SELECT 1 FROM q WHERE <not
 *       different>)}. That compares every row with every row of {@code q} on a non-equi condition,
 *       so it costs more than the anti-join of a plain {@code NOT IN}. A cheaper split (an equi
 *       anti-join plus {@code NOT EXISTS} branches for the NULL cases) is answered wrongly by
 *       Calcite 1.42's decorrelator: a branch that also tests a correlated column for NULL misses
 *       matching rows. Two correlated {@code EXISTS} over the same row are also wrong when a
 *       correlated value is NULL, hence the scalar subquery for values.
 *   <li>{@code (a, b) <> ALL q} is {@code NOT IN} and {@code (a, b) = ANY q} (or {@code SOME}) is
 *       {@code IN}.
 *   <li>A {@code NOT IN} that is a top-level conjunct of {@code HAVING}, compares only {@code GROUP
 *       BY} expressions and has no {@code ROLLUP}, {@code CUBE} or {@code GROUPING SETS} filters
 *       the same rows in {@code WHERE}, so it moves there. Any other row-value IN in {@code HAVING}
 *       is left to Calcite and to {@link RowValueInCheck}, which refuses it when a compared column
 *       can be NULL (Calcite cannot plan the rewrite's correlated subquery over an aggregate).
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
        if (!(node instanceof SqlCall call) || kind(call) == null) return false;
        SqlNode left = call.operand(0);
        return left.getKind() == SqlKind.ROW
                && ((SqlCall) left).operandCount() >= 2
                && call.operand(1).isA(SqlKind.QUERY)
                && !hasAggregate(left);
    }

    /**
     * {@link SqlKind#IN} for {@code IN} and {@code = ANY} / {@code = SOME}, {@link SqlKind#NOT_IN}
     * for {@code NOT IN} and {@code <> ALL}; null for any other call.
     */
    private static SqlKind kind(SqlCall call) {
        if (call.getKind() == SqlKind.IN || call.getKind() == SqlKind.NOT_IN) return call.getKind();
        if (call.getOperator() instanceof SqlQuantifyOperator quantify) {
            if (quantify.kind == SqlKind.SOME && quantify.comparisonKind == SqlKind.EQUALS) return SqlKind.IN;
            if (quantify.kind == SqlKind.ALL && quantify.comparisonKind == SqlKind.NOT_EQUALS) return SqlKind.NOT_IN;
        }
        return null;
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
            if (select.getGroup() != null) children(select.getGroup(), false);
            moveHavingToWhere(select);
            if (select.getHaving() != null) descend(select.getHaving());
            if (select.getWhere() != null) select.setWhere(visit(select.getWhere(), true));
            if (select.getQualify() != null) select.setQualify(visit(select.getQualify(), true));
            if (select.getOrderList() != null) children(select.getOrderList(), false);
        }

        /**
         * Moves each top-level {@code HAVING} conjunct that is a row-value {@code NOT IN} of {@code
         * GROUP BY} expressions to {@code WHERE}: it filters the same rows there, and Calcite cannot
         * plan the rewrite's correlated subquery over an aggregate.
         */
        private void moveHavingToWhere(SqlSelect select) {
            SqlNodeList group = select.getGroup();
            if (select.getHaving() == null || group == null || group.isEmpty()) return;
            for (SqlNode item : group) {
                if (item == null
                        || item instanceof SqlLiteral
                        || item.getKind() == SqlKind.ROLLUP
                        || item.getKind() == SqlKind.CUBE
                        || item.getKind() == SqlKind.GROUPING_SETS) {
                    return;
                }
            }
            List<SqlNode> kept = new ArrayList<>();
            List<SqlNode> moved = new ArrayList<>();
            for (SqlNode conjunct : conjuncts(select.getHaving())) {
                (comparesGroupKeys(conjunct, group) ? moved : kept).add(conjunct);
            }
            if (moved.isEmpty()) return;
            SqlNode where = select.getWhere();
            for (SqlNode m : moved) where = and(where, m);
            select.setWhere(where);
            SqlNode having = null;
            for (SqlNode k : kept) having = and(having, k);
            select.setHaving(having);
        }

        private static List<SqlNode> conjuncts(SqlNode node) {
            List<SqlNode> out = new ArrayList<>();
            if (node instanceof SqlCall call && call.getKind() == SqlKind.AND) {
                for (SqlNode operand : call.getOperandList()) out.addAll(conjuncts(operand));
            } else {
                out.add(node);
            }
            return out;
        }

        private static boolean comparesGroupKeys(SqlNode node, SqlNodeList group) {
            if (!isRowValueIn(node) || kind((SqlCall) node) != SqlKind.NOT_IN) return false;
            for (SqlNode operand : ((SqlCall) ((SqlCall) node).operand(0)).getOperandList()) {
                boolean grouped = false;
                for (SqlNode item : group) grouped |= item.equalsDeep(operand, Litmus.IGNORE);
                if (!grouped) return false;
            }
            return true;
        }

        /**
         * Rewrites the queries nested in {@code node} but not its own row-value IN calls (a {@code
         * HAVING} condition's are left to Calcite and {@link RowValueInCheck}).
         */
        private void descend(SqlNode node) {
            if (node instanceof SqlSelect || node instanceof SqlJoin || node instanceof SqlNodeList) {
                children(node, false);
            } else if (node instanceof SqlCall call) {
                if (call.isA(SqlKind.QUERY)) {
                    children(call, false);
                    return;
                }
                for (SqlNode operand : call.getOperandList()) {
                    if (operand != null) descend(operand);
                }
            }
        }

        /** {@code node} with its row-value IN calls rewritten. */
        SqlNode visit(SqlNode node, boolean filter) {
            if (!isRowValueIn(node)) {
                children(node, filter);
                return node;
            }
            SqlCall in = (SqlCall) node;
            children(in, false);
            SqlKind kind = kind(in);
            // a plain IN in a condition is right: it is TRUE exactly when a row is equal
            if (filter && kind == SqlKind.IN) return in;
            if (filter) return SqlStdOperatorTable.NOT.createCall(POS, notDifferentExists(in));
            SqlNode value = value(in);
            return kind == SqlKind.IN ? value : SqlStdOperatorTable.NOT.createCall(POS, value);
        }

        /** {@code EXISTS (SELECT 1 FROM q WHERE <not different>)}. */
        private SqlNode notDifferentExists(SqlCall in) {
            List<SqlNode> left = ((SqlCall) in.operand(0)).getOperandList();
            String alias = "ossie_in_q" + ++aliases;
            List<SqlNode> asOperands = new ArrayList<>();
            asOperands.add(copy(in.operand(1)));
            asOperands.add(new SqlIdentifier(alias, POS));
            for (int i = 0; i < left.size(); i++) asOperands.add(new SqlIdentifier(column(i), POS));
            SqlNode notDifferent = null;
            for (int i = 0; i < left.size(); i++) {
                notDifferent =
                        and(notDifferent, pair(left.get(i), new SqlIdentifier(List.of(alias, column(i)), POS), false));
            }
            SqlSelect select = new SqlSelect(
                    POS,
                    null,
                    SqlNodeList.of(number("1")),
                    SqlStdOperatorTable.AS.createCall(POS, asOperands),
                    notDifferent,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
            return SqlStdOperatorTable.EXISTS.createCall(POS, select);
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
