/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.math.BigDecimal;
import java.sql.SQLDataException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import org.apache.calcite.DataContext;
import org.apache.calcite.avatica.util.DateTimeUtils;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.sql.type.SqlTypeUtil;

/**
 * Checks the values bound to a statement's parameters when it is executed (see {@link
 * ParameterFit}). A statement fails, rather than use a value other than the one bound, when:
 *
 * <ul>
 *   <li>a value does not fit the integer, DECIMAL or floating-point type of its parameter: it has a
 *       fraction for an integer type, is outside the type's range, or has more places or digits than
 *       the DECIMAL holds (not checked for an operand of a comparison the warehouse evaluates);
 *   <li>a value bound to a numeric parameter is not a number, such as the string {@code 'abc'};
 *   <li>a date or time value is bound to a parameter that an unrecognised warehouse receives: Calcite
 *       passes it on as its internal number (days or milliseconds), which warehouses refuse or
 *       compare as a number. Recognised warehouses receive it as text ({@link DatetimeParameters}).
 * </ul>
 */
public final class ParameterValues {

    /** Part of the error for a value that does not fit its parameter's type. */
    static final String FIT_ERROR = "does not fit";

    private static final BigDecimal MAX_DOUBLE = BigDecimal.valueOf(Double.MAX_VALUE);
    private static final BigDecimal MAX_FLOAT = BigDecimal.valueOf(Float.MAX_VALUE);

    /** Fractional digits of a time or timestamp shown in an error: Calcite keeps milliseconds. */
    private static final int MILLISECONDS = 3;

    private ParameterValues() {}

    /** How a parameter is used. Later constants check more; merging keeps the greater. */
    enum Role {
        /** Only an operand of a comparison the warehouse evaluates: compared as bound. */
        COMPARED,
        /** LIMIT or OFFSET of a sort the warehouse evaluates: any BIGINT. */
        LIMIT,
        /** Any other use: the value must fit the parameter's type. */
        VALUE
    }

    /** A parameter to check: its index and type, how it is used, and whether the warehouse receives it. */
    record Use(int index, SqlTypeName type, int precision, int scale, Role role, boolean isPushed) {

        /** The use of a parameter of {@code type}, or null when values of that type are not checked. */
        static Use of(int index, RelDataType type, Role role, boolean isPushed) {
            boolean isChecked = SqlTypeUtil.isNumeric(type) || SqlTypeUtil.isDatetime(type);
            if (!isChecked) return null;
            SqlTypeName name = role == Role.LIMIT ? SqlTypeName.BIGINT : type.getSqlTypeName();
            return new Use(index, name, type.getPrecision(), type.getScale(), role, isPushed);
        }

        /** This use and {@code other} of the same parameter: the stricter one, received by the warehouse if either is. */
        Use merge(Use other) {
            Use strict = role.compareTo(other.role) >= 0 ? this : other;
            return new Use(index, strict.type, strict.precision, strict.scale, strict.role, isPushed || other.isPushed);
        }

        String encode() {
            return index + ":" + type.name() + ":" + precision + ":" + scale + ":" + role.name() + ":" + isPushed;
        }

        static Use decode(String entry) {
            String[] p = entry.split(":");
            return new Use(
                    Integer.parseInt(p[0]),
                    SqlTypeName.valueOf(p[1]),
                    Integer.parseInt(p[2]),
                    Integer.parseInt(p[3]),
                    Role.valueOf(p[4]),
                    Boolean.parseBoolean(p[5]));
        }
    }

    /** The uses as one string, for the generated code. */
    static String spec(Collection<Use> uses) {
        List<String> entries = new ArrayList<>(uses.size());
        for (Use use : uses) entries.add(use.encode());
        return String.join(";", entries);
    }

    /**
     * Called by the generated code: fails if a value bound in {@code root} would not be used as
     * bound (see the class comment). Unchecked, as the generated code declares no exception; the
     * driver reports it as an SQLException.
     */
    public static void check(DataContext root, String spec) {
        for (String entry : spec.split(";")) {
            Use use = Use.decode(entry);
            Object value = root.get("?" + use.index());
            if (value == null) continue;
            String problem = problem(use, value, maxPrecision(root));
            if (problem != null) {
                String message = "Parameter " + (use.index() + 1) + " is " + show(use, value) + ", which " + problem;
                throw new IllegalArgumentException(message, new SQLDataException(message));
            }
        }
    }

    /** Why {@code value} cannot be used as bound, or null when it can. */
    private static String problem(Use use, Object value, int maxPrecision) {
        if (SqlTypeName.DATETIME_TYPES.contains(use.type())) return datetimeProblem(use, value);
        if (isNonFinite(value)) {
            return isApproximate(use) ? null : doesNotFit(use, "an exact numeric type cannot hold it");
        }
        BigDecimal number = number(value);
        if (number == null) return "is not a number, but the parameter is used as " + typeName(use) + " here";
        if (use.role() == Role.COMPARED || fits(number, use)) return null;
        String advice = use.role() == Role.LIMIT
                ? "LIMIT and OFFSET take a whole number from 0 to " + Long.MAX_VALUE
                : castAdvice(number, maxPrecision);
        return doesNotFit(use, advice);
    }

    private static String doesNotFit(Use use, String advice) {
        return FIT_ERROR + " the type it is given here, " + typeName(use) + ", and would be changed; " + advice;
    }

    private static boolean isNonFinite(Object value) {
        return (value instanceof Double || value instanceof Float) && !Double.isFinite(((Number) value).doubleValue());
    }

    private static boolean isApproximate(Use use) {
        return use.type() == SqlTypeName.DOUBLE || use.type() == SqlTypeName.FLOAT || use.type() == SqlTypeName.REAL;
    }

    /** Most digits of a DECIMAL in this statement's type system. */
    private static int maxPrecision(DataContext root) {
        return root.getTypeFactory().getTypeSystem().getMaxPrecision(SqlTypeName.DECIMAL);
    }

    private static String datetimeProblem(Use use, Object value) {
        if (!use.isPushed() || !(value instanceof Number)) return null;
        String type = use.type().getSpaceName();
        return "the warehouse would receive as the number " + value + " here; bind the value as a string and write"
                + " CAST(? AS " + type + "), or write it as a literal";
    }

    /** {@code value} as a number, or null when it is not one. */
    private static BigDecimal number(Object value) {
        if (value instanceof BigDecimal bd) return bd;
        if (value instanceof Double || value instanceof Float)
            return BigDecimal.valueOf(((Number) value).doubleValue());
        if (value instanceof Number n) return new BigDecimal(n.toString());
        if (value instanceof String s) {
            try {
                return new BigDecimal(s.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static boolean fits(BigDecimal value, Use use) {
        BigDecimal stripped = value.stripTrailingZeros();
        return switch (use.type()) {
            case TINYINT -> isIntegralWithin(stripped, Byte.MIN_VALUE, Byte.MAX_VALUE);
            case SMALLINT -> isIntegralWithin(stripped, Short.MIN_VALUE, Short.MAX_VALUE);
            case INTEGER -> isIntegralWithin(stripped, Integer.MIN_VALUE, Integer.MAX_VALUE);
            case BIGINT -> isIntegralWithin(stripped, Long.MIN_VALUE, Long.MAX_VALUE);
            case DECIMAL ->
                Math.max(stripped.scale(), 0) <= use.scale()
                        && stripped.precision() - stripped.scale() <= use.precision() - use.scale();
            case REAL, FLOAT -> stripped.abs().compareTo(MAX_FLOAT) <= 0;
            case DOUBLE -> stripped.abs().compareTo(MAX_DOUBLE) <= 0;
            default -> true;
        };
    }

    private static boolean isIntegralWithin(BigDecimal value, long min, long max) {
        return value.scale() <= 0
                && value.compareTo(BigDecimal.valueOf(min)) >= 0
                && value.compareTo(BigDecimal.valueOf(max)) <= 0;
    }

    /** A cast that holds {@code value}, when a DECIMAL here can. */
    private static String castAdvice(BigDecimal value, int maxPrecision) {
        BigDecimal stripped = value.stripTrailingZeros();
        int scale = Math.max(stripped.scale(), 0);
        int precision = Math.max(stripped.precision() - stripped.scale(), 1) + scale;
        if (precision > maxPrecision) return "no DECIMAL here holds it (at most " + maxPrecision + " digits)";
        return "cast the parameter to a type that holds the value, for example CAST(? AS DECIMAL(" + precision + ", "
                + scale + "))";
    }

    private static String typeName(Use use) {
        if (use.type() == SqlTypeName.DECIMAL) return "DECIMAL(" + use.precision() + ", " + use.scale() + ")";
        return use.type().getSpaceName();
    }

    private static String show(Use use, Object value) {
        if (value instanceof CharSequence) return "'" + value + "'";
        if (value instanceof Number n && SqlTypeName.DATETIME_TYPES.contains(use.type())) {
            return "the " + use.type().getSpaceName() + " " + datetime(use.type(), n);
        }
        if (value instanceof Number) return value.toString();
        return "a " + value.getClass().getSimpleName().toLowerCase(Locale.ROOT) + " " + value;
    }

    /** Calcite's internal form of a date or time, as text. */
    private static String datetime(SqlTypeName type, Number internal) {
        return switch (type) {
            case DATE -> DateTimeUtils.unixDateToString(internal.intValue());
            case TIME, TIME_WITH_LOCAL_TIME_ZONE -> DateTimeUtils.unixTimeToString(internal.intValue(), MILLISECONDS);
            default -> DateTimeUtils.unixTimestampToString(internal.longValue(), MILLISECONDS);
        };
    }
}
