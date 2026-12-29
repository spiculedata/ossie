/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.DialectExpression;
import bi.saiku.ossie.model.Expression;
import bi.saiku.ossie.model.Field;
import bi.saiku.ossie.model.Metric;
import bi.saiku.ossie.model.SemanticModel;
import bi.saiku.ossie.sql.OssieSql2026Rewriter;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;

/**
 * The one place that decides which text of a model {@link Expression} reaches Calcite, shared by
 * the shelf translator, metric views and their return-type inference.
 *
 * <p>An {@code OSSIE_SQL_2026} entry of the expression's {@code dialects} list is the portable form
 * and is preferred; it is rewritten by {@link OssieSql2026Rewriter} so the warehouse evaluates it
 * with Ossie semantics. Otherwise a legacy {@code ANSI_SQL} entry is used verbatim, exactly as
 * before. (A top-level {@code sql} will take the portable role once ossie-core supports it.)
 */
public final class PortableExpressions {

    /** Dialect token of a portable expression in a 0.1.x / 0.2.0.dev0 {@code dialects} list. */
    public static final String OSSIE_SQL_2026 = "OSSIE_SQL_2026";

    /** Dialect token of a legacy, engine-native expression. */
    public static final String ANSI_SQL = "ANSI_SQL";

    /** The chosen source text of an expression and whether it is portable Ossie SQL. */
    public record Choice(String text, boolean isPortable) {}

    private PortableExpressions() {}

    /** The portable entry if present and non-blank, else the ANSI_SQL entry, else null. */
    public static Choice choose(Expression expr) {
        String portable = dialect(expr, OSSIE_SQL_2026);
        if (portable != null) return new Choice(portable, true);
        String ansi = dialect(expr, ANSI_SQL);
        return ansi == null ? null : new Choice(ansi, false);
    }

    /** SQL to hand to Calcite for {@code choice}: rewritten when portable, verbatim otherwise. */
    public static String engineSql(Choice choice, TargetEngine engine) {
        if (choice == null) return null;
        return choice.isPortable() ? OssieSql2026Rewriter.rewrite(choice.text(), engine) : choice.text();
    }

    /** {@link #engineSql(Choice, TargetEngine)} of {@link #choose(Expression)}. */
    public static String engineSql(Expression expr, TargetEngine engine) {
        return engineSql(choose(expr), engine);
    }

    /** True when any field or metric of the model carries a portable expression. */
    public static boolean declaresPortable(SemanticModel model) {
        if (model == null) return false;
        for (Metric m : model.getMetrics()) {
            if (dialect(m.getExpression(), OSSIE_SQL_2026) != null) return true;
        }
        for (Dataset d : model.getDatasets()) {
            for (Field f : d.getFields()) {
                if (dialect(f.getExpression(), OSSIE_SQL_2026) != null) return true;
            }
        }
        return false;
    }

    /** First non-blank entry of {@code dialect} in the expression's dialect list, or null. */
    private static String dialect(Expression expr, String dialect) {
        if (expr == null || expr.getDialects() == null) return null;
        for (DialectExpression de : expr.getDialects()) {
            if (de == null || de.getDialect() == null) continue;
            if (!dialect.equalsIgnoreCase(de.getDialect())) continue;
            String text = de.getExpression();
            if (text != null && !text.isBlank()) return text;
        }
        return null;
    }
}
