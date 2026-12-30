/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.RelFactories;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rel.type.RelDataTypeField;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlSpecialOperator;
import org.apache.calcite.sql.SqlWriter;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.tools.RelBuilder;

/**
 * Warehouse columns of an unsigned integer type (MySQL's and MariaDB's {@code ... UNSIGNED}), typed
 * so that Calcite never handles them as unsigned. Calcite holds an unsigned value it computes
 * itself (under an {@code ORDER BY} on a column not selected, say) as an unsigned Java number and
 * hands it to the JDBC result as a signed one: a {@code BIGINT UNSIGNED} of 2^63 or more came back
 * negative (2^64 - 1 as -1), and a NULL {@code INT UNSIGNED} as 0.
 *
 * <ul>
 *   <li>{@code TINYINT}, {@code SMALLINT} and {@code INT UNSIGNED} become the signed type that holds
 *       every value: SMALLINT, INTEGER, BIGINT.
 *   <li>{@code BIGINT UNSIGNED} becomes DECIMAL(20, 0) where the document's type system has 20
 *       digits (0.3 documents, {@link OssieTypeSystem}), so every value is exact.
 *   <li>Otherwise (legacy documents, whose DECIMALs stop at 19 digits) it becomes BIGINT, read
 *       through a guard written in the warehouse's (MySQL's) SQL: {@code CASE WHEN u > 9223372036854775807
 *       THEN <error> ELSE CAST(u AS SIGNED) END}. A value of 2^63 or more raises an error wherever
 *       the query reads it, in a WHERE or a join too; the error is a MySQL BIGINT UNSIGNED overflow whose
 *       message quotes the expression, and so {@link #TOO_LARGE}.
 * </ul>
 */
final class UnsignedColumns {

    /** Text of the error a legacy document's read of a BIGINT UNSIGNED value of 2^63 or more raises. */
    static final String TOO_LARGE = "Ossie: a BIGINT UNSIGNED value of 2^63 or more does not fit the BIGINT of a"
            + " legacy (0.1 / 0.2) document, use a 0.3 document";

    private static final Map<SqlTypeName, SqlTypeName> SIGNED = Map.of(
            SqlTypeName.UTINYINT, SqlTypeName.SMALLINT,
            SqlTypeName.USMALLINT, SqlTypeName.INTEGER,
            SqlTypeName.UINTEGER, SqlTypeName.BIGINT);

    /** Digits of the largest BIGINT UNSIGNED value, 2^64 - 1. */
    private static final int UNSIGNED_BIGINT_DIGITS = 20;

    private UnsignedColumns() {}

    /** {@code rowType} with its unsigned columns retyped, or {@code rowType} if it has none. */
    static RelDataType signed(RelDataType rowType, RelDataTypeFactory typeFactory) {
        if (rowType.getFieldList().stream().noneMatch(f -> isUnsigned(f.getType()))) return rowType;
        RelDataTypeFactory.Builder builder = typeFactory.builder();
        for (RelDataTypeField field : rowType.getFieldList()) {
            builder.add(field.getName(), signedType(field.getType(), typeFactory));
        }
        return builder.build();
    }

    /**
     * {@code scan} of a table whose warehouse row type is {@code warehouseRowType}, with its BIGINT
     * UNSIGNED columns read through the guard when the type system has fewer than 20 digits; {@code
     * scan} itself otherwise.
     */
    static RelNode guarded(RelNode scan, RelDataType warehouseRowType) {
        RexBuilder rex = scan.getCluster().getRexBuilder();
        List<RelDataTypeField> fields = warehouseRowType.getFieldList();
        boolean guards = !holdsUnsignedBigint(rex.getTypeFactory())
                && fields.stream().anyMatch(f -> f.getType().getSqlTypeName() == SqlTypeName.UBIGINT);
        if (!guards) return scan;
        RelBuilder builder = RelFactories.LOGICAL_BUILDER.create(scan.getCluster(), null);
        builder.push(scan);
        List<RexNode> projects = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (RelDataTypeField field : fields) {
            RexNode ref = builder.field(field.getIndex());
            if (field.getType().getSqlTypeName() == SqlTypeName.UBIGINT) {
                ref = rex.makeCall(ref.getType(), GUARD, List.of(ref));
            }
            projects.add(ref);
            names.add(field.getName());
        }
        return builder.project(projects, names, true).build();
    }

    /** Whether {@code node} is the guard on a BIGINT UNSIGNED column. */
    static boolean isGuard(SqlNode node) {
        return node instanceof SqlCall call && call.getOperator() == GUARD;
    }

    private static boolean isUnsigned(RelDataType type) {
        return SIGNED.containsKey(type.getSqlTypeName()) || type.getSqlTypeName() == SqlTypeName.UBIGINT;
    }

    private static boolean holdsUnsignedBigint(RelDataTypeFactory typeFactory) {
        return typeFactory.getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL) >= UNSIGNED_BIGINT_DIGITS;
    }

    private static RelDataType signedType(RelDataType type, RelDataTypeFactory typeFactory) {
        SqlTypeName name = type.getSqlTypeName();
        RelDataType signed;
        if (SIGNED.containsKey(name)) {
            signed = typeFactory.createSqlType(SIGNED.get(name));
        } else if (name != SqlTypeName.UBIGINT) {
            return type;
        } else if (holdsUnsignedBigint(typeFactory)) {
            signed = typeFactory.createSqlType(SqlTypeName.DECIMAL, UNSIGNED_BIGINT_DIGITS, 0);
        } else {
            signed = typeFactory.createSqlType(SqlTypeName.BIGINT);
        }
        return typeFactory.createTypeWithNullability(signed, type.isNullable());
    }

    /** The guard on a BIGINT UNSIGNED column of a legacy document, in MySQL's SQL. */
    private static final SqlSpecialOperator GUARD = new SqlSpecialOperator("UNSIGNED_BIGINT_GUARD", SqlKind.OTHER) {
        @Override
        public void unparse(SqlWriter writer, SqlCall call, int leftPrec, int rightPrec) {
            writer.print("CASE WHEN ");
            operand(writer, call);
            writer.print("> 9223372036854775807 THEN CAST(IF(~0 + CHAR_LENGTH('" + TOO_LARGE
                    + "') > 0, NULL, NULL) AS SIGNED) ELSE CAST(");
            operand(writer, call);
            writer.print("AS SIGNED) END ");
        }

        private void operand(SqlWriter writer, SqlCall call) {
            SqlWriter.Frame frame = writer.startList("(", ")");
            call.operand(0).unparse(writer, 0, 0);
            writer.endList(frame);
        }
    };
}
