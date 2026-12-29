/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.semantics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import bi.saiku.ossie.sql.OssieSql2026Rewriter;
import bi.saiku.ossie.sql.OssieSql2026Rewriter.TargetEngine;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.calcite.sql.parser.SqlParser;
import org.junit.jupiter.api.Test;

/**
 * Measures our expression pipeline against Apache Ossie's OSSIE_SQL_2026 grammar fixtures
 * (compliance/expressions/valid.txt and invalid.txt, vendored at upstream commit
 * ea92bb72733e9adf9ec3b1be3b213986422ad3df — see upstream-compliance/README.md).
 *
 * <p>"Before" is what the engine did until now: hand the text to Calcite's parser. "After" is the
 * rewriter followed by Calcite's parser on its output. This is a parse-level check only: a line
 * that parses can still fail validation (for example a function outside Calcite's standard operator
 * table), and a rejected invalid line may be rejected for a different reason than upstream intends.
 *
 * <p>Known mismatches are pinned, each with a reason, in expected-failures-valid.txt (valid lines we
 * reject) and expected-failures-invalid.txt (invalid lines we accept), so a change in either
 * direction fails this test until the pin is updated.
 */
class ExpressionComplianceTest {

    private static final String DIR = "/upstream-compliance/expressions/";

    @Test
    void validLinesMatchPinnedExpectedFailures() throws IOException {
        List<String> lines = fixture("valid.txt");
        Set<String> rejectedAfter = new LinkedHashSet<>();
        Set<String> rejectedBefore = new LinkedHashSet<>();
        for (String line : lines) {
            if (!acceptedAfterOnEveryEngine(line)) rejectedAfter.add(line);
            if (!acceptedBefore(line)) rejectedBefore.add(line);
        }
        report("valid.txt accepted", lines.size(), rejectedBefore.size(), rejectedAfter.size());
        assertPinned("expected-failures-valid.txt", rejectedAfter);
    }

    @Test
    void invalidLinesMatchPinnedExpectedFailures() throws IOException {
        List<String> lines = fixture("invalid.txt");
        Set<String> acceptedAfter = new LinkedHashSet<>();
        Set<String> acceptedBefore = new LinkedHashSet<>();
        for (String line : lines) {
            if (acceptedAfterOnAnyEngine(line)) acceptedAfter.add(line);
            if (acceptedBefore(line)) acceptedBefore.add(line);
        }
        report("invalid.txt rejected", lines.size(), acceptedBefore.size(), acceptedAfter.size());
        assertPinned("expected-failures-invalid.txt", acceptedAfter);
    }

    private static void report(String what, int total, int missBefore, int missAfter) {
        System.out.printf(
                "[ossie-compliance] %s: before %d/%d, after %d/%d%n",
                what, total - missBefore, total, total - missAfter, total);
    }

    private static boolean acceptedBefore(String line) {
        return parses(line);
    }

    /**
     * Every known engine. {@link TargetEngine#OTHER} is left out: it deliberately rejects constructs
     * whose Ossie meaning needs an engine-specific form (DAYOFWEEK).
     */
    private static boolean acceptedAfterOnEveryEngine(String line) {
        for (TargetEngine e : TargetEngine.values()) {
            if (e != TargetEngine.OTHER && !acceptedAfter(line, e)) return false;
        }
        return true;
    }

    private static boolean acceptedAfterOnAnyEngine(String line) {
        for (TargetEngine e : TargetEngine.values()) {
            if (acceptedAfter(line, e)) return true;
        }
        return false;
    }

    private static boolean acceptedAfter(String line, TargetEngine engine) {
        try {
            return parses(OssieSql2026Rewriter.rewrite(line, engine));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean parses(String expression) {
        try {
            SqlParser.create(expression, SqlParser.config()).parseExpression();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void assertPinned(String pinFile, Set<String> actual) throws IOException {
        Map<String, String> pinned = new LinkedHashMap<>();
        for (String line : raw(pinFile)) {
            int tab = line.indexOf('\t');
            if (tab < 0) fail(pinFile + ": line has no TAB-separated reason: " + line);
            pinned.put(line.substring(0, tab), line.substring(tab + 1).strip());
        }
        List<String> unexpected = new ArrayList<>();
        for (String a : actual) if (!pinned.containsKey(a)) unexpected.add(a);
        List<String> fixed = new ArrayList<>();
        for (String p : pinned.keySet()) if (!actual.contains(p)) fixed.add(p);
        if (!unexpected.isEmpty() || !fixed.isEmpty()) {
            fail(pinFile + " is out of date.\n  newly failing: " + unexpected + "\n  now passing: " + fixed);
        }
        for (Map.Entry<String, String> e : pinned.entrySet()) {
            if (e.getValue().isEmpty()) fail(pinFile + ": no reason given for " + e.getKey());
        }
        assertEquals(pinned.size(), actual.size());
    }

    private static List<String> fixture(String name) throws IOException {
        List<String> out = new ArrayList<>();
        for (String line : raw(name)) out.add(line);
        return out;
    }

    /** Non-blank lines that do not start with '#'. */
    private static List<String> raw(String name) throws IOException {
        try (InputStream in = ExpressionComplianceTest.class.getResourceAsStream(DIR + name)) {
            if (in == null) throw new IOException("missing fixture " + DIR + name);
            List<String> out = new ArrayList<>();
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                String s = line.stripTrailing();
                if (s.isBlank() || s.stripLeading().startsWith("#")) continue;
                out.add(s);
            }
            return out;
        }
    }
}
