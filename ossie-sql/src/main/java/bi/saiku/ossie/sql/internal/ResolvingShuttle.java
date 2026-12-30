/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.calcite.sql.SqlBasicCall;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlOperator;
import org.apache.calcite.sql.SqlSyntax;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.util.SqlShuttle;
import org.apache.calcite.sql.validate.SqlNameMatchers;

/**
 * The rules every Ossie expression scope shares, around a scope-specific identifier rewrite:
 *
 * <ul>
 *   <li>{@code *} is left alone, and an unquoted one-part identifier naming a niladic built-in
 *       ({@code CURRENT_DATE}, {@code CURRENT_TIMESTAMP}, {@code CURRENT_USER}…) becomes that
 *       function call, as Calcite's validator would do, rather than a column.
 *   <li>Subqueries are rejected: Ossie expressions are scalar or aggregate expressions over one
 *       dataset's rows.
 *   <li>{@code AGG} takes no {@code DISTINCT}/{@code ALL} quantifier and no {@code FILTER}, {@code
 *       WITHIN GROUP} or {@code OVER} clause (expression language, "Measure Evaluation: AGG").
 * </ul>
 */
abstract class ResolvingShuttle extends SqlShuttle {

    private static final String AGG = "AGG";
    private static final Set<SqlKind> AGG_WRAPPERS =
            Set.of(SqlKind.FILTER, SqlKind.WITHIN_GROUP, SqlKind.WITHIN_DISTINCT, SqlKind.OVER);

    protected final String label;

    ResolvingShuttle(String label) {
        this.label = label;
    }

    /** Rewrite an identifier that isn't {@code *} or a niladic function. */
    protected abstract SqlNode resolveIdentifier(SqlIdentifier id);

    /** Rewrite a bare {@code AGG(...)} call; rejected unless the scope allows it. */
    protected SqlNode resolveAgg(SqlCall call) {
        throw new IllegalArgumentException("Ossie " + label + " calls " + call + "; AGG is not allowed here");
    }

    @Override
    public final SqlNode visit(SqlIdentifier id) {
        if (id.isStar()) return id;
        SqlCall nullary = nullaryCall(id);
        return nullary != null ? nullary : resolveIdentifier(id);
    }

    @Override
    public final SqlNode visit(SqlCall call) {
        if (call.getKind().belongsTo(SqlKind.QUERY)) {
            throw new IllegalArgumentException("Ossie " + label + " contains a subquery (" + call
                    + "); Ossie expressions cannot contain subqueries");
        }
        if (AGG_WRAPPERS.contains(call.getKind()) && call.operand(0) instanceof SqlCall inner && isAgg(inner)) {
            throw new IllegalArgumentException(
                    "Ossie " + label + " applies " + call.getOperator().getName() + " to " + inner
                            + "; AGG takes no FILTER, WITHIN GROUP or OVER clause");
        }
        if (!isAgg(call)) return super.visit(call);
        if (call.getFunctionQuantifier() != null) {
            throw new IllegalArgumentException("Ossie " + label + " calls " + call + "; AGG takes no "
                    + call.getFunctionQuantifier() + " quantifier");
        }
        return resolveAgg(call);
    }

    static boolean isAgg(SqlCall call) {
        return AGG.equalsIgnoreCase(call.getOperator().getName());
    }

    /** The niladic built-in an unquoted one-part identifier names, as a call; else null. */
    static SqlCall nullaryCall(SqlIdentifier id) {
        // a column named user is common and the database user is not in OSSIE_SQL_2026; CURRENT_USER is it
        if (id.isSimple() && id.getSimple().equalsIgnoreCase("USER")) return null;
        if (id.names.size() != 1 || id.isComponentQuoted(0)) return null;
        List<SqlOperator> operators = new ArrayList<>();
        SqlStdOperatorTable.instance()
                .lookupOperatorOverloads(
                        id, null, SqlSyntax.FUNCTION, operators, SqlNameMatchers.withCaseSensitive(false));
        for (SqlOperator operator : operators) {
            if (operator.getSyntax() == SqlSyntax.FUNCTION_ID) {
                return new SqlBasicCall(operator, List.of(), SqlParserPos.ZERO);
            }
        }
        return null;
    }
}
