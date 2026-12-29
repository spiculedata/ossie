/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.util.SqlShuttle;

/**
 * A component expression such as {@code COALESCE(SUM(x), 0)} taken apart into its aggregate calls
 * ({@code SUM(x)}) and the scalar expression around them ({@code COALESCE($0, 0)}).
 *
 * <p>Its value over no rows ({@code wide_table_semantics.md}, Section 5.2) is then the scalar
 * evaluated with each aggregate at its own empty-input value, 0 for a count and NULL otherwise: a
 * combined query computes the aggregates in their branch and evaluates the scalar afterwards, over
 * the aggregates or, for a missing branch row, over NULLs and zeros. Nothing is evaluated over an
 * empty subquery, so every value keeps its aggregate's type.
 *
 * @param scalar the expression with each aggregate call replaced by a placeholder
 * @param aggregates the aggregate calls, in placeholder order
 */
record AggregateParts(SqlNode scalar, List<SqlCall> aggregates) {

    private static final String PLACEHOLDER = "$ossie_aggregate_";

    AggregateParts {
        aggregates = List.copyOf(aggregates);
    }

    /**
     * Take {@code node} apart, or return null when it reads a column outside every aggregate
     * call (its value depends on a row, so it has no value over no rows to compute).
     */
    static AggregateParts of(SqlNode node) {
        List<SqlCall> aggregates = new ArrayList<>();
        boolean[] readsRow = {false};
        SqlNode scalar = node.accept(new SqlShuttle() {
            @Override
            public SqlNode visit(SqlCall call) {
                if (!MetricComponents.isAggregateCall(call)) return super.visit(call);
                aggregates.add(call);
                return new SqlIdentifier(PLACEHOLDER + (aggregates.size() - 1), SqlParserPos.ZERO);
            }

            @Override
            public SqlNode visit(SqlIdentifier id) {
                if (!isPlaceholder(id) && ResolvingShuttle.nullaryCall(id) == null) readsRow[0] = true;
                return id;
            }
        });
        return readsRow[0] ? null : new AggregateParts(scalar, aggregates);
    }

    /** Whether aggregate {@code index} is 0, not NULL, over no rows. */
    boolean isCounting(int index) {
        return MetricComponents.emptyValueOf(aggregates.get(index)) == MetricComponents.EmptyValue.ZERO;
    }

    /** The scalar with every placeholder replaced by {@code replacement.apply(index)}. */
    SqlNode substitute(IntFunction<SqlNode> replacement) {
        return scalar.accept(new SqlShuttle() {
            @Override
            public SqlNode visit(SqlIdentifier id) {
                if (!isPlaceholder(id)) return id;
                return replacement.apply(Integer.parseInt(id.getSimple().substring(PLACEHOLDER.length())));
            }
        });
    }

    private static boolean isPlaceholder(SqlIdentifier id) {
        return id.isSimple() && id.getSimple().startsWith(PLACEHOLDER);
    }
}
