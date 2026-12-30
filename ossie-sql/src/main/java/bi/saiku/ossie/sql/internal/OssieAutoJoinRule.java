/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql.internal;

import bi.saiku.ossie.model.Relationship;
import bi.saiku.ossie.model.SemanticModel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
import org.apache.calcite.rel.RelRoot;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.core.Join;
import org.apache.calcite.rel.core.JoinRelType;
import org.apache.calcite.rel.core.Project;
import org.apache.calcite.rel.core.RelFactories;
import org.apache.calcite.rel.core.TableScan;
import org.apache.calcite.rel.metadata.RelColumnOrigin;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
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
 *   <li>A unit nothing links in its region has a relationship to a dataset the query reads outside
 *       the region (through an outer join, say), and no predicate of the query relates the two:
 *       {@link IllegalArgumentException} naming the relationship.
 *   <li>The rewrite did not run, because a {@link Hook#PROGRAM} handler added after Ossie's
 *       replaced Calcite's program instead of wrapping it: {@link IllegalStateException}.
 * </ul>
 *
 * <p>A region that reads one dataset twice ({@code FROM A a, A b}), or datasets of two Ossie
 * schemas, is left unchanged.
 */
public final class OssieAutoJoinRule {

    private static final Logger log = LoggerFactory.getLogger(OssieAutoJoinRule.class);

    private static final AtomicBoolean HOOK_INSTALLED = new AtomicBoolean();

    /**
     * Set when the statement being prepared on this thread has a comma join over Ossie datasets,
     * cleared when {@link #PROGRAM} runs: still set at implementation means the rewrite was skipped.
     */
    private static final ThreadLocal<Boolean> REWRITE_PENDING = new ThreadLocal<>();

    /** The rewrite as a program step: the whole query, before the standard program. */
    static final Program PROGRAM = (planner, rel, requiredOutputTraits, materializations, lattices) -> {
        REWRITE_PENDING.remove();
        return rewrite(rel, new Query(datasetsRead(rel), relatedPairs(rel)));
    };

    /**
     * What the rewrite knows of the whole query: the datasets it reads (lower-cased), and the pairs
     * of datasets some predicate (WHERE or ON) relates, as {@link #pair} keys.
     */
    private record Query(Set<String> datasets, Set<String> relatedPairs) {}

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
            if (planner instanceof RelOptPlanner relOptPlanner) WindowRuleWorkaround.apply(relOptPlanner);
        });
        Hook.PROGRAM.add((Consumer<Holder<Program>>) holder -> {
            Program rest = holder.get() == null ? Programs.standard() : holder.get();
            holder.set(Programs.sequence(PROGRAM, rest));
        });
        Hook.CONVERTED.add((Consumer<RelNode>) rel -> {
            if (hasOssieCommaJoin(rel)) REWRITE_PENDING.set(Boolean.TRUE);
            else REWRITE_PENDING.remove();
        });
        Hook.PLAN_BEFORE_IMPLEMENTATION.add((Consumer<RelRoot>) root -> requireRewriteRan());
    }

    /**
     * Fail a statement whose comma joins over Ossie datasets reach implementation without the
     * rewrite: a {@link Hook#PROGRAM} handler added after Ossie's replaced the program instead of
     * wrapping it, and the comma joins would stay cross joins that repeat every row.
     */
    private static void requireRewriteRan() {
        if (REWRITE_PENDING.get() == null) return;
        REWRITE_PENDING.remove();
        throw new IllegalStateException("Ossie's auto-join did not run for this query: a Calcite Hook.PROGRAM"
                + " handler added after Ossie's replaced the program instead of wrapping the one the holder"
                + " already has, so the query's comma joins would stay cross joins. Wrap it with"
                + " Programs.sequence(yours, holder.get()), or write every join in the query as JOIN ... ON");
    }

    /** Whether {@code rel} (or a subquery in it) has a comma join over an Ossie dataset. */
    private static boolean hasOssieCommaJoin(RelNode rel) {
        boolean[] found = {false};
        new RelVisitor() {
            @Override
            public void visit(RelNode node, int ordinal, RelNode parent) {
                if (found[0]) return;
                if (isCommaJoin(node) && !datasetsRead(node).isEmpty()) {
                    found[0] = true;
                    return;
                }
                node.accept(new RexShuttle() {
                    @Override
                    public RexNode visitSubQuery(RexSubQuery subQuery) {
                        found[0] |= hasOssieCommaJoin(subQuery.rel);
                        return subQuery;
                    }
                });
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
        return found[0];
    }

    /** The key of an unordered pair of datasets, lower-cased. */
    private static String pair(String a, String b) {
        String x = a.toLowerCase(Locale.ROOT);
        String y = b.toLowerCase(Locale.ROOT);
        return x.compareTo(y) <= 0 ? x + "|" + y : y + "|" + x;
    }

    /**
     * The pairs of tables (by last name) whose columns one conjunct of a filter or join condition
     * in {@code rel}, or in a subquery of it, reads together.
     */
    private static Set<String> relatedPairs(RelNode rel) {
        Set<String> pairs = new HashSet<>();
        RelMetadataQuery mq = rel.getCluster().getMetadataQuery();
        new RelVisitor() {
            @Override
            public void visit(RelNode node, int ordinal, RelNode parent) {
                if (node instanceof Filter filter) {
                    addPairs(filter.getCondition(), filter.getInput(), mq, pairs);
                } else if (node instanceof Join join && keepsBothSides(join)) {
                    addPairs(join.getCondition(), join, mq, pairs);
                }
                node.accept(new RexShuttle() {
                    @Override
                    public RexNode visitSubQuery(RexSubQuery subQuery) {
                        pairs.addAll(relatedPairs(subQuery.rel));
                        return subQuery;
                    }
                });
                super.visit(node, ordinal, parent);
            }
        }.go(rel);
        return pairs;
    }

    /** Add the pairs of tables each conjunct of {@code condition} over {@code input}'s row reads. */
    private static void addPairs(RexNode condition, RelNode input, RelMetadataQuery mq, Set<String> pairs) {
        for (RexNode conjunct : RelOptUtil.conjunctions(condition)) {
            Set<String> tables = new HashSet<>();
            for (int i : RelOptUtil.InputFinder.bits(conjunct)) {
                Set<RelColumnOrigin> origins = mq.getColumnOrigins(input, i);
                if (origins == null) continue;
                for (RelColumnOrigin origin : origins) {
                    List<String> name = origin.getOriginTable().getQualifiedName();
                    tables.add(name.get(name.size() - 1));
                }
            }
            for (String a : tables) {
                for (String b : tables) {
                    if (!a.equalsIgnoreCase(b)) pairs.add(pair(a, b));
                }
            }
        }
    }

    /** The Ossie datasets {@code rel} scans, lower-cased (subqueries in expressions not included). */
    private static Set<String> datasetsRead(RelNode rel) {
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
     * @param query what the rewrite knows of the whole query
     */
    private static RelNode rewrite(RelNode rel, Query query) {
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
                RelNode inner = rewrite(subQuery.rel, new Query(datasetsRead(subQuery.rel), query.relatedPairs()));
                RexSubQuery visited = (RexSubQuery) super.visitSubQuery(subQuery);
                return inner == subQuery.rel ? visited : visited.clone(inner);
            }
        });
    }

    /** The region rooted at {@code join}, rebuilt; null when it applies no relationship or can't be rebuilt. */
    private static RelNode rewriteRegion(RelNode join, Query query) {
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
    private record Built(RelNode node, int[] map, List<String> datasets, List<Integer> offsets, boolean hasUserJoin) {
        int width() {
            return node.getRowType().getFieldCount();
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
        private final Query query;
        private OssieSchema schema;
        private boolean relationshipApplied;
        /** Each rebuilt dataset's full scan row, for finding key columns by name. */
        private final Map<String, RelDataType> scanRows = new HashMap<>();

        Rebuild(RelBuilder builder, Query query) {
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
                return new Built(node, input.map(), input.datasets(), input.offsets(), input.hasUserJoin());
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
            return new Built(node, map, input.datasets(), input.offsets(), input.hasUserJoin());
        }

        /** A node the rebuild does not look into (its own regions rewritten): no relationship links it. */
        private Built opaque(RelNode rel) {
            RelNode node = rewrite(rel, query);
            int[] map = new int[rel.getRowType().getFieldCount()];
            for (int i = 0; i < map.length; i++) map[i] = i;
            return new Built(node, map, List.of(), List.of(), false);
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
            return new Built(scan, map, List.of(dataset), List.of(0), false);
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
                    link = link(current, units.get(candidate), hasUserJoin);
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
            return new Built(current.node(), map, current.datasets(), current.offsets(), hasUserJoin);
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
         * Before cross joining {@code next} to {@code joined}, which nothing links: fail when a
         * relationship links either to a dataset the query reads outside this region (through an
         * outer join, say) and no predicate of the query relates the two. The relationship cannot
         * join the region, and the cross join would repeat every row of the result.
         */
        private void requireUnrelatedElsewhere(Built joined, Built next, RelNode region) {
            Set<String> inRegion = datasetsRead(region);
            List<String> sides = new ArrayList<>(joined.datasets());
            sides.addAll(next.datasets());
            for (String dataset : sides) {
                for (Relationship r : schema.model().getRelationships()) {
                    String other = otherEnd(r, dataset);
                    if (other == null) continue;
                    String key = other.toLowerCase(Locale.ROOT);
                    if (!query.datasets().contains(key) || inRegion.contains(key)) continue;
                    if (query.relatedPairs().contains(pair(dataset, other))) continue;
                    throw new IllegalArgumentException("Ossie cannot auto-join the comma join of " + joined.datasets()
                            + " and " + next.datasets() + ": no relationship links them, but relationship '"
                            + r.getName() + "' links '" + dataset + "' to '" + other
                            + "', which the query joins outside that comma join (FROM a, b LEFT JOIN c ON ... reads"
                            + " as (a, b) LEFT JOIN c ON ...), and no predicate of the query relates them; write"
                            + " every join in the query as JOIN ... ON");
                }
            }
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
            List<Integer> offsets = new ArrayList<>(left.offsets());
            for (int i = 0; i < right.datasets().size(); i++) {
                String dataset = right.datasets().get(i);
                // One dataset read twice: its columns could not be told apart.
                for (String earlier : datasets) {
                    if (earlier.equalsIgnoreCase(dataset)) throw new CannotRebuild();
                }
                datasets.add(dataset);
                offsets.add(left.width() + right.offsets().get(i));
            }
            int[] map = new int[left.map().length + right.map().length];
            System.arraycopy(left.map(), 0, map, 0, left.map().length);
            for (int i = 0; i < right.map().length; i++) map[left.map().length + i] = left.width() + right.map()[i];
            return new Built(node, map, datasets, offsets, hasUserJoin || left.hasUserJoin() || right.hasUserJoin());
        }

        /**
         * The relationship linking {@code next} to {@code joined}, or null when none does.
         *
         * @throws AmbiguousJoinException when two relationships link one pair of their datasets, or
         *     relationships link {@code next} to more than one dataset of {@code joined}
         */
        private Link link(Built joined, Built next, boolean hasUserJoin) {
            Link found = null;
            List<String> linkedBy = new ArrayList<>();
            for (String nextName : next.datasets()) {
                for (String joinedName : joined.datasets()) {
                    Relationship r = pickRelationship(schema.model(), joinedName, nextName, hasUserJoin);
                    if (r == null) continue;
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
            List<String> joinedCols = keyColumns(schema, relationship, link.joinedName());
            List<String> nextCols = keyColumns(schema, relationship, link.nextName());
            requirePairedKeys(relationship, joinedCols, nextCols);
            int joinedBase = joined.offsets().get(joined.datasets().indexOf(link.joinedName()));
            int nextBase = next.offsets().get(next.datasets().indexOf(link.nextName()));
            RelDataType joinedRow = joined.node().getRowType();
            RelDataType nextRow = next.node().getRowType();
            List<RexNode> conjuncts = new ArrayList<>();
            for (int k = 0; k < joinedCols.size(); k++) {
                int ji = joinedBase
                        + keyOrdinal(
                                relationship, link.joinedName(), scanRows.get(link.joinedName()), joinedCols.get(k));
                int ni = nextBase
                        + keyOrdinal(relationship, link.nextName(), scanRows.get(link.nextName()), nextCols.get(k));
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

    /** The dataset at the other end of {@code r} from {@code dataset}, or null when {@code r} does not join it. */
    private static String otherEnd(Relationship r, String dataset) {
        if (r.getFrom() == null || r.getTo() == null || r.getFrom().equalsIgnoreCase(r.getTo())) return null;
        if (r.getFrom().equalsIgnoreCase(dataset)) return r.getTo();
        if (r.getTo().equalsIgnoreCase(dataset)) return r.getFrom();
        return null;
    }

    private static boolean isCommaJoin(RelNode rel) {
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
     * Return the single Ossie relationship linking two datasets, or null when none exists.
     * Directional-agnostic: matches (from=A, to=B) OR (from=B, to=A), names case-insensitively
     * (the same matching {@link JoinGraph} plans with). With none the join stays Cartesian: the
     * shelf translator rejects unconnected datasets before planning, while hand-written SQL may
     * mean a cross join.
     *
     * @param hasUserJoin whether the query also has joins the user wrote, which the error message
     *     then mentions
     * @throws AmbiguousJoinException when more than one matches — better than silent wrong results
     */
    private static Relationship pickRelationship(SemanticModel model, String left, String right, boolean hasUserJoin) {
        List<Relationship> matches = new ArrayList<>();
        for (Relationship r : model.getRelationships()) {
            if (r.getFrom() == null || r.getTo() == null) continue;
            if ((r.getFrom().equalsIgnoreCase(left) && r.getTo().equalsIgnoreCase(right))
                    || (r.getFrom().equalsIgnoreCase(right) && r.getTo().equalsIgnoreCase(left))) {
                matches.add(r);
            }
        }
        if (matches.isEmpty()) return null;
        if (matches.size() > 1) {
            List<String> names = new ArrayList<>();
            for (Relationship r : matches) names.add(r.getName());
            throw new AmbiguousJoinException(left, right, names, hasUserJoin);
        }
        return matches.get(0);
    }

    /**
     * The warehouse columns {@code datasetName}'s side of {@code relationship} joins on: the
     * relationship's from or to keys, which name fields in {@code 0.3.0.dev0} documents and are
     * mapped to source columns by {@link OssieSchema#joinKeyColumns}.
     */
    private static List<String> keyColumns(OssieSchema schema, Relationship relationship, String datasetName) {
        boolean isFrom = relationship.getFrom().equalsIgnoreCase(datasetName);
        List<String> keys = isFrom ? relationship.getFromColumns() : relationship.getToColumns();
        return schema.joinKeyColumns(relationship, datasetName, keys);
    }

    /**
     * Never leave a relationship's datasets as a cross join because its keys can't be paired: the
     * schema rejects such a model up front, this re-checks the keys a condition is built from.
     */
    private static void requirePairedKeys(Relationship relationship, List<String> oneSide, List<String> otherSide) {
        if (oneSide.size() == otherSide.size() && !oneSide.isEmpty()) return;
        RelationshipKeys.requirePaired(
                relationship,
                relationship.getFromColumns().size(),
                relationship.getToColumns().size());
        RelationshipKeys.requirePaired(relationship, oneSide.size(), otherSide.size());
    }

    /**
     * The ordinal of key column {@code columnName} in dataset {@code datasetName}'s row.
     *
     * @throws IllegalArgumentException when the dataset's source table has no such column: without
     *     the key the datasets would stay cross joined, which multiplies every value
     */
    private static int keyOrdinal(Relationship relationship, String datasetName, RelDataType row, String columnName) {
        for (int i = 0; i < row.getFieldCount(); i++) {
            if (row.getFieldList().get(i).getName().equalsIgnoreCase(columnName)) return i;
        }
        throw new IllegalArgumentException("Ossie relationship '" + relationship.getName()
                + "' cannot be auto-joined: the source table of dataset '" + datasetName + "' has no column '"
                + columnName + "' (columns: " + row.getFieldNames() + ")");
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
