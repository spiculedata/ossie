/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.calcite.jdbc.CalcitePrepare;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelShuttleImpl;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlDataTypeSpec;
import org.apache.calcite.sql.SqlIntervalLiteral;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlTimeLiteral;
import org.apache.calcite.sql.SqlTimestampLiteral;
import org.apache.calcite.sql.SqlUnknownLiteral;
import org.apache.calcite.sql.type.SqlTypeFamily;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.util.SqlShuttle;

/**
 * Rejects a {@code TIMESTAMP} or {@code TIME} literal with more than three fractional digits
 * (trailing zeros apart) in SQL run on a connection that holds an Ossie schema: a typed literal, a
 * character literal cast to a time or timestamp explicitly or compared with one (Calcite coerces
 * it) or with a column Calcite types as ANY (a time zone or nanosecond timestamp, read at
 * milliseconds), and an interval literal with more than three fractional second digits.
 *
 * <p>Calcite's TIMESTAMP and TIME types have millisecond precision, so Calcite truncates such a
 * literal before it pushes it down: {@code ts = TIMESTAMP '2024-01-01 10:00:00.123456'} would select
 * the rows at {@code .123} instead. The statement fails with a message saying so rather than
 * return those rows.
 *
 * <p>The check runs through the global {@link Hook#PARSE_TREE}, only for statements prepared on a
 * connection whose root schema holds an Ossie schema ({@link InListConversion#holdsOssieSchema});
 * other Calcite connections in the same JVM are unchanged.
 */
final class SubMillisecondLiterals {

    /** Largest number of fractional second digits Calcite keeps. */
    private static final int MAX_FRACTION_DIGITS = 3;

    /** The fractional seconds of a time or timestamp literal's text. */
    private static final Pattern FRACTION = Pattern.compile("\\d{1,2}:\\d{2}:\\d{2}\\.(\\d+)");

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    private SubMillisecondLiterals() {}

    /** Registers the check once per JVM. */
    static void install() {
        if (!INSTALLED.compareAndSet(false, true)) return;
        Hook.PARSE_TREE.add((Consumer<Object[]>) args -> {
            if (args.length > 1 && args[1] instanceof SqlNode node && preparingOnOssieConnection()) check(node);
        });
        Hook.CONVERTED.add((Consumer<Object>) rel -> {
            if (rel instanceof RelNode node && preparingOnOssieConnection()) checkCoercions(node);
        });
    }

    private static boolean preparingOnOssieConnection() {
        CalcitePrepare.Context context = CalcitePrepare.Dummy.peek();
        return context != null && InListConversion.holdsOssieSchema(context.getRootSchema());
    }

    /**
     * Throws when {@code node} has a time or timestamp literal with more than three fractional
     * digits.
     */
    static void check(SqlNode node) {
        node.accept(new SqlShuttle() {
            @Override
            public SqlNode visit(SqlLiteral literal) {
                String text = temporalText(literal);
                if (text != null) requireMilliseconds(text);
                if (literal instanceof SqlIntervalLiteral interval) requireMillisecondInterval(interval);
                return literal;
            }

            @Override
            public SqlNode visit(SqlCall call) {
                if (call.getKind() == SqlKind.CAST
                        && call.operandCount() == 2
                        && call.operand(0) instanceof SqlLiteral literal
                        && literal.getTypeName().getFamily() == SqlTypeFamily.CHARACTER
                        && call.operand(1) instanceof SqlDataTypeSpec type
                        && isTemporal(type.getTypeName().getSimple())) {
                    requireMilliseconds(literal.toValue());
                }
                return super.visit(call);
            }
        });
    }

    /**
     * Throws when {@code rel} compares a time or timestamp with a character literal (which Calcite
     * coerces with a CAST) that has more than three fractional digits.
     */
    static void checkCoercions(RelNode rel) {
        RexShuttle casts = new RexShuttle() {
            @Override
            public RexNode visitCall(RexCall call) {
                if (call.getKind() == SqlKind.CAST
                        && isTemporal(call.getType().getSqlTypeName().getName())
                        && call.getOperands().get(0) instanceof RexLiteral literal
                        && SqlTypeName.CHAR_TYPES.contains(literal.getTypeName())) {
                    requireMilliseconds(literal.getValueAs(String.class));
                }
                if (comparesUntyped(call)) {
                    for (RexNode operand : call.getOperands()) {
                        if (operand instanceof RexLiteral literal) requireMilliseconds(literalText(literal));
                    }
                }
                return super.visitCall(call);
            }
        };
        rel.accept(new RelShuttleImpl() {
            @Override
            protected RelNode visitChild(RelNode parent, int i, RelNode child) {
                child.accept(casts);
                return super.visitChild(parent, i, child);
            }

            @Override
            public RelNode visit(RelNode other) {
                other.accept(casts);
                return super.visit(other);
            }
        });
        rel.accept(casts);
    }

    /**
     * Whether {@code call} compares an operand Calcite types as ANY: a time zone or nanosecond
     * timestamp column, which it compares with a character literal as it is.
     */
    private static boolean comparesUntyped(RexCall call) {
        if (!call.isA(SqlKind.COMPARISON) && call.getKind() != SqlKind.SEARCH) return false;
        return call.getOperands().stream().anyMatch(o -> o.getType().getSqlTypeName() == SqlTypeName.ANY);
    }

    /** A character literal's value, or the text of a SEARCH's values; null for any other literal. */
    private static String literalText(RexLiteral literal) {
        if (SqlTypeName.CHAR_TYPES.contains(literal.getTypeName())) return literal.getValueAs(String.class);
        return literal.getTypeName() == SqlTypeName.SARG ? String.valueOf(literal.getValue()) : null;
    }

    private static boolean isTemporal(String typeName) {
        String name = typeName.toUpperCase(Locale.ROOT);
        return name.equals("TIMESTAMP") || name.equals("TIME");
    }

    private static void requireMilliseconds(String text) {
        if (text != null && fractionDigits(text) > MAX_FRACTION_DIGITS) {
            throw new IllegalArgumentException("Time or timestamp literal '" + text
                    + "' has more than 3 fractional digits; Calcite compares times and timestamps at"
                    + " millisecond precision and would truncate it. Write at most milliseconds.");
        }
    }

    /** Throws when a day-time interval literal has more than three fractional second digits. */
    private static void requireMillisecondInterval(SqlIntervalLiteral literal) {
        SqlIntervalLiteral.IntervalValue value = literal.getValueAs(SqlIntervalLiteral.IntervalValue.class);
        Matcher m = INTERVAL_FRACTION.matcher(value.getIntervalLiteral());
        if (m.find() && m.group(1).replaceAll("0+$", "").length() > MAX_FRACTION_DIGITS) {
            throw new IllegalArgumentException("Interval literal '" + value.getIntervalLiteral()
                    + "' has more than 3 fractional second digits; Calcite holds intervals in milliseconds"
                    + " and would truncate it. Write at most milliseconds.");
        }
    }

    /** The fractional seconds of an interval literal's text. */
    private static final Pattern INTERVAL_FRACTION = Pattern.compile("\\.(\\d+)\\s*$");

    /** The text of a time or timestamp literal, or null for any other literal. */
    private static String temporalText(SqlLiteral literal) {
        if (literal instanceof SqlTimestampLiteral || literal instanceof SqlTimeLiteral) {
            return literal.toValue();
        }
        if (literal instanceof SqlUnknownLiteral unknown
                && unknown.tag.toUpperCase(Locale.ROOT).startsWith("TIME")) {
            return unknown.getValue();
        }
        return null;
    }

    /** The most fractional second digits of a time in {@code text} (a SEARCH's text holds several). */
    private static int fractionDigits(String text) {
        Matcher m = FRACTION.matcher(text);
        int most = 0;
        while (m.find()) most = Math.max(most, m.group(1).replaceAll("0+$", "").length());
        return most;
    }
}
