/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.util.Litmus;

/**
 * Rewrites the NULL placement keys Calcite adds to a grouped MySQL {@code ORDER BY} ({@code expr IS
 * NULL} or {@code expr IS NOT NULL}) to {@code MIN(expr) IS NULL} when {@code expr} is one of the
 * GROUP BY expressions.
 *
 * <p>With {@code only_full_group_by} (MySQL's default) MySQL rejects {@code GROUP BY f(c) ORDER BY
 * f(c) IS NULL}: "Expression #1 of ORDER BY clause is not in GROUP BY clause". {@code expr} has one
 * value in each group, so {@code MIN(expr)} is that value, NULL included, and the order is
 * unchanged. {@code MIN} works on MySQL and MariaDB alike.
 */
final class MysqlGroupedNullOrdering {

    private MysqlGroupedNullOrdering() {}

    /** {@code select} with its grouped NULL placement keys rewritten; {@code select} itself if none is. */
    static SqlSelect rewrite(SqlSelect select) {
        SqlNodeList orderList = select.getOrderList();
        SqlNodeList group = select.getGroup();
        if (orderList == null || orderList.isEmpty() || group == null || group.isEmpty()) return select;
        List<SqlNode> items = new ArrayList<>();
        boolean changed = false;
        for (SqlNode item : orderList) {
            SqlNode rewritten = rewrite(item, group);
            changed |= rewritten != item;
            items.add(rewritten);
        }
        if (!changed) return select;
        SqlSelect copy = (SqlSelect) select.clone(select.getParserPosition());
        copy.setOrderBy(new SqlNodeList(items, orderList.getParserPosition()));
        return copy;
    }

    private static SqlNode rewrite(SqlNode item, SqlNodeList group) {
        if (!(item instanceof SqlCall call)) return item;
        if (call.getKind() == SqlKind.DESCENDING) {
            SqlNode inner = rewrite(call.operand(0), group);
            return inner == call.operand(0) ? item : call.getOperator().createCall(call.getParserPosition(), inner);
        }
        if (call.getKind() != SqlKind.IS_NULL && call.getKind() != SqlKind.IS_NOT_NULL) return item;
        SqlNode expr = call.operand(0);
        if (expr instanceof SqlIdentifier || !isGroupKey(expr, group)) return item;
        SqlNode min = SqlStdOperatorTable.MIN.createCall(expr.getParserPosition(), expr);
        return call.getOperator().createCall(call.getParserPosition(), min);
    }

    private static boolean isGroupKey(SqlNode expr, SqlNodeList group) {
        for (SqlNode key : group) {
            if (key.equalsDeep(expr, Litmus.IGNORE)) return true;
        }
        return false;
    }
}
