/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import java.util.List;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.sql.type.SqlTypeFactoryImpl;
import org.apache.calcite.sql.type.SqlTypeName;

/**
 * A cast of a DECIMAL to a DECIMAL with fewer places, on DuckDB, rounded half away from zero as on
 * the other warehouses. DuckDB 1.1 truncates such a cast when the value is stored in a narrower
 * integer afterwards ({@code CAST(CAST(276.166667 AS DECIMAL(38, 6)) AS DECIMAL(10, 2))} is 276.16
 * there, 276.17 elsewhere), so the value is rounded first: {@code CAST(ROUND(x, s) AS
 * DECIMAL(p, s))}. Calcite writes such casts around the means it expands ({@code AVG} of a
 * DECIMAL(10, 2) column is cast back to DECIMAL(10, 2)).
 */
final class DuckDbDecimalCasts {

    private static final RexBuilder REX = new RexBuilder(new SqlTypeFactoryImpl(OssieTypeSystem.INSTANCE));

    private DuckDbDecimalCasts() {}

    /** For {@code prepareUnparse} on DuckDB: {@code rex} with the rounding added, or as it is. */
    static RexNode rounded(RexNode rex) {
        if (!(rex instanceof RexCall cast) || cast.getKind() != SqlKind.CAST) return rex;
        RelDataType to = cast.getType();
        RelDataType from = cast.getOperands().get(0).getType();
        if (to.getSqlTypeName() != SqlTypeName.DECIMAL || from.getSqlTypeName() != SqlTypeName.DECIMAL) return rex;
        if (from.getScale() <= to.getScale()) return rex;
        RexNode operand = cast.getOperands().get(0);
        if (operand instanceof RexCall inner && inner.getOperator() == SqlStdOperatorTable.ROUND) return rex;
        RexNode places = REX.makeExactLiteral(BigDecimal.valueOf(to.getScale()));
        RexNode round = REX.makeCall(from, SqlStdOperatorTable.ROUND, List.of(operand, places));
        return cast.clone(to, List.of(round));
    }
}
