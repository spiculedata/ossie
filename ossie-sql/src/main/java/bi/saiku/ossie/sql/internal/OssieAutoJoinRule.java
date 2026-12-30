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
 * <p>The comma joins reachable from a join without passing through any other node form a region;
 * each operand of the region is a unit: an Ossie dataset scan, a join the user wrote (inner or
 * outer, kept with its own condition: its datasets never get a relationship key between them), a
 * filter or column projection over either, or anything else (a subquery, a non-Ossie table),
 * which no relationship links. The units are chained: each next unit is one that exactly one
 * relationship links to the units already joined, whatever the order of FROM. Units no
 * relationship links stay cross joined.
 *
 * <p>Errors instead of a cross join that repeats every row:
 *
 * <ul>
 *   <li>Two relationships link one pair of datasets across a comma join, or relationships link a
 *       unit to more than one dataset already joined (a cycle): {@link AmbiguousJoinException}.
 *   <li>A relationship key column is not a column of the dataset's source table: {@link
 *       IllegalArgumentException} naming the relationship and column.
 * </ul>
 *
 * <p>A region that reads one dataset twice ({@code FROM A a, A b}), or datasets of two Ossie
 * schemas, is left unchanged.
 */
public final class OssieAutoJoinRule {

    private static final Logger log = LoggerFactory.getLogger(OssieAutoJoinRule.class);

    private static final AtomicBoolean HOOK_INSTALLED = new AtomicBoolean();

    /** The rewrite as a program step: the whole query, before the standard program. */
    static final Program PROGRAM =
            (planner, rel, requiredOutputTraits, materializations, lattices) -> rewrite(rel, datasetsRead(rel));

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
     * @param queryDatasets the datasets the whole query reads, lower-cased
     */
    static RelNode rewrite(RelNode rel, Set<String> queryDatasets) {
        if (isCommaJoin(rel)) {
            RelNode rewritten = rewriteRegion(rel, queryDatasets);
            if (rewritten != null) return rewritten;
        }
        List<RelNode> inputs = new ArrayList<>();
        boolean changed = false;
        for (RelNode input : rel.getInputs()) {
            RelNode rewritten = rewrite(input, queryDatasets);
            inputs.add(rewritten);
            changed |= rewritten != input;
        }
        RelNode node = changed ? rel.copy(rel.getTraitSet(), inputs) : rel;
        return node.accept(new RexShuttle() {
            @Override
            public RexNode visitSubQuery(RexSubQuery subQuery) {
                RelNode inner = rewrite(subQuery.rel, datasetsRead(subQuery.rel));
                RexSubQuery visited = (RexSubQuery) super.visitSubQuery(subQuery);
                return inner == subQuery.rel ? visited : visited.clone(inner);
            }
        });
    }

    /** The region rooted at {@code join}, rebuilt; null when it applies no relationship or can't be rebuilt. */
    private static RelNode rewriteRegion(RelNode join, Set<String> queryDatasets) {
        RelBuilder builder = RelFactories.LOGICAL_BUILDER.create(join.getCluster(), null);
        Rebuild rebuild = new Rebuild(builder, queryDatasets);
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

    /** One rebuild of a comma-join region. */
    private static final class Rebuild {
        private final RelBuilder builder;
        private final Set<String> queryDatasets;
        private OssieSchema schema;
        private boolean relationshipApplied;
        /** Each rebuilt dataset's full scan row, for finding key columns by name. */
        private final Map<String, RelDataType> scanRows = new HashMap<>();

        Rebuild(RelBuilder builder, Set<String> queryDatasets) {
            this.builder = builder;
            this.queryDatasets = queryDatasets;
        }

        /** Rebuild one subtree: a region, a scan, a filter, a column projection, a user join, or another node. */
        Built unit(RelNode rel) throws CannotRebuild {
            if (isCommaJoin(rel)) return region(rel);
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
            RelNode node = rewrite(rel, queryDatasets);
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
         * The comma joins rooted at {@code rel}, rebuilt: each next unit is one a relationship links
         * to those already joined; units nothing links are cross joined.
         */
        private Built region(RelNode rel) throws CannotRebuild {
            List<RelNode> operands = new ArrayList<>();
            List<int[]> columns = regionColumns(rel, operands);
            List<Built> units = new ArrayList<>();
            boolean hasUserJoin = false;
            for (RelNode operand : operands) {
                Built unit = unit(operand);
                units.add(unit);
                hasUserJoin |= unit.hasUserJoin();
            }
            List<Integer> pending = new ArrayList<>();
            for (int i = 1; i < units.size(); i++) pending.add(i);
            int[] unitOffsets = new int[units.size()];
            Built current = units.get(0);
            while (!pending.isEmpty()) {
                int chosen = pending.get(0);
                Link link = null;
                for (int candidate : pending) {
                    link = link(current, units.get(candidate), hasUserJoin);
                    if (link != null) {
                        chosen = candidate;
                        break;
                    }
                }
                pending.remove(Integer.valueOf(chosen));
                if (link == null) requireUnrelatedElsewhere(current, units.get(chosen), rel);
                unitOffsets[chosen] = current.width();
                current = join(current, units.get(chosen), link, hasUserJoin);
            }
            int[] map = new int[columns.size()];
            for (int i = 0; i < map.length; i++) {
                int unit = columns.get(i)[0];
                map[i] = unitOffsets[unit] + units.get(unit).map()[columns.get(i)[1]];
            }
            return new Built(current.node(), map, current.datasets(), current.offsets(), hasUserJoin);
        }

        /**
         * Before cross joining {@code next} to {@code joined}, which no relationship links: fail when
         * a relationship links either to a dataset the query joins outside this comma join. Calcite
         * reads {@code FROM a, b JOIN c ON …} as {@code (a, b) JOIN c ON …}, so a relationship from
         * {@code a} to {@code c} cannot join the comma join of {@code a} and {@code b}, and the cross
         * join would repeat every row of the result.
         */
        private void requireUnrelatedElsewhere(Built joined, Built next, RelNode region) {
            Set<String> inRegion = new HashSet<>();
            for (String d : datasetsRead(region)) inRegion.add(d);
            List<String> sides = new ArrayList<>(joined.datasets());
            sides.addAll(next.datasets());
            for (String dataset : sides) {
                for (Relationship r : schema.model().getRelationships()) {
                    String other = otherEnd(r, dataset);
                    if (other == null) continue;
                    String key = other.toLowerCase(Locale.ROOT);
                    if (!queryDatasets.contains(key) || inRegion.contains(key)) continue;
                    throw new IllegalArgumentException("Ossie cannot auto-join the comma join of " + joined.datasets()
                            + " and " + next.datasets() + ": no relationship links them, but relationship '"
                            + r.getName() + "' links '" + dataset + "' to '" + other
                            + "', which the query joins outside that comma join (FROM a, b JOIN c ON ... reads as"
                            + " (a, b) JOIN c ON ...); write every join in the query as JOIN ... ON");
                }
            }
        }

        /**
         * Collect the operands of the comma joins rooted at {@code rel} (through column projections)
         * into {@code operands}; returns, for each column of {@code rel}, its operand and column.
         */
        private List<int[]> regionColumns(RelNode rel, List<RelNode> operands) {
            List<int[]> columns = new ArrayList<>();
            if (rel instanceof Project project && isColumnsOnly(project) && isCommaJoin(project.getInput())) {
                List<int[]> inner = regionColumns(project.getInput(), operands);
                for (RexNode e : project.getProjects()) columns.add(inner.get(((RexInputRef) e).getIndex()));
            } else if (isCommaJoin(rel)) {
                Join commaJoin = (Join) rel;
                columns.addAll(regionColumns(commaJoin.getLeft(), operands));
                columns.addAll(regionColumns(commaJoin.getRight(), operands));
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

        /** Join {@code next} to {@code joined} on {@code link}'s keys, or cross join it when null. */
        private Built join(Built joined, Built next, Link link, boolean hasUserJoin) throws CannotRebuild {
            RexNode condition = builder.getRexBuilder().makeLiteral(true);
            if (link != null) {
                condition = keyCondition(link, joined, next);
                relationshipApplied = true;
            }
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
