/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.Relationship;
import bi.saiku.ossie.model.SemanticModel;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The relationship graph of the wide-table specification ({@code wide_table_semantics.md},
 * Section 4): a <b>step</b> crosses a relationship from {@code from} to {@code to} when its
 * declared cardinality is {@code ManyToOne} or {@code OneToOne}, and from {@code to} to {@code
 * from} when it is {@code OneToMany} or {@code OneToOne}, so a step reaches at most one row for
 * each row it starts from. A <b>path</b> is a sequence of steps with no repeated dataset.
 *
 * <p>Dataset names match case-insensitively; results use the model's spelling. Relationships naming
 * an undeclared dataset, self-relationships, and relationships with an unknown cardinality take no
 * part.
 */
final class DirectedPaths {

    /**
     * One step across {@code relationship}, from dataset {@code start} to dataset {@code end}
     * (model spelling). {@code forward} is true when it goes from the relationship's {@code from}
     * to its {@code to}.
     */
    record Step(Relationship relationship, String start, String end, boolean forward) {

        /** The relationship's key fields on the side the step starts from. */
        List<String> startKeys() {
            return forward ? relationship.getFromColumns() : relationship.getToColumns();
        }

        /** The relationship's key fields on the side the step ends at. */
        List<String> endKeys() {
            return forward ? relationship.getToColumns() : relationship.getFromColumns();
        }
    }

    private final Map<String, String> spelling = new HashMap<>();
    private final Map<String, List<Step>> steps = new HashMap<>();
    private final Map<String, Set<String>> undirected = new HashMap<>();

    DirectedPaths(SemanticModel model) {
        for (Dataset ds : model.getDatasets()) {
            if (ds != null && ds.getName() != null) spelling.put(key(ds.getName()), ds.getName());
        }
        for (Relationship rel : model.getRelationships()) addRelationship(rel);
    }

    private void addRelationship(Relationship rel) {
        if (rel == null || rel.getFrom() == null || rel.getTo() == null) return;
        String from = spelling.get(key(rel.getFrom()));
        String to = spelling.get(key(rel.getTo()));
        if (from == null || to == null || from.equals(to)) return;
        undirected.computeIfAbsent(key(from), k -> new HashSet<>()).add(key(to));
        undirected.computeIfAbsent(key(to), k -> new HashSet<>()).add(key(from));
        String cardinality = rel.getEffectiveCardinality();
        boolean isOneToOne = Relationship.ONE_TO_ONE.equals(cardinality);
        if (isOneToOne || Relationship.MANY_TO_ONE.equals(cardinality)) add(new Step(rel, from, to, true));
        if (isOneToOne || Relationship.ONE_TO_MANY.equals(cardinality)) add(new Step(rel, to, from, false));
    }

    private void add(Step step) {
        steps.computeIfAbsent(key(step.start()), k -> new ArrayList<>()).add(step);
    }

    /** Whether a path leads from {@code start} to {@code end} (always true for one dataset). */
    boolean reaches(String start, String end) {
        String target = key(end);
        Set<String> seen = new HashSet<>(Set.of(key(start)));
        Deque<String> queue = new ArrayDeque<>(seen);
        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (current.equals(target)) return true;
            for (Step step : steps.getOrDefault(current, List.of())) {
                if (seen.add(key(step.end()))) queue.add(key(step.end()));
            }
        }
        return false;
    }

    /**
     * Up to {@code limit} distinct paths from {@code start} to {@code end}; one empty path when
     * they are the same dataset.
     */
    List<List<Step>> paths(String start, String end, int limit) {
        List<List<Step>> found = new ArrayList<>();
        Set<String> visited = new LinkedHashSet<>(List.of(key(start)));
        collect(key(start), key(end), visited, new ArrayDeque<>(), found, limit);
        return List.copyOf(found);
    }

    private void collect(
            String current, String target, Set<String> visited, Deque<Step> path, List<List<Step>> found, int limit) {
        if (found.size() >= limit) return;
        if (current.equals(target)) {
            found.add(List.copyOf(path));
            return;
        }
        for (Step step : steps.getOrDefault(current, List.of())) {
            String next = key(step.end());
            if (!visited.add(next)) continue;
            path.addLast(step);
            collect(next, target, visited, path, found, limit);
            path.removeLast();
            visited.remove(next);
        }
    }

    /**
     * Whether a chain of relationships crossed in any direction connects the two datasets, for
     * diagnostics: such datasets are related, but only across a step towards a many side.
     */
    boolean connectedIgnoringDirection(String a, String b) {
        Set<String> seen = new HashSet<>(Set.of(key(a)));
        Deque<String> queue = new ArrayDeque<>(seen);
        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (current.equals(key(b))) return true;
            for (String next : undirected.getOrDefault(current, Set.of())) {
                if (seen.add(next)) queue.add(next);
            }
        }
        return false;
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
