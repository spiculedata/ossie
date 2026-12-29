/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.OssieVersions;
import bi.saiku.ossie.model.DialectExpression;
import bi.saiku.ossie.model.Expression;
import bi.saiku.ossie.sql.OssieSql2026Rewriter;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;

/**
 * Decides, by document version, which text of a model {@link Expression} reaches Calcite and how
 * far OSSIE_SQL_2026 semantics reach.
 *
 * <ul>
 *   <li>{@code 0.3.0.dev0} and later: every expression is portable. Its top-level {@code sql} is
 *       resolved by {@link FieldNameResolver} and rewritten for the target engine there; {@code
 *       nonportable_dialects} are never executed. The Ossie pushdown dialects and type system
 *       ({@link #usesOssieSemantics}) apply to the whole connection.
 *   <li>{@code 0.2.0.dev0}: an expression with an {@code ANSI_SQL} entry runs that entry
 *       verbatim, exactly as before OSSIE_SQL_2026 support (zero regressions: the connection keeps
 *       the legacy 19-digit type system, under which a rewrite could fail). Only an expression with
 *       no ANSI_SQL entry uses its {@code OSSIE_SQL_2026} entry (which ossie-core also copies into
 *       {@code sql}), rewritten by {@link OssieSql2026Rewriter}; such expressions did not run at all
 *       before. Only the text is rewritten: default NULL placement and 38-digit DECIMALs are not
 *       guaranteed.
 *   <li>{@code 0.1.x} (and documents without a version): every dialect entry is opaque; the {@code
 *       ANSI_SQL} entry is used verbatim, exactly as before OSSIE_SQL_2026 support.
 * </ul>
 *
 * <p>This class serves the legacy path ({@link LegacyShelfExpressions}, legacy metric views).
 */
public final class PortableExpressions {

    /** The chosen source text of an expression and whether it is portable Ossie SQL. */
    public record Choice(String text, boolean isPortable) {}

    private PortableExpressions() {}

    /**
     * True when documents of {@code documentVersion} get the Ossie pushdown dialects and type
     * system (connection-wide NULL placement and 38-digit DECIMALs): {@code 0.3.0.dev0} and later.
     */
    public static boolean usesOssieSemantics(String documentVersion) {
        return OssieVersions.usesFieldNameResolution(documentVersion);
    }

    /**
     * For a legacy document: the first non-blank ANSI_SQL entry (verbatim), else the portable text
     * when the version allows one ({@code 0.2.0.dev0}), else null.
     */
    public static Choice choose(Expression expr, String documentVersion) {
        if (expr == null) return null;
        String ansi = dialect(expr, DialectExpression.ANSI_SQL);
        if (ansi != null) return new Choice(ansi, false);
        if (!OssieVersions.V0_2_0_DEV0.equals(documentVersion)) return null;
        String portable = portableText(expr);
        return portable == null ? null : new Choice(portable, true);
    }

    /** SQL to hand to Calcite for {@code choice}: rewritten when portable, verbatim otherwise. */
    public static String engineSql(Choice choice, TargetEngine engine) {
        if (choice == null) return null;
        return choice.isPortable() ? OssieSql2026Rewriter.rewrite(choice.text(), engine) : choice.text();
    }

    /** A 0.2.0.dev0 expression's portable text: its {@code sql}, else its OSSIE_SQL_2026 entry. */
    private static String portableText(Expression expr) {
        String sql = expr.getSql();
        if (sql != null && !sql.isBlank()) return sql;
        return dialect(expr, DialectExpression.OSSIE_SQL_2026);
    }

    /** First non-blank entry of {@code dialect} in the expression's dialect list, or null. */
    private static String dialect(Expression expr, String dialect) {
        if (expr.getNonportableDialects() == null) return null;
        for (DialectExpression de : expr.getNonportableDialects()) {
            if (de == null || de.getDialect() == null) continue;
            if (!dialect.equalsIgnoreCase(de.getDialect())) continue;
            String text = de.getExpression();
            if (text != null && !text.isBlank()) return text;
        }
        return null;
    }
}
