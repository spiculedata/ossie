/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * A field or metric expression.
 *
 * <ul>
 *   <li>{@link #getSql()} is the portable form, written in {@code OSSIE_SQL_2026}. It is the only
 *       place Ossie expression semantics apply.
 *   <li>{@link #getNonportableDialects()} holds opaque vendor variants (legacy documents call the
 *       list {@code dialects}). An {@code ANSI_SQL} entry read from a legacy document stays here:
 *       it is not promoted to {@code sql}, because the legacy spec never said it meant {@code
 *       OSSIE_SQL_2026}.
 * </ul>
 *
 * <p>Upstream requires at least one of the two.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
@JsonPropertyOrder({"sql", "nonportable_dialects"})
public class Expression {

    private String sql;

    @JsonProperty("nonportable_dialects")
    private List<DialectExpression> nonportableDialects = new ArrayList<>();

    /** The portable {@code OSSIE_SQL_2026} expression, or null. */
    public String getSql() {
        return sql;
    }

    public void setSql(String v) {
        this.sql = v;
    }

    public List<DialectExpression> getNonportableDialects() {
        return nonportableDialects;
    }

    public void setNonportableDialects(List<DialectExpression> v) {
        this.nonportableDialects = v == null ? new ArrayList<>() : v;
    }

    /**
     * Legacy name of {@link #getNonportableDialects()}; returns the same list.
     *
     * @deprecated use {@link #getNonportableDialects()} and, for the portable form, {@link
     *     #getSql()}.
     */
    @Deprecated
    @JsonIgnore
    public List<DialectExpression> getDialects() {
        return nonportableDialects;
    }

    /** @deprecated use {@link #setNonportableDialects(List)}. */
    @Deprecated
    @JsonIgnore
    public void setDialects(List<DialectExpression> v) {
        setNonportableDialects(v);
    }

    /** Append a non-portable dialect entry. */
    public Expression add(String dialect, String expression) {
        this.nonportableDialects.add(new DialectExpression(dialect, expression));
        return this;
    }

    /** The first non-portable entry for {@code dialect} (case-insensitive), or null. */
    public String findDialect(String dialect) {
        for (DialectExpression d : nonportableDialects) {
            if (d != null && d.getDialect() != null && d.getDialect().equalsIgnoreCase(dialect)) {
                return d.getExpression();
            }
        }
        return null;
    }

    /** An expression whose portable form is {@code sql}. */
    public static Expression portable(String sql) {
        Expression e = new Expression();
        e.setSql(sql);
        return e;
    }

    /** An expression with a single non-portable {@code ANSI_SQL} entry (legacy Saiku form). */
    public static Expression ansi(String sql) {
        return new Expression().add(DialectExpression.ANSI_SQL, sql);
    }
}
