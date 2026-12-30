/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Relationship;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.apache.calcite.jdbc.CalciteSchema;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptTable;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.JoinRelType;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.core.RelFactories;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexShuttle;
import org.apache.calcite.rex.RexSubQuery;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.fun.SqlStdOperatorTable;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.tools.RelBuilder;
import org.apache.calcite.util.Holder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Joins comma-joined Ossie datasets on their {@code relationship}s, before the planner runs.
 *
 * <pre>{@code
 * -- User writes:
 * SELECT c.REGION, SUM(o.AMOUNT)
 * FROM SALES.ORDERS o, SALES.CUSTOMERS c
 * GROUP BY c.REGION;
 *
 * -- Which Calcite parses as: LogicalJoin(condition=[true])(ORDERS, CUSTOMERS)
 * -- and this step rewrites to: LogicalJoin(condition=[o.CUSTOMER_ID = c.ID])(ORDERS, CUSTOMERS)
 * -- where the columns come from the Ossie relationship on those two datasets.
 * }</pre>
 *
 * <p>The rewrite runs once over the converted query, ahead of Calcite's standard program (see
 * {@link #installPlannerHook}), not as a planner rule: joining on a relationship changes what the
 * query means, so it must happen before the planner explores equivalent plans. As a rule it met
 * only some of the planner's variants of the join tree, and the planner could pick a variant
 * where a comma join was left as a cross join.
 *
 * <p>A region is the comma joins and inner joins the user wrote reachable from a join through
 * joins and column projections only, when it has a comma join. Inner joins are flattened into the
 * region: {@code (a, b) JOIN c ON p} reads the same rows as {@code a, b, c} filtered on {@code p}.
 * Each operand of the region is a unit: an Ossie dataset scan, an outer join the user wrote (kept
 * with its own condition), a filter or column projection over either, or anything else (a
 * subquery, a non-Ossie table), which no relationship links. The units are chained: each next unit
 * is one the user's own join conditions link to the units already joined (those datasets never get
 * a relationship key between them), or else one that exactly one relationship links, whatever the
 * order of FROM. Units nothing links stay cross joined.
 *
 * <p>Errors instead of a cross join that repeats every row:
 *
 * <ul>
 *   <li>Two relationships link one pair of datasets across a comma join, or relationships link a
 *       unit to more than one dataset already joined (a cycle): {@link AmbiguousJoinException}.
 *   <li>A relationship key column is not a column of the dataset's source table: {@link
 *       IllegalArgumentException} naming the relationship and column.
 *   <li>A unit nothing links in its region has a relationship to a dataset the query block reads
 *       outside the region (through an outer join, say), and no positive equality in a WHERE or
 *       inner join of that block relates the two ({@link QueryBlocks}): {@link
 *       IllegalArgumentException} naming the relationship.
 *   <li>A relationship would join a dataset the region reads more than once: {@link
 *       IllegalArgumentException}, as it cannot tell which read to join.
 *   <li>The rewrite did not run, because a {@link Hook#PROGRAM} handler added after Ossie's
 *       replaced Calcite's program instead of wrapping it: {@link IllegalStateException}.
 * </ul>
 *
 * <p>No relationship joins two reads of one dataset ({@code FROM A a, A b} stays a cross join, a
 * self relationship included). A region that reads datasets of two Ossie schemas is left
 * unchanged.
 */
public final class OssieAutoJoinRule {

    private static final Logger log = LoggerFactory.getLogger(OssieAutoJoinRule.class);

    private static final AtomicBoolean HOOK_INSTALLED = new AtomicBoolean();

    /** The rewrite as a program step: the whole query, before the standard program. */
    static final Program PROGRAM = (planner, rel, requiredOutputTraits, materializations, lattices) -> {
        AutoJoinGuard.rewriteRan();
        return rewrite(rel, new QueryBlocks(rel));
    };

    private OssieAutoJoinRule() {}

    /**
     * Run the rewrite ahead of the program of every Calcite statement prepared from now on, and
     * keep window functions planning ({@link WindowRuleWorkaround}) in every planner (once per
     * process, however often it is called). Both ways of attaching an Ossie schema call it: {@link
     * OssieSchemaFactory} when Calcite loads it, {@link OssieConnections} when an engine is built.
     * The rewrite leaves queries that read no Ossie dataset unchanged.
     */
    static void installPlannerHook() {
        if (!HOOK_INSTALLED.compareAndSet(false, true)) return;
        Hook.PLANNER.add((Consumer<Object>) planner -> {
            if (planner instanceof RelOptPlanner relOptPlanner) {
                WindowRuleWorkaround.apply(relOptPlanner);
                DivisionGuardRules.apply(relOptPlanner);
            }
        });
        Hook.PROGRAM.add((Consumer<Holder<Program>>) holder -> {
            Program rest = holder.get() == null ? Programs.standard() : holder.get();
            holder.set(Programs.sequence(PROGRAM, rest));
        });
        Hook.PROGRAM.add((Consumer<Holder<Program>>) DivisionGuardRules::wrapProgram);
        AutoJoinGuard.install();
    }

    /** The Ossie datasets {@code rel} scans, lower-cased (subqueries in expressions not included). */
    static Set<String> datasetsRead(RelNode rel) {
        Set<String> datasets = new HashSet<>();
        new RelVisitor() {
            @Override
            public void visit(RelNode node, int ordinal, RelNode parent) {
                if (node instanceof TableScan scan && unwrapOssieSchema(scan.getTable()) != null) {
                    List<String> name = scan.getTable().getQualifiedName();
                    datasets.add(name.get(name.size() - 1).toLowerCase(Locale.ROOT));
                }
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
        return datasets;
    }

    /**
     * {@code rel} with every comma-join region rewritten, including those inside subqueries.
     *
     * @param query the blocks of the whole statement and the reads its predicates relate
     */
    private static RelNode rewrite(RelNode rel, QueryBlocks query) {
        if (isRegionRoot(rel)) {
            RelNode rewritten = rewriteRegion(rel, query);
            if (rewritten != null) return rewritten;
        }
        List<RelNode> inputs = new ArrayList<>();
        boolean changed = false;
        for (RelNode input : rel.getInputs()) {
            RelNode rewritten = rewrite(input, query);
            inputs.add(rewritten);
            changed |= rewritten != input;
        }
        RelNode node = changed ? rel.copy(rel.getTraitSet(), inputs) : rel;
        return node.accept(new RexShuttle() {
            @Override
            public RexNode visitSubQuery(RexSubQuery subQuery) {
                RelNode inner = rewrite(subQuery.rel, query);
                RexSubQuery visited = (RexSubQuery) super.visitSubQuery(subQuery);
                return inner == subQuery.rel ? visited : visited.clone(inner);
            }
        });
    }

    /** The region rooted at {@code join}, rebuilt; null when it applies no relationship or can't be rebuilt. */
    private static RelNode rewriteRegion(RelNode join, QueryBlocks query) {
        RelBuilder builder = RelFactories.LOGICAL_BUILDER.create(join.getCluster(), null);
        Rebuild rebuild = new Rebuild(builder, query);
        Built built;
        try {
            built = rebuild.unit(join);
        } catch (CannotRebuild e) {
            return null;
        }
        if (!rebuild.relationshipApplied) return null;
        RexBuilder rex = builder.getRexBuilder();
        RelDataType row = built.node().getRowType();
        List<RexNode> projections = new ArrayList<>();
        for (int index : built.map())
            projections.add(rex.makeInputRef(row.getFieldList().get(index).getType(), index));
        RelNode projected = builder.push(built.node())
                .project(projections, join.getRowType().getFieldNames(), true)
                .build();
        if (!RelOptUtil.areRowTypesEqual(projected.getRowType(), join.getRowType(), false)) {
            projected = builder.push(projected).convert(join.getRowType(), true).build();
        }
        log.debug("OssieAutoJoinRule: joined comma-joined datasets {} on their relationships", built.datasets());
        return projected;
    }

    /** Thrown inside a {@link Rebuild} when a region has a shape it does not rewrite. */
    private static final class CannotRebuild extends Exception {
        CannotRebuild() {
            super(null, null, false, false);
        }
    }

    /**
     * A rebuilt subtree. {@code node} is the rebuilt relation; {@code map} gives, for each column of
     * the original subtree, its index in {@code node}'s row; each of {@code datasets} has its full
     * scan row in {@code node}'s row from its {@code offsets} entry on.
     */
    private record Built(
            RelNode node,
            int[] map,
            List<String> datasets,
            List<TableScan> scans,
            List<Integer> offsets,
            boolean hasUserJoin) {
        int width() {
            return node.getRowType().getFieldCount();
        }
    }

    /**
     * The relationships by which the two sides of a cross join reach one read outside it: {@code
     * seen} is whether side 0, side 1, and a filtering equality reached it.
     */
    private record Reach(List<String> relationships, boolean[] seen) {
        void add(int side, String relationship, boolean filters) {
            if (!relationships.contains(relationship)) relationships.add(relationship);
            seen[side] = true;
            seen[2] |= filters;
        }
    }

    /** The relationship a unit is joined on, and the datasets on each side it links. */
    private record Link(Relationship relationship, String joinedName, String nextName) {}

    /**
     * The condition of an inner join the user wrote inside a region: {@code columns} names, for
     * each column of that join's row, its unit and column; {@code units} are the units it reads.
     */
    private record UserCondition(RexNode condition, List<int[]> columns, Set<Integer> units) {
        /** Whether it links {@code unit} to {@code joined}: it reads both, and nothing else. */
        boolean links(Set<Integer> joined, int unit) {
            if (units.size() < 2 || !units.contains(unit)) return false;
            for (int u : units) {
                if (u != unit && !joined.contains(u)) return false;
            }
            return true;
        }
    }

    /** One rebuild of a comma-join region. */
    private static final class Rebuild {
        private final RelBuilder builder;
        private final QueryBlocks query;
        private OssieSchema schema;
        private boolean relationshipApplied;
        /** Each rebuilt dataset's full scan row, for finding key columns by name. */
        private final Map<String, RelDataType> scanRows = new HashMap<>();

        Rebuild(RelBuilder builder, QueryBlocks query) {
            this.builder = builder;
            this.query = query;
        }

        /** Rebuild one subtree: a region, a scan, a filter, a column projection, a user join, or another node. */
        Built unit(RelNode rel) throws CannotRebuild {
            if (isRegionRoot(rel)) return region(rel);
            if (rel instanceof TableScan scan) {
                Built built = scan(scan);
                if (built != null) return built;
            } else if (rel instanceof Filter filter) {
                Built input = unit(filter.getInput());
                RexNode condition = remap(filter.getCondition(), input, null);
                RelNode node = builder.push(input.node()).filter(condition).build();
                return new Built(
                        node, input.map(), input.datasets(), input.scans(), input.offsets(), input.hasUserJoin());
            } else if (rel instanceof Project project) {
                return project(project);
            } else if (rel instanceof Join userJoin && keepsBothSides(userJoin)) {
                return userJoin(userJoin);
            }
            return opaque(rel);
        }

        /**
         * A projection over its rebuilt input: column references map to the input's columns, and
         * computed expressions (such as the constant {@code DUMMY} column that field trimming leaves
         * where no column is read) are appended after the input's full row, so the datasets' key
         * columns stay available.
         */
        private Built project(Project project) throws CannotRebuild {
            Built input = unit(project.getInput());
            RelDataType inputRow = input.node().getRowType();
            List<RexNode> expressions = new ArrayList<>();
            for (int i = 0; i < inputRow.getFieldCount(); i++) {
                expressions.add(
                        new RexInputRef(i, inputRow.getFieldList().get(i).getType()));
            }
            int[] map = new int[project.getProjects().size()];
            for (int i = 0; i < map.length; i++) {
                RexNode e = project.getProjects().get(i);
                if (e instanceof RexInputRef ref) {
                    map[i] = input.map()[ref.getIndex()];
                } else {
                    map[i] = expressions.size();
                    expressions.add(remap(e, input, null));
                }
            }
            RelNode node = expressions.size() == inputRow.getFieldCount()
                    ? input.node()
                    : builder.push(input.node())
                            .project(expressions, List.of(), true)
                            .build();
            return new Built(node, map, input.datasets(), input.scans(), input.offsets(), input.hasUserJoin());
        }

        /** A node the rebuild does not look into (its own regions rewritten): no relationship links it. */
        private Built opaque(RelNode rel) {
            RelNode node = rewrite(rel, query);
            int[] map = new int[rel.getRowType().getFieldCount()];
            for (int i = 0; i < map.length; i++) map[i] = i;
            return new Built(node, map, List.of(), List.of(), List.of(), false);
        }

        private Built scan(TableScan scan) throws CannotRebuild {
            List<String> name = scan.getTable().getQualifiedName();
            OssieSchema owner = name.isEmpty() ? null : unwrapOssieSchema(scan.getTable());
            if (owner == null) return null;
            if (schema != null && schema != owner) throw new CannotRebuild();
            schema = owner;
            String dataset = name.get(name.size() - 1);
            scanRows.put(dataset, scan.getRowType());
            int[] map = new int[scan.getRowType().getFieldCount()];
            for (int i = 0; i < map.length; i++) map[i] = i;
            return new Built(scan, map, List.of(dataset), List.of(scan), List.of(0), false);
        }

        /** A join the user wrote, rebuilt over its rebuilt sides with its own condition and type. */
        private Built userJoin(Join userJoin) throws CannotRebuild {
            Built left = unit(userJoin.getLeft());
            Built right = unit(userJoin.getRight());
            RexNode condition = remap(userJoin.getCondition(), left, right);
            RelNode node = builder.push(left.node())
                    .push(right.node())
                    .join(userJoin.getJoinType(), condition)
                    .build();
            return combine(node, left, right, true);
        }

        /**
         * The region rooted at {@code rel}, rebuilt: each next unit is one the user's join conditions
         * link to those already joined, or else one a relationship links; units nothing links are
         * cross joined.
         */
        private Built region(RelNode rel) throws CannotRebuild {
            List<RelNode> operands = new ArrayList<>();
            List<UserCondition> conditions = new ArrayList<>();
            List<int[]> columns = regionColumns(rel, operands, conditions);
            List<Built> units = new ArrayList<>();
            boolean hasUserJoin = !conditions.isEmpty();
            for (RelNode operand : operands) {
                Built unit = unit(operand);
                units.add(unit);
                hasUserJoin |= unit.hasUserJoin();
            }
            List<Integer> pending = new ArrayList<>();
            for (int i = 1; i < units.size(); i++) pending.add(i);
            List<String> regionReads = new ArrayList<>();
            for (Built unit : units) regionReads.addAll(unit.datasets());
            Set<Integer> joinedUnits = new HashSet<>(List.of(0));
            int[] unitOffsets = new int[units.size()];
            Built current = units.get(0);
            while (!pending.isEmpty()) {
                int chosen = -1;
                Link link = null;
                for (int candidate : pending) {
                    if (linkedByUser(conditions, joinedUnits, candidate)) {
                        chosen = candidate;
                        break;
                    }
                    link = link(current, units.get(candidate), hasUserJoin, regionReads);
                    if (link != null) {
                        chosen = candidate;
                        break;
                    }
                }
                if (chosen < 0) {
                    chosen = pending.get(0);
                    requireUnrelatedElsewhere(current, units.get(chosen), rel);
                }
                pending.remove(Integer.valueOf(chosen));
                unitOffsets[chosen] = current.width();
                joinedUnits.add(chosen);
                List<RexNode> userConditions = new ArrayList<>();
                for (UserCondition c : List.copyOf(conditions)) {
                    if (!joinedUnits.containsAll(c.units())) continue;
                    conditions.remove(c);
                    userConditions.add(remapToUnits(c, units, unitOffsets, current, units.get(chosen)));
                }
                current = join(current, units.get(chosen), link, userConditions, hasUserJoin);
            }
            int[] map = new int[columns.size()];
            for (int i = 0; i < map.length; i++) {
                int unit = columns.get(i)[0];
                map[i] = unitOffsets[unit] + units.get(unit).map()[columns.get(i)[1]];
            }
            return new Built(current.node(), map, current.datasets(), current.scans(), current.offsets(), hasUserJoin);
        }

        private static boolean linkedByUser(List<UserCondition> conditions, Set<Integer> joined, int unit) {
            for (UserCondition c : conditions) {
                if (c.links(joined, unit)) return true;
            }
            return false;
        }

        /**
         * A user condition rewritten to read the row of {@code joined} followed by {@code next}, in
         * which each unit's rebuilt row starts at its {@code unitOffsets} entry.
         */
        private static RexNode remapToUnits(
                UserCondition c, List<Built> units, int[] unitOffsets, Built joined, Built next) {
            return c.condition().accept(new RexShuttle() {
                @Override
                public RexNode visitInputRef(RexInputRef ref) {
                    int[] column = c.columns().get(ref.getIndex());
                    Built unit = units.get(column[0]);
                    int inUnit = unit.map()[column[1]];
                    int index = unitOffsets[column[0]] + inUnit;
                    return new RexInputRef(
                            index,
                            unit.node().getRowType().getFieldList().get(inUnit).getType());
                }
            });
        }

        /**
         * Before cross joining {@code next} to {@code joined}, which nothing links, check the
         * relationships from their datasets to reads of other datasets in the same query block
         * outside this region (behind an outer join, say; see {@link QueryBlocks}). Fail when such
         * a read is not related to the dataset by a positive equality, or when both sides reach one
         * read and only an outer join's own condition relates them: nothing then filters the cross
         * join, which would repeat every row of the result.
         */
        private void requireUnrelatedElsewhere(Built joined, Built next, RelNode region) {
            Set<RelNode> inRegion = scansIn(region);
            Map<RelNode, Reach> reached = new IdentityHashMap<>();
            for (int side = 0; side < 2; side++) {
                Built built = side == 0 ? joined : next;
                for (int k = 0; k < built.datasets().size(); k++) {
                    String dataset = built.datasets().get(k);
                    TableScan scan = built.scans().get(k);
                    for (Relationship r : schema.model().getRelationships()) {
                        String other = RelationshipLinks.otherEnd(r, dataset);
                        if (other == null) continue;
                        for (TableScan read : query.blockScans(scan)) {
                            if (inRegion.contains(read) || !lastName(read).equalsIgnoreCase(other)) continue;
                            boolean filters = query.related(scan, read);
                            if (!filters && !query.outerRelated(scan, read)) {
                                throw unlinkable(joined, next, List.of(r.getName()), dataset, other, "no equality");
                            }
                            reached.computeIfAbsent(read, x -> new Reach(new ArrayList<>(), new boolean[3]))
                                    .add(side, r.getName(), filters);
                        }
                    }
                }
            }
            for (Map.Entry<RelNode, Reach> e : reached.entrySet()) {
                Reach reach = e.getValue();
                if (reach.seen()[0] && reach.seen()[1] && !reach.seen()[2]) {
                    String other = lastName((TableScan) e.getKey());
                    throw unlinkable(joined, next, reach.relationships(), "both", other, "only an outer join's ON");
                }
            }
        }

        private static IllegalArgumentException unlinkable(
                Built joined, Built next, List<String> relationships, String dataset, String other, String what) {
            return new IllegalArgumentException("Ossie cannot auto-join the comma join of " + joined.datasets()
                    + " and " + next.datasets() + ": no relationship links them, but relationships "
                    + relationships.stream().map(n -> "'" + n + "'").toList() + " link " + dataset + " to '" + other
                    + "', which the query joins outside that comma join (FROM a, b LEFT JOIN c ON ... reads as"
                    + " (a, b) LEFT JOIN c ON ...), and " + what + " in the query relates them in a WHERE or"
                    + " inner join; write every join in the query as JOIN ... ON");
        }

        /**
         * Collect the operands of the region rooted at {@code rel} (through inner joins and column
         * projections) into {@code operands}, and its inner joins' conditions into {@code
         * conditions}; returns, for each column of {@code rel}, its operand and column.
         */
        private List<int[]> regionColumns(RelNode rel, List<RelNode> operands, List<UserCondition> conditions) {
            List<int[]> columns = new ArrayList<>();
            if (rel instanceof Project project && isColumnsOnly(project) && isRegionJoin(project.getInput())) {
                List<int[]> inner = regionColumns(project.getInput(), operands, conditions);
                for (RexNode e : project.getProjects()) columns.add(inner.get(((RexInputRef) e).getIndex()));
            } else if (isRegionJoin(rel)) {
                Join join = (Join) rel;
                columns.addAll(regionColumns(join.getLeft(), operands, conditions));
                columns.addAll(regionColumns(join.getRight(), operands, conditions));
                if (!isCommaJoin(join)) {
                    List<int[]> joinColumns = List.copyOf(columns);
                    Set<Integer> units = new HashSet<>();
                    for (int i : RelOptUtil.InputFinder.bits(join.getCondition()))
                        units.add(joinColumns.get(i)[0]);
                    conditions.add(new UserCondition(join.getCondition(), joinColumns, units));
                }
            } else {
                int operand = operands.size();
                operands.add(rel);
                for (int i = 0; i < rel.getRowType().getFieldCount(); i++) columns.add(new int[] {operand, i});
            }
            return columns;
        }

        /** {@code left} and {@code right} joined into {@code node}: their maps and datasets, right shifted. */
        private Built combine(RelNode node, Built left, Built right, boolean hasUserJoin) throws CannotRebuild {
            List<String> datasets = new ArrayList<>(left.datasets());
            datasets.addAll(right.datasets());
            List<TableScan> scans = new ArrayList<>(left.scans());
            scans.addAll(right.scans());
            List<Integer> offsets = new ArrayList<>(left.offsets());
            for (int offset : right.offsets()) offsets.add(left.width() + offset);
            int[] map = new int[left.map().length + right.map().length];
            System.arraycopy(left.map(), 0, map, 0, left.map().length);
            for (int i = 0; i < right.map().length; i++) map[left.map().length + i] = left.width() + right.map()[i];
            return new Built(
                    node, map, datasets, scans, offsets, hasUserJoin || left.hasUserJoin() || right.hasUserJoin());
        }

        /**
         * The relationship linking {@code next} to {@code joined}, or null when none does.
         *
         * @throws AmbiguousJoinException when two relationships link one pair of their datasets, or
         *     relationships link {@code next} to more than one dataset of {@code joined}
         */
        private Link link(Built joined, Built next, boolean hasUserJoin, List<String> regionReads) {
            Link found = null;
            List<String> linkedBy = new ArrayList<>();
            for (String nextName : next.datasets()) {
                for (String joinedName : joined.datasets()) {
                    // Two reads of one dataset: no relationship joins them (a self relationship has no side).
                    if (joinedName.equalsIgnoreCase(nextName)) continue;
                    Relationship r =
                            RelationshipLinks.pickRelationship(schema.model(), joinedName, nextName, hasUserJoin);
                    if (r == null) continue;
                    requireReadOnce(regionReads, joinedName, r, nextName);
                    requireReadOnce(regionReads, nextName, r, joinedName);
                    linkedBy.add(r.getName());
                    found = new Link(r, joinedName, nextName);
                }
            }
            if (linkedBy.size() > 1) {
                throw new AmbiguousJoinException(
                        String.join("/", next.datasets()), String.join("/", joined.datasets()), linkedBy, hasUserJoin);
            }
            return found;
        }

        /**
         * @throws IllegalArgumentException when the region reads {@code dataset} more than once, so
         *     {@code r} cannot tell which read to join to {@code other}
         */
        private static void requireReadOnce(List<String> regionReads, String dataset, Relationship r, String other) {
            int reads = 0;
            for (String read : regionReads) {
                if (read.equalsIgnoreCase(dataset)) reads++;
            }
            if (reads < 2) return;
            throw new IllegalArgumentException("Ossie cannot auto-join the comma join: it reads dataset '" + dataset
                    + "' more than once, so relationship '" + r.getName() + "' cannot tell which read to join to '"
                    + other + "'; write every join in the query as JOIN ... ON");
        }

        /**
         * Join {@code next} to {@code joined} on {@code link}'s keys (when not null) and the user's
         * {@code userConditions}; a cross join when neither.
         */
        private Built join(Built joined, Built next, Link link, List<RexNode> userConditions, boolean hasUserJoin)
                throws CannotRebuild {
            List<RexNode> conjuncts = new ArrayList<>(userConditions);
            if (link != null) {
                conjuncts.add(keyCondition(link, joined, next));
                relationshipApplied = true;
            }
            RexNode condition = RexUtil.composeConjunction(builder.getRexBuilder(), conjuncts);
            RelNode node = builder.push(joined.node())
                    .push(next.node())
                    .join(JoinRelType.INNER, condition)
                    .build();
            return combine(node, joined, next, hasUserJoin);
        }

        private RexNode keyCondition(Link link, Built joined, Built next) {
            RexBuilder rex = builder.getRexBuilder();
            Relationship relationship = link.relationship();
            List<String> joinedCols = RelationshipLinks.keyColumns(schema, relationship, link.joinedName());
            List<String> nextCols = RelationshipLinks.keyColumns(schema, relationship, link.nextName());
            RelationshipLinks.requirePairedKeys(relationship, joinedCols, nextCols);
            UndeclaredDecimals.requireDeclared(
                    joined.scans().get(joined.datasets().indexOf(link.joinedName())), joinedCols);
            UndeclaredDecimals.requireDeclared(next.scans().get(next.datasets().indexOf(link.nextName())), nextCols);
            int joinedBase = joined.offsets().get(joined.datasets().indexOf(link.joinedName()));
            int nextBase = next.offsets().get(next.datasets().indexOf(link.nextName()));
            RelDataType joinedRow = joined.node().getRowType();
            RelDataType nextRow = next.node().getRowType();
            List<RexNode> conjuncts = new ArrayList<>();
            for (int k = 0; k < joinedCols.size(); k++) {
                int ji = joinedBase
                        + RelationshipLinks.keyOrdinal(
                                relationship, link.joinedName(), scanRows.get(link.joinedName()), joinedCols.get(k));
                int ni = nextBase
                        + RelationshipLinks.keyOrdinal(
                                relationship, link.nextName(), scanRows.get(link.nextName()), nextCols.get(k));
                RexNode l = rex.makeInputRef(joinedRow.getFieldList().get(ji).getType(), ji);
                RexNode r = rex.makeInputRef(nextRow.getFieldList().get(ni).getType(), joined.width() + ni);
                conjuncts.add(rex.makeCall(SqlStdOperatorTable.EQUALS, l, r));
            }
            return conjuncts.size() == 1 ? conjuncts.get(0) : rex.makeCall(SqlStdOperatorTable.AND, conjuncts);
        }

        /**
         * {@code condition}, which reads the columns of {@code left}'s original subtree (followed by
         * {@code right}'s when not null), rewritten to read the rebuilt rows.
         */
        private RexNode remap(RexNode condition, Built left, Built right) {
            int leftCount = left.map().length;
            return condition.accept(new RexShuttle() {
                @Override
                public RexNode visitInputRef(RexInputRef ref) {
                    boolean isLeft = ref.getIndex() < leftCount;
                    Built side = isLeft ? left : right;
                    int index = side.map()[isLeft ? ref.getIndex() : ref.getIndex() - leftCount];
                    int shift = isLeft ? 0 : left.width();
                    return new RexInputRef(
                            shift + index,
                            side.node().getRowType().getFieldList().get(index).getType());
                }
            });
        }
    }

    /** The scans in {@code rel} (subqueries in expressions not included), by identity. */
    private static Set<RelNode> scansIn(RelNode rel) {
        Set<RelNode> scans = Collections.newSetFromMap(new IdentityHashMap<>());
        new RelVisitor() {
            @Override
            public void visit(RelNode node, int ordinal, RelNode parent) {
                if (node instanceof TableScan) scans.add(node);
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
        return scans;
    }

    private static String lastName(TableScan scan) {
        List<String> name = scan.getTable().getQualifiedName();
        return name.get(name.size() - 1);
    }

    static boolean isCommaJoin(RelNode rel) {
        return rel instanceof Join j
                && j.getJoinType() == JoinRelType.INNER
                && j.getCondition().isAlwaysTrue();
    }

    /** An inner join a region flattens: a comma join, or one whose condition has no subquery. */
    private static boolean isRegionJoin(RelNode rel) {
        return rel instanceof Join j
                && j.getJoinType() == JoinRelType.INNER
                && RexUtil.SubQueryFinder.find(List.of(j.getCondition())) == null;
    }

    /** Whether the region joins reachable from {@code rel} include a comma join. */
    private static boolean hasRegionCommaJoin(RelNode rel) {
        if (isCommaJoin(rel)) return true;
        if (rel instanceof Project project && isColumnsOnly(project) && isRegionJoin(project.getInput())) {
            return hasRegionCommaJoin(project.getInput());
        }
        return isRegionJoin(rel)
                && (hasRegionCommaJoin(((Join) rel).getLeft()) || hasRegionCommaJoin(((Join) rel).getRight()));
    }

    /** A join that roots a region: an inner join whose region has a comma join. */
    private static boolean isRegionRoot(RelNode rel) {
        return isRegionJoin(rel) && hasRegionCommaJoin(rel);
    }

    /** Joins whose output is both sides' columns, so the rebuild can address every dataset. */
    private static boolean keepsBothSides(Join join) {
        return switch (join.getJoinType()) {
            case INNER, LEFT, RIGHT, FULL -> true;
            default -> false;
        };
    }

    private static boolean isColumnsOnly(Project project) {
        for (RexNode e : project.getProjects()) {
            if (!(e instanceof RexInputRef)) return false;
        }
        return true;
    }

    /**
     * Look up the {@link OssieSchema} that owns a {@link RelOptTable}. Our datasets surface as
     * {@link org.apache.calcite.adapter.jdbc.JdbcSchema}-owned JdbcTables (so Calcite's planner
     * can push down JDBC-native SQL), which means {@code table.unwrap(OssieSchema.class)}
     * returns null. Instead we ask the table for the {@link CalciteSchema} it was resolved from
     * in the planning connection's catalog and take the schema registered there, so two engines
     * or connections whose models share a name never see each other's relationships.
     */
    private static OssieSchema unwrapOssieSchema(RelOptTable table) {
        if (table.getQualifiedName().size() < 2) return null;
        CalciteSchema owner;
        try {
            owner = table.unwrap(CalciteSchema.class);
        } catch (ClassCastException e) {
            return null; // planned outside a Calcite catalog: not an Ossie table
        }
        return owner != null && owner.schema instanceof OssieSchema ossie ? ossie : null;
    }

    /**
     * Raised when a comma join sits between two datasets that MULTIPLE Ossie relationships link,
     * or between a dataset and several datasets it is related to. The rewrite refuses to guess.
     */
    public static class AmbiguousJoinException extends RuntimeException {
        public AmbiguousJoinException(String left, String right, List<String> candidates) {
            this(left, right, candidates, false);
        }

        /**
         * @param hasUserJoin whether the query also has joins with a condition the user wrote: those
         *     are kept, so the message asks for every join to be written out rather than one ON
         */
        public AmbiguousJoinException(String left, String right, List<String> candidates, boolean hasUserJoin) {
            super("OssieAutoJoinRule: Ossie relationships " + candidates + " link '" + left + "' and '" + right
                    + "', so a comma join between them has no single join condition. "
                    + (hasUserJoin
                            ? "The query's own JOIN ... ON conditions are kept, but its comma joins are"
                                    + " joined on relationships; write every join in the query as JOIN ... ON."
                            : "Add an explicit ON clause to disambiguate."));
        }
    }
}
