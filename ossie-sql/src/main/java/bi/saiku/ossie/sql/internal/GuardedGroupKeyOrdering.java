/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.SqlSelect;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.util.Litmus;

/**
 * Null ordering of a guarded BIGINT UNSIGNED group key ({@link UnsignedColumns}) that MySQL accepts.
 *
 * <p>Calcite writes NULLS FIRST / LAST on MySQL as an extra sort key {@code <key> IS NULL}. With
 * {@code ONLY_FULL_GROUP_BY} (MySQL's default) MySQL rejects that when the key is an expression in
 * the GROUP BY rather than a column ("Expression #1 of ORDER BY clause is not in GROUP BY clause"),
 * as it is for a guarded column. Within a group the key has one value, so {@code MIN(<key>) IS
 * NULL} gives the same order, and MySQL and MariaDB accept it. Only a plain GROUP BY list is
 * rewritten: with ROLLUP, CUBE or GROUPING SETS a subtotal row's key is NULL while MIN of it is not.
 */
final class GuardedGroupKeyOrdering {

    private static final Set<SqlKind> DIRECTIONS = Set.of(SqlKind.DESCENDING, SqlKind.NULLS_FIRST, SqlKind.NULLS_LAST);

    private static final Set<SqlKind> GROUPING = Set.of(SqlKind.ROLLUP, SqlKind.CUBE, SqlKind.GROUPING_SETS);

    private GuardedGroupKeyOrdering() {}

    /**
     * {@code select} with each {@code <guarded key> IS NULL} sort key made {@code MIN(<guarded key>)
     * IS NULL}, as a new select; {@code null} if it has none to rewrite.
     */
    static SqlSelect rewritten(SqlSelect select) {
        SqlNodeList group = select.getGroup();
        SqlNodeList order = select.getOrderList();
        if (group == null || order == null || group.stream().anyMatch(GuardedGroupKeyOrdering::isGrouping)) {
            return null;
        }
        List<SqlNode> items = new ArrayList<>();
        boolean changed = false;
        for (SqlNode item : order) {
            SqlNode rewritten = rewritten(item, group);
            changed |= rewritten != item;
            items.add(rewritten);
        }
        if (!changed) return null;
        SqlSelect copy = (SqlSelect) select.clone(select.getParserPosition());
        copy.setOrderBy(new SqlNodeList(items, order.getParserPosition()));
        return copy;
    }

    private static SqlNode rewritten(SqlNode item, SqlNodeList group) {
        if (!(item instanceof SqlCall call)) return item;
        if (DIRECTIONS.contains(call.getKind())) {
            SqlNode inner = rewritten(call.operand(0), group);
            return inner == call.operand(0) ? item : call.getOperator().createCall(call.getParserPosition(), inner);
        }
        if (call.getKind() != SqlKind.IS_NULL) return item;
        SqlNode key = call.operand(0);
        if (!UnsignedColumns.isGuard(key) || group.stream().noneMatch(g -> g.equalsDeep(key, Litmus.IGNORE))) {
            return item;
        }
        SqlParserPos pos = call.getParserPosition();
        return SqlStdOperatorTable.IS_NULL.createCall(pos, SqlStdOperatorTable.MIN.createCall(pos, key));
    }

    private static boolean isGrouping(SqlNode node) {
        return GROUPING.contains(node.getKind());
    }
}
