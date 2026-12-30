/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.calcite.avatica.util.TimeUnitRange;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlCharStringLiteral;
import org.apache.calcite.sql.SqlIntervalQualifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNumericLiteral;
import org.apache.calcite.sql.util.SqlShuttle;

/**
 * Bottom-up rewrite of the OSSIE_SQL_2026 constructs whose meaning engines disagree on. See
 * {@link bi.saiku.ossie.sql.OssieSql2026Rewriter} for the rules. Replacement nodes are built from
 * small SQL templates over the (already rewritten) operands, and are not visited again.
 */
public final class Sql2026Shuttle extends SqlShuttle {

    /** DATE_PART parts that mean the same as the EXTRACT unit of the same name. */
    private static final Map<String, String> DATE_PART_UNITS = Map.of(
            "year", "YEAR",
            "quarter", "QUARTER",
            "month", "MONTH",
            "day", "DAY",
            "hour", "HOUR",
            "minute", "MINUTE",
            "second", "SECOND",
            "dayofyear", "DOY");

    /** Exact one that turns an integer dividend into a DECIMAL one. */
    private static final String EXACT_ONE = "1.0";

    /** Exact one with six decimal places, for MySQL's division scale (see {@link #trueDivision}). */
    private static final String MYSQL_EXACT_ONE = "1.000000";

    private final TargetEngine engine;

    public Sql2026Shuttle(TargetEngine engine) {
        this.engine = engine;
    }

    @Override
    public SqlNode visit(SqlCall call) {
        SqlNode visited = super.visit(call);
        if (!(visited instanceof SqlCall c)) return visited;
        if (c.getKind() == SqlKind.DIVIDE) return trueDivision(c);
        if (c.getKind() == SqlKind.EXTRACT) return extract(c);
        String name = c.getOperator().getName().toUpperCase(Locale.ROOT);
        return switch (name) {
            case "ROUND" -> round(c);
            case "GREATEST" -> greatestOrLeast(c, ">=");
            case "LEAST" -> greatestOrLeast(c, "<=");
            case "DATE_PART" -> datePart(c);
            case "DAYOFWEEK" -> c.operandCount() == 1 ? isoDayOfWeek(c.operand(0)) : c;
            case "DATE_TRUNC" -> DateTruncExpansion.expand(c, engine);
            case "DATEDIFF" -> dateDiff(c);
            default -> c;
        };
    }

    /**
     * {@code x / y} with the dividend multiplied by an exact one. MySQL gives a DECIMAL quotient
     * only {@code div_precision_increment} (default 4) more decimal places than the dividend, so
     * there the factor has six places ({@code 1 / 3} is {@code 0.3333333333}, not {@code
     * 0.33333}); Calcite pushes it down as a cast of the dividend to a scale-6 DECIMAL. Other
     * engines keep a quotient's scale and use {@code 1.0}.
     */
    private SqlNode trueDivision(SqlCall c) {
        String one = engine == TargetEngine.MYSQL ? MYSQL_EXACT_ONE : EXACT_ONE;
        return Templates.build("({0}) * " + one + " / ({1})", c.operand(0), c.operand(1));
    }

    private SqlNode round(SqlCall c) {
        int n = c.operandCount();
        if (n < 1 || n > 2) return c;
        // the pushdown dialects of these engines write ROUND of a DOUBLE half away from zero
        // themselves, without repeating its argument (NumericUnparse)
        if (engine != TargetEngine.OTHER) return c;
        boolean isLiteralScale = n == 2 && isIntegerLiteral(c.operand(1));
        String factor = n == 1 ? "1" : isLiteralScale ? exactFactor(c.operand(1)) : "POWER(10, {1})";
        String y = "(ABS({0}) * " + factor + ")";
        String template = "SIGN({0}) * (FLOOR(" + y + ") + CASE WHEN " + y + " - FLOOR(" + y
                + ") >= 0.5 THEN 1 ELSE 0 END) * 1.0 / " + factor;
        return n == 1 ? Templates.build(template, c.operand(0)) : Templates.build(template, c.operand(0), c.operand(1));
    }

    private static boolean isIntegerLiteral(SqlNode node) {
        return node instanceof SqlNumericLiteral lit && lit.isExact() && lit.isInteger();
    }

    /** 10^d as an exact literal for an integer literal d (a fraction such as 0.01 for d < 0). */
    private static String exactFactor(SqlNode scale) {
        int d = ((SqlNumericLiteral) scale).getValueAs(BigDecimal.class).intValueExact();
        return "(" + BigDecimal.ONE.scaleByPowerOfTen(d).toPlainString() + ")";
    }

    private static SqlNode greatestOrLeast(SqlCall c, String cmp) {
        List<SqlNode> args = c.getOperandList();
        if (args.isEmpty()) return c;
        if (args.size() == 1) return args.get(0);
        StringBuilder t = new StringBuilder("CASE WHEN ");
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) t.append(" OR ");
            t.append("({").append(i).append("}) IS NULL");
        }
        t.append(" THEN NULL");
        for (int i = 0; i < args.size() - 1; i++) {
            t.append(" WHEN ");
            for (int j = i + 1; j < args.size(); j++) {
                if (j > i + 1) t.append(" AND ");
                t.append("({")
                        .append(i)
                        .append("}) ")
                        .append(cmp)
                        .append(" ({")
                        .append(j)
                        .append("})");
            }
            t.append(" THEN ({").append(i).append("})");
        }
        // The first argument that is >= (<=) every later one is the result (see class docs).
        t.append(" ELSE ({").append(args.size() - 1).append("}) END");
        return Templates.build(t.toString(), args.toArray(new SqlNode[0]));
    }

    private SqlNode extract(SqlCall c) {
        if (!(c.operand(0) instanceof SqlIntervalQualifier q)) return c;
        // Calcite parses both DAYOFWEEK and DOW to the DOW unit; in OSSIE_SQL_2026 it is ISO.
        if (q.timeUnitRange != TimeUnitRange.DOW) return c;
        return isoDayOfWeek(c.operand(1));
    }

    private SqlNode isoDayOfWeek(SqlNode date) {
        return switch (engine) {
            // Calcite unparses EXTRACT(DOW) as MySQL DAYOFWEEK (Sunday 1 .. Saturday 7).
            case MYSQL -> Templates.build("MOD(EXTRACT(DOW FROM {0}) + 5, 7) + 1", date);
            case POSTGRES, DUCKDB, H2 -> Templates.build("EXTRACT(ISODOW FROM {0})", date);
            case OTHER ->
                throw new IllegalArgumentException(
                        "DAYOFWEEK (the function, EXTRACT or DATE_PART) is the ISO day number"
                                + " in OSSIE_SQL_2026, and the mapping is engine-specific; it is supported on Postgres, DuckDB,"
                                + " MySQL and H2 but the warehouse engine is not recognised from its JDBC URL");
        };
    }

    private SqlNode datePart(SqlCall c) {
        if (c.operandCount() != 2 || !(c.operand(0) instanceof SqlCharStringLiteral part)) return c;
        String p = part.getValueAs(String.class).toLowerCase(Locale.ROOT);
        if (p.equals("dayofweek")) return isoDayOfWeek(c.operand(1));
        String unit = DATE_PART_UNITS.get(p);
        return unit == null ? c : Templates.build("EXTRACT(" + unit + " FROM {0})", c.operand(1));
    }

    private static SqlNode dateDiff(SqlCall c) {
        if (c.operandCount() != 3 || !(c.operand(0) instanceof SqlLiteral part)) return c;
        if (!(part instanceof SqlCharStringLiteral)) return c;
        return DateDiffExpansion.expand(part.getValueAs(String.class), c.operand(1), c.operand(2));
    }

    /**
     * Template expansion: each {@code {i}} of the template is replaced by operand i, unparsed (the
     * template parenthesises it). One pass over the template only, so text inside an operand (for
     * example a string literal {@code '{1}'}) is never substituted again.
     */
    static final class Templates {
        private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\d+)}");

        private Templates() {}

        static SqlNode build(String template, SqlNode... operands) {
            String[] texts = new String[operands.length];
            Matcher m = PLACEHOLDER.matcher(template);
            StringBuilder sql = new StringBuilder(template.length() * 2);
            while (m.find()) {
                int i = Integer.parseInt(m.group(1));
                if (texts[i] == null) texts[i] = Sql2026Text.unparse(operands[i]);
                m.appendReplacement(sql, Matcher.quoteReplacement(texts[i]));
            }
            m.appendTail(sql);
            return Sql2026Text.parse(sql.toString());
        }
    }
}
