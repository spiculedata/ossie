/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.calcite.plan.RelOptLattice;
import org.apache.calcite.plan.RelOptMaterialization;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexExecutor;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.SqlBasicTypeNameSpec;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlCharStringLiteral;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.util.Holder;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * A string literal cast to a TIME(p) or TIMESTAMP(p) with p below 3 keeps p fractional digits,
 * dropping the rest, as the text of a column or a bound string does ({@link CastConversions}).
 *
 * <p>Calcite folds such a cast while it converts the statement: it reads the text to milliseconds,
 * rounding at the fourth digit, and then cuts to p, so {@code CAST('... 10:00:00.1295' AS
 * TIMESTAMP(2))} was .13 where the same text in a column gives .12, and {@code '23:59:59.9995'}
 * as TIME(0) was 24:00:00. The literal's text is cut to p digits before that happens:
 *
 * <ul>
 *   <li>in the parse tree ({@link Hook#PARSE_TREE}), for an explicit {@code CAST} of a string
 *       literal, in VALUES rows and IN lists too;
 *   <li>in the planner's executor, which Calcite folds constant expressions with: the casts it adds
 *       itself when it compares a string literal with a time or timestamp ({@code CAST(s AS
 *       TIMESTAMP(2)) = '...'}), and casts of text that becomes a constant while it optimizes (from
 *       a one-row VALUES, derived table or CTE). The executor is wrapped when the planner is made
 *       ({@link Hook#PLANNER}) and again as the statement's program starts ({@link Hook#PROGRAM}),
 *       as Calcite replaces it in between.
 * </ul>
 *
 * <p>A cast of text Calcite evaluates itself at run time, rather than pushing it to the warehouse or
 * folding it, fails ({@link TimeCastsInCalcite}).
 *
 * <p>Both act only on statements prepared on a connection that holds an Ossie schema ({@link
 * InListConversion#preparingOnOssieConnection}); other Calcite connections in the same JVM keep
 * Calcite's folding.
 */
final class LiteralTimeTruncation {

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    /** Milliseconds: the precision from which Calcite's own rounding is kept. */
    private static final int MILLIS_DIGITS = 3;

    private static final Pattern TIMESTAMP_TEXT = Pattern.compile(
            "(\\s*[0-9]{1,4}-[0-9]{1,2}-[0-9]{1,2} [0-9]{1,2}:[0-9]{1,2}:[0-9]{1,2})([.][0-9]*)?(\\s*)");

    private static final Pattern TIME_TEXT =
            Pattern.compile("(\\s*[0-9]{1,2}:[0-9]{1,2}:[0-9]{1,2})([.][0-9]*)?(\\s*)");

    private LiteralTimeTruncation() {}

    /** Registers the hooks once per JVM. */
    static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        Hook.PARSE_TREE.add((Consumer<Object[]>) args -> {
            if (args.length > 1 && args[1] instanceof SqlNode node && InListConversion.preparingOnOssieConnection()) {
                cutCasts(node);
            }
        });
        Hook.PLANNER.add((Consumer<RelOptPlanner>) LiteralTimeTruncation::cutInExecutor);
        Hook.PROGRAM.add((Consumer<Holder<@Nullable Program>>) holder -> {
            Program program = holder.get();
            holder.set(new CuttingProgram(program == null ? Programs.standard() : program));
        });
        TimeCastsInCalcite.install();
    }

    /** Whether {@code planner}'s executor cuts the literals; wraps it if not (an Ossie statement only). */
    private static void cutInExecutor(RelOptPlanner planner) {
        RexExecutor executor = planner.getExecutor();
        if (executor != null
                && !(executor instanceof CuttingExecutor)
                && InListConversion.preparingOnOssieConnection()) {
            planner.setExecutor(new CuttingExecutor(executor));
        }
    }

    /**
     * The statement's program, run with the cutting executor: Calcite gives the planner a new
     * executor (one with the statement's data context) after {@link Hook#PLANNER} and before the
     * program, so a cast it folds while optimizing (a constant from a one-row VALUES, a derived
     * table or a CTE pulled into a filter) would otherwise be rounded.
     */
    private record CuttingProgram(Program program) implements Program {
        @Override
        public RelNode run(
                RelOptPlanner planner,
                RelNode rel,
                RelTraitSet requiredOutputTraits,
                List<RelOptMaterialization> materializations,
                List<RelOptLattice> lattices) {
            cutInExecutor(planner);
            TimeCastsInCalcite.cutInstalled();
            return program.run(planner, rel, requiredOutputTraits, materializations, lattices);
        }
    }

    /** {@code text} cut to {@code digits} fractional digits when it is a time ({@code isTime}) or timestamp. */
    static String cut(String text, boolean isTime, int digits) {
        Matcher m = (isTime ? TIME_TEXT : TIMESTAMP_TEXT).matcher(text);
        if (!m.matches() || m.group(2) == null) return text;
        String fraction = m.group(2);
        String kept = digits <= 0 ? "" : fraction.substring(0, Math.min(fraction.length(), digits + 1));
        return m.group(1) + kept + m.group(3);
    }

    /** The fractional digits a cast to {@code type} keeps when below 3, or -1 when Calcite's rule stands. */
    static int truncatedDigits(SqlTypeName type, int precision) {
        if (type != SqlTypeName.TIME && type != SqlTypeName.TIMESTAMP) return -1;
        int digits = Math.max(precision, 0);
        return digits < MILLIS_DIGITS ? digits : -1;
    }

    // ---- parse tree ----

    private static void cutCasts(@Nullable SqlNode node) {
        if (node instanceof SqlNodeList list) {
            for (SqlNode n : list) cutCasts(n);
            return;
        }
        if (!(node instanceof SqlCall call)) return;
        if (call.getKind() == SqlKind.CAST) cutCast(call);
        for (SqlNode operand : call.getOperandList()) cutCasts(operand);
    }

    private static void cutCast(SqlCall cast) {
        if (cast.operandCount() != 2
                || !(cast.operand(0) instanceof SqlCharStringLiteral literal)
                || !(cast.operand(1) instanceof SqlDataTypeSpec spec)
                || !(spec.getTypeNameSpec() instanceof SqlBasicTypeNameSpec name)) return;
        SqlTypeName type = SqlTypeName.get(name.getTypeName().getSimple());
        if (type == null) return;
        int digits = truncatedDigits(type, name.getPrecision());
        if (digits < 0) return;
        String text = literal.getValueAs(String.class);
        String cut = cut(text, type == SqlTypeName.TIME, digits);
        if (!cut.equals(text)) cast.setOperand(0, SqlLiteral.createCharString(cut, literal.getParserPosition()));
    }

    // ---- plan ----

    /**
     * The planner's executor, which Calcite folds constant expressions with (simplifying a filter,
     * reducing expressions), given the cut literals.
     */
    private record CuttingExecutor(RexExecutor executor) implements RexExecutor {
        @Override
        public void reduce(RexBuilder rexBuilder, List<RexNode> constExps, List<RexNode> reducedValues) {
            Casts casts = new Casts(rexBuilder);
            List<RexNode> cut = constExps.stream().map(e -> e.accept(casts)).toList();
            executor.reduce(rexBuilder, cut, reducedValues);
        }
    }

    private static final class Casts extends RexShuttle {
        private final RexBuilder rex;

        Casts(RexBuilder rex) {
            this.rex = rex;
        }

        @Override
        public RexNode visitCall(RexCall call) {
            RexCall visited = (RexCall) super.visitCall(call);
            if (visited.getKind() != SqlKind.CAST || visited.getOperands().size() != 1) return visited;
            if (!(visited.getOperands().get(0) instanceof RexLiteral literal)
                    || !SqlTypeFamily.CHARACTER.contains(literal.getType())) return visited;
            RelDataType type = visited.getType();
            int digits = truncatedDigits(type.getSqlTypeName(), type.getPrecision());
            if (digits < 0) return visited;
            String text = literal.getValueAs(String.class);
            if (text == null) return visited;
            String cut = cut(text, type.getSqlTypeName() == SqlTypeName.TIME, digits);
            if (cut.equals(text)) return visited;
            return rex.makeCall(type, visited.getOperator(), List.of(rex.makeLiteral(cut)));
        }
    }
}
