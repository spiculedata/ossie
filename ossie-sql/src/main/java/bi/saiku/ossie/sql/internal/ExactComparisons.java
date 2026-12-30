/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.calcite.jdbc.CalcitePrepare;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.schema.Table;
import org.apache.calcite.sql.SqlBasicTypeNameSpec;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.util.SqlBasicVisitor;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.util.Holder;

/**
 * Comparisons and common types that Calcite would give a DECIMAL too narrow for both operands are
 * made exactly, or fail with an error that says so, on statements over an Ossie schema.
 *
 * <p>Calcite compares two exact numbers in their least restrictive DECIMAL type, which has at most
 * the type system's precision (38, or 19 on a connection with Calcite's default type system) and
 * keeps the integer digits by dropping decimal places. A {@code DECIMAL(38, 0)} column compared with
 * {@code 1.2345} was compared with {@code CAST(1.2345 AS DECIMAL(38, 0))}, that is {@code 1}, and
 * {@code k = 1.2345} held for {@code k = 1}; {@code k IN (SELECT s …)} cast {@code s} the same way.
 * Such casts are made exact by {@link ExactDecimalRewrite} or rejected by {@link
 * ExactDecimalResidue}, in the plan as converted, where every one is visible:
 *
 * <ul>
 *   <li>each literal with decimal places gets its type explicitly ({@link TypedLiterals}), so a
 *       coerced literal gets a cast rather than being converted straight to the narrower type;
 *   <li>Calcite does not simplify expressions while it converts the statement, which would fold a
 *       cast of a literal ({@code HAVING SUM(k) > -3.5} became {@code > -3}).
 * </ul>
 *
 * <p>An explicit {@code CAST} looks the same, so in a statement that casts to a DECIMAL of 19 or
 * more digits a comparison that would drop places fails, rather than being made exact where the
 * cast may have been meant.
 *
 * <p>Calcite folds the casts when it trims the plan, so the rewritten plan replaces the trimmed one
 * when the statement is optimized. The hooks are global ({@link #install}) but act only on
 * statements prepared on a connection with an Ossie schema; other Calcite connections in the JVM
 * plan as Calcite does.
 */
final class ExactComparisons {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    /** The Ossie statement being prepared on this thread, from its parse tree to its optimization. */
    private static final ThreadLocal<Statement> STATEMENT = new ThreadLocal<>();

    /** An explicit cast to a DECIMAL of at least this many digits may be one Calcite also writes. */
    private static final int WIDE_CAST_DIGITS = 19;

    private ExactComparisons() {}

    /** What a statement's preparation has found so far. */
    private static final class Statement {
        final boolean castsToWideDecimal;
        boolean converting = true;
        RelNode rewritten;
        RelNode trimmed;

        Statement(boolean castsToWideDecimal) {
            this.castsToWideDecimal = castsToWideDecimal;
        }
    }

    /** Registers the hooks, once per JVM. */
    static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        Hook.PARSE_TREE.add((Consumer<Object>) args -> {
            STATEMENT.remove();
            CalcitePrepare.Context context = CalcitePrepare.Dummy.peek();
            if (context == null || !InListConversion.holdsOssieSchema(context.getRootSchema())) return;
            if (args instanceof Object[] parsed && parsed.length > 1 && parsed[1] instanceof SqlNode tree) {
                Statement statement = new Statement(castsToWideDecimal(tree));
                int max = context.getTypeFactory().getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL);
                TypedLiterals.type(tree, max);
                STATEMENT.set(statement);
            }
        });
        Hook.REL_BUILDER_SIMPLIFY.add((Consumer<Holder<Boolean>>) simplify -> {
            Statement statement = STATEMENT.get();
            if (statement != null && statement.converting) simplify.set(false);
        });
        Hook.CONVERTED.add((Consumer<Object>) converted -> {
            Statement statement = STATEMENT.get();
            if (statement == null || !(converted instanceof RelNode rel)) return;
            statement.converting = false;
            if (scansOnlyOtherTables(rel)) {
                // a statement over other schemas of the connection only (one over no table is checked)
                STATEMENT.remove();
                return;
            }
            Set<RexNode> guarded = Collections.newSetFromMap(new IdentityHashMap<>());
            RelNode rewritten = ExactDecimalRewrite.rewrite(rel, statement.castsToWideDecimal, guarded);
            ExactDecimalResidue.check(rewritten, guarded);
            if (rewritten == rel) {
                STATEMENT.remove();
                return;
            }
            statement.rewritten = rewritten;
        });
        Hook.TRIMMED.add((Consumer<Object>) trimmed -> {
            Statement statement = STATEMENT.get();
            if (statement != null && statement.rewritten != null && trimmed instanceof RelNode rel) {
                statement.trimmed = rel;
            }
        });
        Hook.PLAN_BEFORE_IMPLEMENTATION.add((Consumer<Object>) root -> {
            Statement statement = STATEMENT.get();
            STATEMENT.remove();
            if (statement != null && statement.rewritten != null) {
                // another Hook.PROGRAM handler replaced the program that puts the rewritten plan in
                throw new IllegalStateException("A comparison of DECIMALs in this statement cannot be compared"
                        + " exactly here, as the statement's planner program was replaced; cast one side to a"
                        + " DECIMAL that holds both");
            }
        });
        Hook.PROGRAM.add((Consumer<Holder<Program>>) holder -> {
            Program base = holder.get() == null ? Programs.standard() : holder.get();
            holder.set((planner, rel, traits, materializations, lattices) ->
                    base.run(planner, substitute(rel), traits, materializations, lattices));
        });
    }

    /** The rewritten plan in place of {@code rel}, the trimmed plan it was made for. */
    private static RelNode substitute(RelNode rel) {
        Statement statement = STATEMENT.get();
        STATEMENT.remove();
        if (statement == null || statement.rewritten == null) return rel;
        if (statement.trimmed != rel) {
            throw new IllegalStateException("A comparison of DECIMALs in this statement cannot be compared exactly"
                    + " here; cast one side to a DECIMAL that holds both");
        }
        return statement.rewritten;
    }

    /**
     * Whether {@code rel}, with its subqueries, scans tables and none of them is a table of an Ossie
     * schema.
     */
    static boolean scansOnlyOtherTables(RelNode rel) {
        boolean[] seen = {false, false}; // [an Ossie table, another table]
        collectScans(rel, seen);
        return seen[1] && !seen[0];
    }

    private static void collectScans(RelNode rel, boolean[] seen) {
        RexShuttle subqueries = new RexShuttle() {
            @Override
            public RexNode visitSubQuery(RexSubQuery subQuery) {
                collectScans(subQuery.rel, seen);
                return super.visitSubQuery(subQuery);
            }
        };
        new RelVisitor() {
            @Override
            public void visit(RelNode node, int ordinal, RelNode parent) {
                if (node instanceof TableScan scan) {
                    seen[isOssieTable(scan.getTable().unwrap(Table.class)) ? 0 : 1] = true;
                }
                node.accept(subqueries);
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
    }

    private static boolean isOssieTable(Table table) {
        return table instanceof WarehouseTable
                || table instanceof OssieDatasetTable
                || table instanceof OssieMetricViewTable
                || table instanceof OssieRelationshipViewTable;
    }

    /** Whether {@code tree} has a CAST to a DECIMAL of {@value #WIDE_CAST_DIGITS} or more digits. */
    private static boolean castsToWideDecimal(SqlNode tree) {
        boolean[] found = {false};
        tree.accept(new SqlBasicVisitor<Void>() {
            @Override
            public Void visit(SqlCall call) {
                if (call.getKind() == SqlKind.CAST
                        && call.operandCount() > 1
                        && call.operand(1) instanceof SqlDataTypeSpec spec
                        && spec.getTypeNameSpec() instanceof SqlBasicTypeNameSpec name
                        && isDecimal(name.getTypeName().getSimple())
                        && (name.getPrecision() < 0 || name.getPrecision() >= WIDE_CAST_DIGITS)) {
                    found[0] = true;
                }
                return super.visit(call);
            }
        });
        return found[0];
    }

    private static boolean isDecimal(String typeName) {
        String name = typeName.toUpperCase(Locale.ROOT);
        return name.equals("DECIMAL") || name.equals("NUMERIC") || name.equals("DEC");
    }
}
