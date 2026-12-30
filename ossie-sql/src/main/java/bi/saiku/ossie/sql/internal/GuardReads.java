/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.List;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Aggregate;
import org.apache.calcite.rel.core.Correlate;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.core.SetOp;
import org.apache.calcite.rel.core.Sort;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.core.Values;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;

/**
 * Whether an expression reads a column through the guard of {@link UntypedGuard}, following its
 * input fields down the plan. Such a column's values need not lie on its type's scale, and reading
 * it fails anyway with an error that names it.
 */
final class GuardReads {

    private GuardReads() {}

    /** Whether {@code expr}, an expression of {@code node}, reads a guarded column. */
    static boolean reads(RelNode node, RexNode expr) {
        if (UntypedGuard.reads(expr)) return true;
        for (RexNode ref : inputRefs(expr)) {
            if (inputReads(node, ((RexInputRef) ref).getIndex())) return true;
        }
        return false;
    }

    /** Whether field {@code index} of {@code node}'s inputs, numbered across them, reads a guard. */
    private static boolean inputReads(RelNode node, int index) {
        int offset = 0;
        for (RelNode input : node.getInputs()) {
            int count = input.getRowType().getFieldCount();
            if (index < offset + count) return outputReads(input, index - offset);
            offset += count;
        }
        return false;
    }

    /** Whether output field {@code field} of {@code rel} reads a guard. */
    private static boolean outputReads(RelNode rel, int field) {
        if (rel instanceof Project project)
            return reads(project, project.getProjects().get(field));
        if (rel instanceof Filter || rel instanceof Sort) return outputReads(rel.getInput(0), field);
        if (rel instanceof Join || rel instanceof Correlate) return inputReads(rel, field);
        if (rel instanceof SetOp) return rel.getInputs().stream().anyMatch(input -> outputReads(input, field));
        if (rel instanceof Aggregate aggregate) {
            int groups = aggregate.getGroupCount();
            if (field < groups)
                return outputReads(aggregate.getInput(), aggregate.getGroupSet().nth(field));
            return aggregate.getAggCallList().get(field - groups).getArgList().stream()
                    .anyMatch(arg -> outputReads(aggregate.getInput(), arg));
        }
        if (rel instanceof TableScan || rel instanceof Values) return false;
        // a plan this does not follow
        throw new IllegalStateException("A comparison of DECIMALs in this statement cannot be compared exactly"
                + " here; cast one side to a DECIMAL that holds both");
    }

    private static List<RexNode> inputRefs(RexNode expr) {
        List<RexNode> refs = new ArrayList<>();
        expr.accept(new RexShuttle() {
            @Override
            public RexNode visitInputRef(RexInputRef ref) {
                refs.add(ref);
                return ref;
            }
        });
        return refs;
    }
}
