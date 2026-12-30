/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.Relationship;
import bi.saiku.ossie.model.SemanticModel;
import bi.saiku.ossie.sql.OssieJoinPathException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The model's datasets as an undirected graph whose edges are its {@code relationships}. Dataset
 * names match case-insensitively; results use the model's spelling. Relationships naming an
 * undeclared dataset, and self-relationships, are ignored.
 *
 * <p>Two questions are answered here:
 *
 * <ul>
 *   <li>{@link #joinPlan}: which datasets a query must put in its FROM list so that {@link
 *       OssieAutoJoinRule} can join every one of them. Intermediate datasets on the shortest
 *       relationship path are added, and each dataset follows one it is related to, the order the
 *       rule's left-deep rebuild needs. Datasets with no path throw {@link OssieJoinPathException}
 *       instead of running as a cross join.
 *   <li>{@link #rejectFanOut}: whether an {@code AGG}-evaluated dataset would repeat once per
 *       joined row because another dataset in the join sits beyond a to-many step.
 * </ul>
 */
final class JoinGraph {

    /** One traversal step: to {@code target} across {@code relationship}, towards a many side or not. */
    private record Step(String target, String relationship, boolean toMany) {}

    /** How many competing join paths an error message lists. */
    private static final int MAX_ALTERNATIVES = 3;

    private final Map<String, String> spelling = new HashMap<>();
    private final Map<String, List<Step>> steps = new HashMap<>();

    JoinGraph(SemanticModel model) {
        for (Dataset ds : model.getDatasets()) {
            if (ds != null && ds.getName() != null) spelling.put(key(ds.getName()), ds.getName());
        }
        for (Relationship rel : model.getRelationships()) addRelationship(rel);
    }

    private void addRelationship(Relationship rel) {
        if (rel == null || rel.getFrom() == null || rel.getTo() == null) return;
        String from = key(rel.getFrom());
        String to = key(rel.getTo());
        if (!spelling.containsKey(from) || !spelling.containsKey(to) || from.equals(to)) return;
        String cardinality = rel.getEffectiveCardinality();
        boolean known = Relationship.CARDINALITIES.contains(cardinality);
        // Unknown cardinalities are treated as many on both sides: the safe reading for fan-out.
        boolean fromIsMany = !known || Relationship.MANY_TO_ONE.equals(cardinality);
        boolean toIsMany = !known || Relationship.ONE_TO_MANY.equals(cardinality);
        steps.computeIfAbsent(from, k -> new ArrayList<>()).add(new Step(to, rel.getName(), toIsMany));
        steps.computeIfAbsent(to, k -> new ArrayList<>()).add(new Step(from, rel.getName(), fromIsMany));
    }

    /**
     * The datasets to join, starting with the first of {@code datasets}, each related to an
     * earlier one, with intermediate datasets added where no direct relationship exists.
     * Undeclared names are passed through, lower-cased, for the caller to report.
     *
     * @param subject what reads the datasets, for the error message
     * @throws OssieJoinPathException when no chain of relationships reaches one of them
     *     or would join through more than one path or relationship
     */
    List<String> joinPlan(String subject, Collection<String> datasets) {
        List<String> wanted = distinctKeys(datasets);
        Set<String> plan = new LinkedHashSet<>();
        List<String> pending = new ArrayList<>();
        for (String name : wanted) {
            if (plan.isEmpty() || !spelling.containsKey(name)) plan.add(name);
            else pending.add(name);
        }
        pending.removeAll(plan);
        while (!pending.isEmpty()) {
            plan.addAll(nextPath(subject, wanted, plan, pending));
            pending.removeAll(plan);
        }
        requireSingleLinks(subject, wanted, List.copyOf(plan));
        return spelled(plan);
    }

    /**
     * The path to the pending dataset nearest the plan (ties go to the first named), so a named
     * dataset that lies on a path is joined before the datasets beyond it.
     *
     * @throws OssieJoinPathException when a pending dataset is unreachable, or the nearest one is
     *     reached by more than one equally short path
     */
    private List<String> nextPath(String subject, List<String> wanted, Set<String> plan, List<String> pending) {
        Reach reach = reach(plan);
        String nearest = null;
        for (String name : pending) {
            Integer distance = reach.distance().get(name);
            if (distance == null) throw new OssieJoinPathException(subject, spelled(wanted), spelled(name));
            if (nearest == null || distance < reach.distance().get(nearest)) nearest = name;
        }
        List<List<String>> paths = reach.pathsTo(nearest);
        if (paths.size() == 1) return paths.get(0).subList(1, paths.get(0).size());
        List<String> alternatives = new ArrayList<>();
        for (List<String> path : paths) alternatives.add(String.join(" -> ", spelled(path)));
        throw OssieJoinPathException.ambiguous(
                subject, spelled(wanted), spelled(nearest), "equally short paths " + String.join(", ", alternatives));
    }

    /**
     * {@link OssieAutoJoinRule} joins each dataset to the earlier ones through exactly one
     * relationship and fails when there are several, so a plan where a dataset has more than one
     * relationship to the datasets before it is rejected here, with the path in the message.
     */
    private void requireSingleLinks(String subject, List<String> wanted, List<String> plan) {
        for (int i = 1; i < plan.size(); i++) {
            Set<String> earlier = Set.copyOf(plan.subList(0, i));
            List<String> links = new ArrayList<>();
            for (Step step : steps.getOrDefault(plan.get(i), List.of())) {
                if (earlier.contains(step.target())) links.add(step.relationship());
            }
            if (links.size() <= 1) continue;
            throw OssieJoinPathException.ambiguous(
                    subject,
                    spelled(wanted),
                    spelled(plan.get(i)),
                    "relationships " + links + " to " + spelled(plan.subList(0, i)));
        }
    }

    /**
     * Reject when a dataset evaluated by {@code AGG} would fan out: some other joined dataset is
     * reached from it across a step towards a relationship's many side, so each of its rows would
     * repeat once per joined row. Paths are the shortest within {@code joined}.
     *
     * @throws IllegalArgumentException naming the aggregated dataset, the other dataset and the
     *     relationship
     */
    void rejectFanOut(String label, Collection<String> aggDatasets, Collection<String> joined) {
        Set<String> scope = new LinkedHashSet<>(distinctKeys(joined));
        for (String agg : distinctKeys(aggDatasets)) {
            Map<String, String> toManyVia = toManyRelationships(agg, scope);
            for (Map.Entry<String, String> reached : toManyVia.entrySet()) {
                if (reached.getValue() == null) continue;
                throw new IllegalArgumentException("Ossie " + label + " evaluates AGG over dataset '" + spelled(agg)
                        + "' and also reads dataset '" + spelled(reached.getKey())
                        + "', which is reached across relationship '" + reached.getValue()
                        + "' towards its many side; ossie-sql evaluates AGG over the joined rows, so '"
                        + spelled(agg) + "' would fan out (repeat once per '" + spelled(reached.getKey()) + "' row)");
            }
        }
    }

    /**
     * Breadth-first from {@code start} within {@code scope}: each reached dataset mapped to the
     * first relationship crossed towards a many side on its path, or null when there is none.
     */
    private Map<String, String> toManyRelationships(String start, Set<String> scope) {
        Map<String, String> via = new LinkedHashMap<>();
        via.put(start, null);
        Deque<String> queue = new ArrayDeque<>(List.of(start));
        while (!queue.isEmpty()) {
            String current = queue.poll();
            for (Step step : steps.getOrDefault(current, List.of())) {
                if (!scope.contains(step.target()) || via.containsKey(step.target())) continue;
                String inherited = via.get(current);
                via.put(step.target(), inherited != null ? inherited : step.toMany() ? step.relationship() : null);
                queue.add(step.target());
            }
        }
        via.remove(start);
        return via;
    }

    /** Breadth-first distances from {@code plan}, with every shortest-path predecessor kept. */
    private Reach reach(Set<String> plan) {
        Map<String, Integer> distance = new HashMap<>();
        Map<String, Set<String>> predecessors = new HashMap<>();
        Deque<String> queue = new ArrayDeque<>(plan);
        for (String start : plan) distance.put(start, 0);
        while (!queue.isEmpty()) {
            String current = queue.poll();
            int next = distance.get(current) + 1;
            for (Step step : steps.getOrDefault(current, List.of())) {
                Integer known = distance.get(step.target());
                if (known == null) {
                    distance.put(step.target(), next);
                    queue.add(step.target());
                }
                if (known == null || known == next) {
                    predecessors
                            .computeIfAbsent(step.target(), k -> new LinkedHashSet<>())
                            .add(current);
                }
            }
        }
        return new Reach(distance, predecessors);
    }

    /** Distances from the plan and shortest-path predecessors. */
    private record Reach(Map<String, Integer> distance, Map<String, Set<String>> predecessors) {

        /** Up to {@link #MAX_ALTERNATIVES} shortest paths from the plan to {@code target}, both ends included. */
        List<List<String>> pathsTo(String target) {
            if (distance.get(target) == 0) return List.of(List.of(target));
            List<List<String>> paths = new ArrayList<>();
            for (String previous : predecessors.getOrDefault(target, Set.of())) {
                for (List<String> prefix : pathsTo(previous)) {
                    if (paths.size() == MAX_ALTERNATIVES) return paths;
                    List<String> path = new ArrayList<>(prefix);
                    path.add(target);
                    paths.add(List.copyOf(path));
                }
            }
            return paths;
        }
    }

    private static List<String> distinctKeys(Collection<String> names) {
        Set<String> keys = new LinkedHashSet<>();
        for (String name : names) {
            if (name != null) keys.add(key(name));
        }
        return List.copyOf(keys);
    }

    private List<String> spelled(Collection<String> keys) {
        List<String> names = new ArrayList<>();
        for (String k : keys) names.add(spelled(k));
        return List.copyOf(names);
    }

    private String spelled(String key) {
        return spelling.getOrDefault(key, key);
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
