/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import org.apache.calcite.avatica.util.TimeUnitRange;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.fun.SqlFloorFunction;

/**
 * Unparses Calcite's {@code FLOOR(d TO unit)} for H2, which has no such syntax, as H2's {@code
 * DATE_TRUNC('unit', d)}, the form Calcite's Postgres dialect prints. A week is H2's {@code
 * ISO_WEEK} (starting on Monday, as an OSSIE_SQL_2026 week does; see {@link DateTruncExpansion}).
 */
final class H2DateTrunc {

    private H2DateTrunc() {}

    /** Writes {@code call} if it is a datetime FLOOR and returns true; otherwise returns false. */
    static boolean unparse(SqlWriter writer, SqlCall call) {
        if (call.getKind() != SqlKind.FLOOR || call.operandCount() != 2) return false;
        if (!(call.operand(1) instanceof SqlLiteral unitNode)) return false;
        TimeUnitRange unit = unitNode.getValueAs(TimeUnitRange.class);
        String h2Unit = unit == TimeUnitRange.WEEK ? "ISO_WEEK" : unit.name();
        SqlCall truncation = SqlFloorFunction.replaceTimeUnitOperand(call, h2Unit, unitNode.getParserPosition());
        SqlFloorFunction.unparseDatetimeFunction(writer, truncation, "DATE_TRUNC", false);
        return true;
    }
}
