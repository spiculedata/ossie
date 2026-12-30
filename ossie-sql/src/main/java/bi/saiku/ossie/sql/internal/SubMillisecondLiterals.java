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
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlTimeLiteral;
import org.apache.calcite.sql.SqlTimestampLiteral;
import org.apache.calcite.sql.SqlUnknownLiteral;
import org.apache.calcite.sql.util.SqlShuttle;

/**
 * Rejects a {@code TIMESTAMP} or {@code TIME} literal with more than three fractional digits
 * (trailing zeros apart) in SQL run on a connection that holds an Ossie schema.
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
                if (text != null && fractionDigits(text) > MAX_FRACTION_DIGITS) {
                    throw new IllegalArgumentException("Time or timestamp literal '" + text
                            + "' has more than 3 fractional digits; Calcite compares times and timestamps at"
                            + " millisecond precision and would truncate it. Write at most milliseconds.");
                }
                return literal;
            }
        });
    }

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

    private static int fractionDigits(String text) {
        Matcher m = FRACTION.matcher(text);
        return m.find() ? m.group(1).replaceAll("0+$", "").length() : 0;
    }
}
