/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.parser.SqlParseException;
import org.apache.calcite.sql.parser.SqlParser;
import org.apache.calcite.sql.parser.SqlParserPos;
import org.apache.calcite.sql.util.SqlBasicVisitor;
import org.apache.calcite.sql2rel.SqlToRelConverter;

/**
 * Splits the long IN lists of a view's SQL so that Calcite keeps them as predicates.
 *
 * <p>Calcite expands a view ({@code ToRelContext.expandView}) with a converter configuration of
 * its own, which {@link InListConversion}'s hook does not reach, so an IN list of {@value
 * SqlToRelConverter#DEFAULT_IN_SUB_QUERY_THRESHOLD} or more values in a metric's expression would
 * become a join with a {@code VALUES} relation, which gives wrong results on a Postgres {@code
 * CHAR(n)} column (see {@link InListConversion}). Each such list is rewritten in place as terms
 * of at most {@value #MAX_VALUES_PER_TERM} values: {@code x IN (...)} as an OR of IN terms, {@code
 * x NOT IN (...)} as an AND of NOT IN terms, joined as a balanced tree. Both are equivalent to the
 * original under SQL's three-valued logic, NULLs in the list included. The rest of the text is
 * left as written.
 */
final class ViewInLists {

    /** Most values per term: one below the size at which Calcite converts a list to a join. */
    static final int MAX_VALUES_PER_TERM = SqlToRelConverter.DEFAULT_IN_SUB_QUERY_THRESHOLD - 1;

    private ViewInLists() {}

    /**
     * {@code sql} with each long IN list split; {@code sql} itself when it has none or does not
     * parse (Calcite then reports the error when it expands the view). Parsed with Calcite's
     * default parser configuration, the one it expands views with.
     */
    static String split(String sql) {
        SqlNode query;
        try {
            query = SqlParser.create(sql, SqlParser.config()).parseQuery();
        } catch (SqlParseException e) {
            return sql;
        }
        List<SqlCall> lists = longLists(query);
        if (lists.isEmpty()) return sql;
        Text text = new Text(sql);
        StringBuilder out = new StringBuilder();
        int copied = 0;
        for (SqlCall in : lists) {
            int start = text.start(in.getParserPosition());
            if (start < copied) continue; // nested in a list already rewritten
            out.append(sql, copied, start).append(rewrite(in, text));
            copied = text.end(in.getParserPosition());
        }
        return out.append(sql.substring(copied)).toString();
    }

    /** IN and NOT IN calls with a value list longer than one term, in text order. */
    private static List<SqlCall> longLists(SqlNode query) {
        List<SqlCall> found = new ArrayList<>();
        query.accept(new SqlBasicVisitor<Void>() {
            @Override
            public Void visit(SqlCall call) {
                boolean in = call.getKind() == SqlKind.IN || call.getKind() == SqlKind.NOT_IN;
                if (in && call.operand(1) instanceof SqlNodeList values && values.size() > MAX_VALUES_PER_TERM) {
                    found.add(call);
                }
                return super.visit(call);
            }
        });
        found.sort(Comparator.comparingInt((SqlCall c) -> c.getParserPosition().getLineNum())
                .thenComparingInt(c -> c.getParserPosition().getColumnNum()));
        return found;
    }

    private static String rewrite(SqlCall in, Text text) {
        boolean negated = in.getKind() == SqlKind.NOT_IN;
        String operand = text.of(in.operand(0)) + (negated ? " NOT IN (" : " IN (");
        List<SqlNode> values = ((SqlNodeList) in.operand(1)).getList();
        List<String> terms = new ArrayList<>();
        for (int i = 0; i < values.size(); i += MAX_VALUES_PER_TERM) {
            List<String> part = values.subList(i, Math.min(i + MAX_VALUES_PER_TERM, values.size())).stream()
                    .map(text::of)
                    .toList();
            terms.add(operand + String.join(", ", part) + ")");
        }
        return join(terms, negated ? " AND " : " OR ", 0, terms.size());
    }

    /** {@code terms[from, to)} joined with {@code op} as a balanced, parenthesised tree. */
    private static String join(List<String> terms, String op, int from, int to) {
        if (to - from == 1) return terms.get(from);
        int middle = (from + to) >>> 1;
        return "(" + join(terms, op, from, middle) + op + join(terms, op, middle, to) + ")";
    }

    /** Maps parser positions (1-based lines and columns, inclusive ends) to offsets in the text. */
    private static final class Text {
        private final String sql;
        private final List<Integer> lineStarts = new ArrayList<>();

        Text(String sql) {
            this.sql = sql;
            lineStarts.add(0);
            for (int i = 0; i < sql.length(); i++) if (sql.charAt(i) == '\n') lineStarts.add(i + 1);
        }

        int start(SqlParserPos pos) {
            return lineStarts.get(pos.getLineNum() - 1) + pos.getColumnNum() - 1;
        }

        int end(SqlParserPos pos) {
            return lineStarts.get(pos.getEndLineNum() - 1) + pos.getEndColumnNum();
        }

        String of(SqlNode node) {
            return sql.substring(start(node.getParserPosition()), end(node.getParserPosition()));
        }
    }
}
