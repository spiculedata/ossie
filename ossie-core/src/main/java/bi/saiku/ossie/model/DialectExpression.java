/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.model;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One {@code expression.nonportable_dialects[]} entry ({@code expression.dialects[]} in legacy
 * documents): an expression in a named vendor or third-party language. Ossie treats every dialect
 * as opaque, including an entry named {@code OSSIE_SQL_2026}; the portable form lives in {@link
 * Expression#getSql()}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DialectExpression {

    /** Dialect token of legacy Saiku and ANSI-flavoured documents. Opaque to Ossie. */
    public static final String ANSI_SQL = "ANSI_SQL";

    /** Name of Ossie's portable language. As a dialect entry it is opaque in 0.3.0.dev0. */
    public static final String OSSIE_SQL_2026 = "OSSIE_SQL_2026";

    private String dialect;
    private String expression;

    public DialectExpression() {}

    public DialectExpression(String dialect, String expression) {
        this.dialect = dialect;
        this.expression = expression;
    }

    public String getDialect() {
        return dialect;
    }

    public void setDialect(String v) {
        this.dialect = v;
    }

    public String getExpression() {
        return expression;
    }

    public void setExpression(String v) {
        this.expression = v;
    }
}
