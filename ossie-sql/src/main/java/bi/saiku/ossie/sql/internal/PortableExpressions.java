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
 *   <li>{@code 0.2.0.dev0}: an {@code OSSIE_SQL_2026} entry (which ossie-core also copies into
 *       {@code sql}) is portable and preferred; it is rewritten by {@link OssieSql2026Rewriter}.
 *       Only the expression text is rewritten: the connection keeps the dialects and type system it
 *       had before, so default NULL placement and 38-digit DECIMALs are not guaranteed.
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
     * For a legacy document: the portable text when the version allows one ({@code 0.2.0.dev0}),
     * else the first non-blank ANSI_SQL entry, else null.
     */
    public static Choice choose(Expression expr, String documentVersion) {
        if (expr == null) return null;
        if (OssieVersions.V0_2_0_DEV0.equals(documentVersion)) {
            String portable = portableText(expr);
            if (portable != null) return new Choice(portable, true);
        }
        String ansi = dialect(expr, DialectExpression.ANSI_SQL);
        return ansi == null ? null : new Choice(ansi, false);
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
