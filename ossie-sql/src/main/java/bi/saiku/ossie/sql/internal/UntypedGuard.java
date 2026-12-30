/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.calcite.adapter.enumerable.CallImplementor;
import org.apache.calcite.adapter.enumerable.NullPolicy;
import org.apache.calcite.adapter.enumerable.RexImpTable;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.schema.FunctionParameter;
import org.apache.calcite.schema.ImplementableFunction;
import org.apache.calcite.schema.ScalarFunction;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.type.InferTypes;
import org.apache.calcite.sql.type.ReturnTypes;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.validate.SqlUserDefinedFunction;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A guard around a warehouse column that the connection cannot type exactly ({@link
 * UndeclaredDecimals}): {@code OSSIE_UNTYPED_DECIMAL(column)}, whose function carries the
 * error for that column.
 *
 * <p>{@link UndeclaredDecimals#guard} projects every such column through the guard. A query that does
 * not read the column drops the projection (Calcite merges and trims projections), so it pushes the
 * same SQL as without the guard. A query that reads it keeps the guard, which no warehouse dialect
 * can push down (Calcite's JDBC rules leave user-defined functions to Calcite). The plan Calcite
 * is about to implement is checked through the global {@link Hook#PLAN_BEFORE_IMPLEMENTATION}
 * ({@link #install}), which fails with the column's error when a guard is left in it, before any
 * SQL reaches the warehouse; the check acts only on plans with a guard, so it changes nothing for
 * other Calcite connections in the same JVM. Should a plan reach code generation another way, the
 * guard's implementor fails with the same error.
 */
final class UntypedGuard {

    private static final String NAME = "OSSIE_UNTYPED_DECIMAL";

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private static final RexShuttle FAIL_ON_GUARD = new RexShuttle() {
        @Override
        public RexNode visitCall(RexCall call) {
            Guard guard = guardOf(call);
            if (guard != null) throw new IllegalStateException(guard.message);
            return super.visitCall(call);
        }
    };

    private UntypedGuard() {}

    /** Registers the check of plans about to be implemented, once per JVM. */
    static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        Hook.PLAN_BEFORE_IMPLEMENTATION.add((Consumer<Object>) root -> {
            if (root instanceof RelRoot relRoot) check(relRoot.rel);
        });
    }

    /** Throws the error of the first guard left in {@code rel}. */
    static void check(RelNode rel) {
        new RelVisitor() {
            @Override
            public void visit(RelNode node, int ordinal, RelNode parent) {
                node.accept(FAIL_ON_GUARD);
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
    }

    /**
     * The column {@code node} guards when it is exactly a guard, else {@code node} itself.
     *
     * @throws IllegalStateException the guard's error, when {@code node} computes with a guarded
     *     column
     */
    static RexNode guarded(RexNode node) {
        if (node instanceof RexCall call && guardOf(call) != null)
            return call.getOperands().get(0);
        node.accept(FAIL_ON_GUARD);
        return node;
    }

    private static @Nullable Guard guardOf(RexCall call) {
        return call.getOperator() instanceof SqlUserDefinedFunction udf && udf.getFunction() instanceof Guard guard
                ? guard
                : null;
    }

    /** {@code column} through the guard, which fails with {@code message} when a query reads it. */
    static RexNode guard(RexBuilder rexBuilder, RexNode column, String message) {
        SqlUserDefinedFunction function = new SqlUserDefinedFunction(
                new SqlIdentifier(NAME, SqlParserPos.ZERO),
                SqlKind.OTHER_FUNCTION,
                ReturnTypes.ARG0,
                InferTypes.FIRST_KNOWN,
                null,
                new Guard(message));
        return rexBuilder.makeCall(column.getType(), function, List.of(column));
    }

    /** The guard's function: its implementor fails with the message, so the query is never run. */
    private static final class Guard implements ScalarFunction, ImplementableFunction {
        private final String message;

        Guard(String message) {
            this.message = message;
        }

        @Override
        public CallImplementor getImplementor() {
            return RexImpTable.createImplementor(
                    (translator, call, operands) -> {
                        throw new IllegalStateException(message);
                    },
                    NullPolicy.NONE,
                    false);
        }

        @Override
        public RelDataType getReturnType(RelDataTypeFactory typeFactory) {
            return typeFactory.createSqlType(SqlTypeName.DECIMAL);
        }

        @Override
        public List<FunctionParameter> getParameters() {
            return List.of();
        }
    }
}
