# ossie

JVM libraries for [Apache Ossie](https://github.com/apache/ossie) /
[Open Semantic Interchange](https://open-semantic-interchange.org/).

Two artifacts:

- **[ossie-core](#ossie-core)** — DTOs + YAML/JSON reader / writer.
  Zero dependencies beyond Jackson. Use this when you need to read,
  emit, or round-trip OSI semantic model documents on the JVM.
- **[ossie-sql](#ossie-sql)** — Apache Calcite adapter + shelf-state
  query engine. Point it at an OSI YAML plus a JDBC URL for any
  relational warehouse and get a query surface (typed shelf-state
  builder OR raw SQL passthrough) with cross-dataset joins,
  metric composition, and dialect handling.

Both are Apache 2.0, JDK 21+, and designed to be used outside the
Saiku project.

---

## ossie-core

Read, write, and round-trip Ossie semantic model documents. Zero
dependencies beyond Jackson.

### What it does

- **Read** OSI YAML *or* JSON documents into a typed DTO tree. Jackson's
  YAMLMapper accepts both formats, so you can point it at dbt Core
  1.12's `target/osi_document.json` unmodified.
- **Write** an OSI YAML document from the same DTO tree, ready for any
  OSI-compatible consumer.
- **Round-trip** losslessly, so a read followed by a write produces
  semantically identical output.

Designed to be used outside the Saiku project — no Spring, no JAX-RS,
no Mondrian, no Calcite. If your JVM tool needs to understand or emit
OSI semantic models, this is the smallest thing that will do it.

### Quick start

Add the dependency (Maven Central release is pending; releases are
published to GitHub Packages under `spiculedata/ossie` in the meantime):

```xml
<dependency>
    <groupId>bi.saiku.ossie</groupId>
    <artifactId>ossie-core</artifactId>
    <version>0.2.1</version>
</dependency>
```

Read a document — YAML or JSON, same call:

```java
import bi.saiku.ossie.OssieYamlReader;
import bi.saiku.ossie.model.OssieDocument;

var doc = new OssieYamlReader().read(Paths.get("model.ossie.yaml"));
System.out.println(doc.getVersion());       // "0.3.0.dev0" (or a legacy version)
System.out.println(doc.getModel().getName());
System.out.println(doc.getModel().getDatasets().size());
doc.getReadWarnings().forEach(System.out::println);  // anything the reader mapped or dropped
```

Traverse the tree:

```java
for (var sm : doc.getEffectiveSemanticModels()) {
    for (var ds : sm.getDatasets()) {
        System.out.println("dataset: " + ds.getName() + " → " + ds.getSource());
        for (var f : ds.getFields()) {
            System.out.println("  field: " + f.getName() + " (label: " + f.getLabel() + ")");
        }
    }
    for (var m : sm.getMetrics()) {
        System.out.println("metric: " + m.getName());
    }
}
```

Emit a document:

```java
import bi.saiku.ossie.OssieYamlWriter;

var doc = new OssieDocument();
// ... build up the tree ...
new OssieYamlWriter().write(doc, Paths.get("my-model.ossie.yaml"));
```

Resolve AI-context synonyms to canonical entity names, without writing
your own tree walk:

```java
import bi.saiku.ossie.OssieSynonymIndex;

var model = doc.getSemanticModel().get(0);
var metrics = OssieSynonymIndex.buildMetricIndex(model);
// If the LLM (or the user) said "revenue" or "top-line" or "REVENUE",
// resolve it to the canonical metric name declared in the YAML.
String canonical = OssieSynonymIndex.resolve("revenue", metrics);
// → "net_revenue" (assuming the metric declared that synonym)
```

Walk the knowledge-graph half of the spec — concepts, their
attributes, and their associations to other concepts. Useful for
consumers that want an entity-level view of the model (an LLM
prompt-builder that names the entities before drilling into their
SQL representation, or a schema browser that surfaces the concept
graph alongside the tables):

```java
for (var entry : doc.getOntology()) {
    var concept = entry.getConcept();
    System.out.println("concept: " + concept.getName() +
        " (id-by: " + concept.getIdentifyBy() + ")");
    for (var rel : entry.getRelationships()) {
        System.out.println("  " + rel.getName() + " → " +
            rel.getRoles().get(0).getConcept() +
            " (" + rel.getMultiplicity() + ")");
    }
}
```

Reject documents at unknown spec versions — useful in CI or when you
want to fail fast on drift:

```java
var doc = new OssieYamlReader()
    .setStrictVersion(true)
    .read(Paths.get("model.ossie.yaml"));
// Throws UnsupportedOssieVersionException if the version isn't in
// OssieYamlReader.SUPPORTED_VERSIONS.
```

### Spec versions and document shapes

| Version | Status upstream | Shape |
| --- | --- | --- |
| `0.1.0`, `0.1.1` | released (0.1.1, Dec 2025) | legacy |
| `0.2.0.dev0` | abandoned development label — there is no 0.2.0 | legacy |
| `0.3.0.dev0` | current development version, unreleased and mutable | current |

- **Legacy shape:** models in a `semantic_model` array; vendor payloads
  in `custom_extensions` with `data` as a JSON *string*; expressions in
  `expression.dialects`.
- **Current shape:** one model at the document root; vendor payloads in
  `nonportable_extensions` with `data` as an *object*; the portable
  `OSSIE_SQL_2026` expression in `expression.sql` and opaque variants
  in `expression.nonportable_dialects`. Also new: dataset-scoped
  `metrics`, relationship `cardinality` (default `ManyToOne`),
  `display_name`, `datatype` and `extended_metadata` on fields and
  metrics, string-or-object `ai_context`, and structured
  `source: {kind: table, identifier: [...]}`.

**Reading.** `OssieYamlReader` reads every version above into the same
model. Legacy names map to the current ones: `custom_extensions` entries
appear in `getCustomExtensions()` / `getNonportableExtensions()` with
the string parsed into `getDataNode()` (the original string is still
returned by `getData()`); `dialects` become `getNonportableDialects()`
(`getDialects()` is a deprecated alias of the same list). In a
`0.2.0.dev0` document (the only legacy version that defined one) the
first `OSSIE_SQL_2026` dialect entry is *copied* into `getSql()`; the
entry stays in the dialect list, so code that reads `getDialects()` sees
what it saw before and a `0.2.0.dev0` write gives the list back
unchanged. `ANSI_SQL` and every other dialect stay opaque — they are
never promoted to the portable form. A `0.3.0.dev0` expression that has
only `sql` has an empty `getDialects()`: callers that looked for an
`ANSI_SQL` entry should read `getSql()` first. Nothing is dropped silently:
everything the reader changed, every property the model has no place
for, and every payload it could not map is listed in
`doc.getReadWarnings()`.

A document without `version` (which the specification requires) is
read as the version its shape implies, reported by `getVersion()` and
by a `VERSION_ASSUMED` warning. A `semantic_model` wrapper reads as
`0.2.0.dev0` (the default legacy version, so its `OSSIE_SQL_2026`
entries are promoted as in any `0.2.0.dev0` document). Root `datasets` /
`relationships` / `metrics`, or root `concepts` (an upstream ontology
document), read as `0.3.0.dev0`. Otherwise the `version` of a model
inside `ontology_mappings` decides, and an `ontology` /
`ontology_mappings` block with none reads as `0.2.0.dev0`. An empty or
null legacy block never makes a flat document legacy, so the engine never
evaluates a current-shape document with legacy semantics. Strict mode
rejects every version-less document.

Root `name`, `description`, `ai_context` or extensions beside a
`semantic_model` array or `ontology_mappings`, with no root `datasets` /
`relationships` / `metrics`, describe the document, not another model:
they are not read as a model (reported as `UNKNOWN_PROPERTY`), as in
0.1.0. They are not kept, so writing such a document back drops them.

**Writing.** `OssieYamlWriter.writeAsString(doc)` writes the shape of
the document's own `version`, so a document read and written again
keeps its shape (and its legacy `data` strings byte-for-byte). A
`new OssieDocument()` still declares `0.2.0.dev0` and so writes the
legacy shape — existing producers' output does not change. To write the
current shape, set `doc.setVersion(OssieVersions.CURRENT)` or convert
explicitly:

```java
OssieYamlWriter.Result r = new OssieYamlWriter().write(doc, OssieVersions.CURRENT);
r.yaml();      // the document in the 0.3.0.dev0 shape
r.warnings();  // e.g. NO_PORTABLE_SQL for an expression that only has ANSI_SQL
```

Writing `0.3.0.dev0` throws `OssieWriteException` for a document with
more than one model or with embedded `ontology` / `ontology_mappings`
blocks (upstream moved those to separate ontology and mapping documents,
which this library does not write yet) instead of dropping them.
Writing a legacy version reports, as warnings, constructs that legacy
consumers may ignore (dataset metrics, cardinality, extended metadata,
structured sources that can't become a dotted string). When a legacy
target already has a different `ANSI_SQL` entry, the portable `sql` is
written as an `OSSIE_SQL_2026` entry rather than dropped. A document
whose `version` this library does not list (read with strict checking
off) is written back in the shape it was read in.

`OssieYamlReader.SUPPORTED_VERSIONS` names the versions the reader
knows; `setStrictVersion(true)` rejects others.

**Rejected documents.** Reading throws `IOException` for a document
that has no single meaning: a repeated YAML key (the error gives line
and column), a relationship whose `from_columns` and `to_columns` differ
in length, or two datasets of one model whose names differ only in case
(consumers match dataset names case-insensitively). Documents up to
`OssieYamlReader.MAX_DOCUMENT_CODE_POINTS` (32 Mi code points, about
32 MB) are read; larger ones are rejected with an error naming that
limit. A relationship must list at least one column in both
`from_columns` and `to_columns`. The YAML parser counts only content
toward that limit, not comments, and Jackson's 20M-character string
limit does not apply to YAML input, so treat the limit as protection
against oversized models, not as a cap on raw input size.

A `0.3.0.dev0` document is also rejected when it breaks a name or
reference rule of the specification: a field and a dataset metric of
one dataset with the same name (they share one namespace); two fields,
dataset metrics, model metrics or relationships with the same name; a
`primary_key` or `unique_keys` entry that is not a field of the dataset
or names a field twice (entries compare ignoring case, as the spec
says); a relationship whose `from`/`to` is not a declared dataset or
whose `from_columns`/`to_columns` are not fields of it. On top of the
specification, this engine also rejects field, dataset-metric and
model-metric names that differ only in case (including a field and a
metric of one dataset): it resolves names ignoring case, so one of them
would be unreachable. The error names each problem and where it is.

Other documents are still read, as earlier releases read them: legacy
versions (`0.1.x`, `0.2.0.dev0`), and legacy-shaped documents with a
version this library does not list. Each such problem becomes an
`INVALID_MODEL` read warning, and their keys and relationship columns
may name source columns, as those versions allowed.
`OssieEngine.builder().semanticModel(doc)` applies the same checks to
a document built in code: a `0.3.0.dev0` document that breaks them
throws `IllegalArgumentException`; for any other document the problems
are logged at WARN (apart from those the reader already recorded as
read warnings), and a legacy document whose dataset names differ only
in case is logged too rather than rejected.

Compatibility:

- **JDK** — 21+.
- **dbt Core** — reads `target/osi_document.json` from dbt 1.12 and up
  verbatim.

### Upstream fixtures

`src/test/resources/upstream/` vendors upstream's schema, its example
semantic models and its portability fixtures at a pinned commit (see the
README there). `UpstreamFixturesTest` checks that each reads without
warnings, writes back losslessly and validates against
`ossie-schema.json`.

---

## ossie-sql

Execute queries against an OSI semantic model, backed by any JDBC
warehouse. Apache Calcite adapter + shelf-state query engine.

Depends on `ossie-core` (for the DTOs) plus Calcite. Compiles the
semantic model into virtual Calcite tables at runtime; user queries
authored either as typed shelf-state (`OssieQuery`) or as raw SQL get
planned against those virtual tables, auto-joined via the
relationship declarations, and executed on the underlying warehouse.

### Quick start

```xml
<dependency>
    <groupId>bi.saiku.ossie</groupId>
    <artifactId>ossie-sql</artifactId>
    <version>0.2.1</version>
</dependency>
```

### End-to-end example

Point the engine at your Ossie YAML plus the warehouse where the
underlying tables live. Build a shelf-state query and execute:

```java
import bi.saiku.ossie.sql.OssieEngine;
import bi.saiku.ossie.sql.OssieQuery;
import bi.saiku.ossie.sql.OssieResult;

try (var engine = OssieEngine.builder()
        .semanticModel(Path.of("orders.ossie.yaml"))
        .jdbcUrl("jdbc:postgresql://warehouse:5432/analytics")
        .credentials("saiku_reader", "***")
        .build()) {

    var query = OssieQuery.builder()
        .model("Orders")
        .factDataset("orders")
        .rows("customers", "customer_country")
        .values("total_revenue")
        .sortByMetric("total_revenue", "DESC")
        .limit(10)
        .build();

    OssieResult result = engine.execute(query);
    for (var row : result.getRecords()) {
        System.out.println(row);
    }
    System.out.println("Generated SQL: " + result.getGeneratedSql());
}
```

### Preview SQL without executing

```java
String sql = engine.compile(query);
// SELECT "customers"."COUNTRY" AS "customers.customer_country",
//        SUM("orders"."ORDER_TOTAL") AS "total_revenue"
// FROM "orders"
// LEFT JOIN "customers" ON "orders"."CUSTOMER_ID" = "customers"."ID"
// GROUP BY "customers"."COUNTRY"
// ORDER BY "total_revenue" DESC
// LIMIT 10
```

### Raw SQL over the semantic model

The engine also exposes `openConnection()` — a plain JDBC connection
whose datasets appear as virtual tables. Any BI tool, ORM, or LLM
code path that speaks JDBC gets a semantic-aware query surface:

```java
try (var engine = OssieEngine.builder()
        .semanticModel(doc)
        .jdbcUrl("jdbc:postgresql://warehouse/analytics")
        .credentials("reader", "***")
        .build();
     var conn = engine.openConnection();
     var stmt = conn.createStatement();
     var rs = stmt.executeQuery(
         "SELECT \"customers\".\"COUNTRY\", COUNT(*) " +
         "FROM \"customers\", \"orders\" " +
         "GROUP BY \"customers\".\"COUNTRY\"")) {
    // ... iterate ...
}
```

Use one connection per thread, as with most JDBC drivers. Calcite keeps a
connection's open statements in a map that is not thread-safe, so threads
that share one see some of their statements fail. `openConnection()` is
cheap: an engine's connections share its schemas and its pool of warehouse
connections, and `execute` / `executeSql` can be called from any thread.
Closing a connection closes the statements and results still open on it.

`customers` and `orders` are Ossie datasets, not warehouse tables.
Ossie's auto-join wires the join between them from the
`relationships` block in the YAML — you don't write the ON clause. It
rewrites the query before Calcite plans it, so it reads the query as
written: datasets in a comma join are joined on their relationships in
any order of `FROM` (`FROM orders, regions, customers` joins orders to
customers and customers to regions), while a join you write with
`JOIN ... ON` (inner or outer) keeps your condition, and only the comma
joins around it get relationship keys. An inner join is joined through:
`FROM regions, orders JOIN customers ON ...`, which Calcite reads as
`(regions, orders) JOIN customers ON ...`, joins regions to customers
on their relationship. When it cannot pick one join, the query fails
rather than run as a cross join: two relationships between one pair of
comma-joined datasets, or relationships that link a dataset to more
than one of the others (a cycle), are errors; so is a relationship key
column that the source table lacks, and a comma join no relationship
links while one links it to a dataset the same query block reads
through an outer join (`FROM a, b LEFT JOIN c ON ...`) and no positive
equality (`=` or `IS NOT DISTINCT FROM`) in that block's `WHERE` or
inner joins relates the two (the outer join's own `ON`, another
`UNION` branch or a subquery does not count), and a relationship to a
dataset the comma join reads more than once (`FROM orders o1, orders
o2, customers c`). Write every join with `JOIN ... ON` in those cases.
Two reads of one dataset are never joined on a relationship, so
`FROM orders o1, orders o2` stays a cross join.
If a `Hook.PROGRAM` handler added after Ossie's replaces Calcite's
program instead of wrapping it, a query with a comma join fails rather
than skip the auto-join. Datasets that no relationship links are left
as written, so a
comma join of them is a cross join; the auto-join does not add
datasets the query does not name, so `FROM orders, regions` stays a
cross join even when customers would link them. Before 0.2.0 the
auto-join was a planner rule: it replaced a `JOIN ... ON` next to a
comma join with the relationship's condition, and some orders of
`FROM` with four datasets ran as a cross join.

Besides the datasets, each connection carries a hidden schema
`__<model>_jdbc` with the warehouse source tables the model's datasets
read — only those; other tables of the warehouse are not reachable
through the engine. All connections of an engine share its warehouse
connection pool and the warehouse catalog (tables and their columns),
which the engine reads once: build a new engine to pick up warehouse
schema changes, and close the engine to release its pool. The pool
holds up to 8 warehouse connections; a query waits at most 30 seconds
for a free one before failing, and connections idle for 5 minutes are
closed.

A dataset `source` may name its schema: `sales.orders` (or
`catalog.schema.table`, or a `{kind: table, identifier: [...]}` source)
reads `orders` from schema `sales`; on MySQL, where schemas are
databases, `sales` names the database. Schema and table names match
ignoring case; when two schemas differ only in case (`s2` and `"S2"`),
the qualifier must spell one exactly, or the query fails. The same goes
for two tables of one schema (`tq` and `"TQ"`): the source must spell
one exactly; before 0.2.0 one of them was read without an error. A qualified
source is read with the warehouse login's privileges, so it can only
reach schemas that login can read. A schema the warehouse does not have makes the dataset
missing (queries reading it fail naming the source); before 0.2.0 the
qualifier was ignored and the table was read from the default schema.
Two datasets may not read tables of one name from different schemas.

### Your own Calcite connection (`OssieSchemaFactory`)

An application that opens its own `jdbc:calcite:` connection with a
Calcite model naming `bi.saiku.ossie.sql.internal.OssieSchemaFactory`
(operands `ossieYaml` or `ossieDocumentInline`, `modelName`, `jdbcUrl`,
`jdbcUser`, `jdbcPassword`) gets the same schema, pushdown dialects and
planner rules as `openConnection()`. It has no operand for warehouse
driver properties (`OssieEngine.Builder#jdbcProperties` on the engine):
put driver settings, such as a default schema or SSL options, in
`jdbcUrl`. Calcite fixes a connection's type
system before it reads the model, so the factory cannot set it: for a
document of any version (`0.3.0.dev0`, and since 0.2.0 legacy `0.1.x` and
`0.2.0.dev0` documents too), open the connection with the properties
`OssieSchemaFactory.connectionProperties(version)` returns, which is
`typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE`:

```
jdbc:calcite:model=/path/to/model.json;caseSensitive=false;typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE
```

Without it, a query that reads the model fails with a message naming
the property, instead of returning, for example, an integer `AVG`
truncated (Postgres, H2) or rounded (MySQL, DuckDB). Unlike the engine, such a connection reads the
warehouse catalog when it is opened and uses Calcite's own connection
pool; and filter values are whatever literals your SQL contains.

Connections over the engine and over the factory are read-only, for
documents of every version: INSERT, UPDATE, DELETE and MERGE into a
source table through the hidden `__<model>_jdbc` sub-schema fail with
"the Ossie warehouse sub-schema is read-only", and into the model's own
tables with "Ossie model tables are read-only".

### How field and metric names are resolved

In a `0.3.0.dev0` document, an expression that is one unquoted word names a
column, even when the word is a SQL keyword (`date`, `order`, `user`), except
for the words that are values themselves (`CURRENT_DATE`, `CURRENT_USER`,
`TRUE`, `NULL`…). `user` is always the column of that name, never the
database user. In a longer expression, put a keyword column in double quotes:
`"order" + 1`.

The engine picks one of two modes from the document's `version`:

- **`0.3.0.dev0` and later — upstream Apache Ossie name resolution.**
  Expression text is the portable `expression.sql`. Entries under
  `nonportable_dialects` (including `ANSI_SQL`) are opaque, as upstream
  specifies, and are never resolved: a field or metric whose expression
  has no `sql` is an error ("no portable sql; nonportable dialect
  entries are opaque") when a query uses it, and its metric view or
  join view is skipped with a warning. A field with no `expression` at
  all still reads the source column its name names.
  - A field's `sql` names columns of its dataset's `source`,
    unqualified, and is emitted with the dataset name as table alias:
    `LOWER(COUNTRY)` in `customers` becomes `LOWER("customers"."COUNTRY")`.
    Rows, columns, filters and sorts use that resolved expression, so
    computed fields group and filter correctly.
  - A dataset-scoped metric (`datasets[].metrics`) names that
    dataset's fields unqualified and raw source columns as
    `source.column`. Select it as `dataset.metric`, e.g.
    `.values("orders.total_amount")`. `AGG(source.measure)` needs a
    measure-relation source and is rejected.
  - A model metric names fields as `dataset.field` (an unqualified
    name, or a source column, is an error) and may evaluate a
    dataset-scoped metric with `AGG(dataset.metric)`.
    `AGG` takes no `DISTINCT`, `FILTER`, `WITHIN GROUP` or `OVER`.
  - **Shelf queries follow the Apache Ossie wide-table lowering**
    (`wide_table_semantics.md`, Layer 3). Each selected metric is split
    into *components*: a dataset metric is one component of its dataset;
    in a model metric each aggregate call and each `AGG(dataset.metric)`
    is one, whose *home* is the one dataset its arguments read. Components
    with the same home form a *branch*: the home dataset `LEFT JOIN`ed
    along relationship paths to the dimension and filter datasets,
    filtered, and grouped by the dimensions. So orders without a matching
    customer land in a NULL group instead of disappearing, and
    `AGG(orders.total) / COUNT(DISTINCT customers.id)` counts every
    customer, not only those with orders. Several branches are combined
    over the union of their dimension values; a branch with no row for a
    value gives its components their value over no rows (NULL for `SUM`,
    0 for `COUNT`, 0 for `COALESCE(SUM(x), 0)`, NULL for
    `SUM(x) / NULLIF(COUNT(*), 0)`).
  - **Paths** follow relationships in their to-one direction only: from
    `from` to `to` for `ManyToOne`, the reverse for `OneToMany`, both for
    `OneToOne`. A dimension or filter on the many side of a metric's
    home dataset (e.g. `order_lines.product` with `SUM(orders.amount)`)
    would double count, so it is rejected. Rejections are
    `OssieQueryException`s (an `IllegalArgumentException`) whose
    `getCode()` and message prefix give the specification's error code:
    `E_NO_PATH`, `E_PARTIAL_DIMENSION_REACHABILITY`,
    `E_UNSUPPORTED_FILTER_PATH`, `E_NO_ANCHOR` and `E_AMBIGUOUS_PATH`
    (two or more paths to a dataset, even if one is shorter, e.g. two
    relationships from `orders` to `dates`) are `OssieJoinPathException`s;
    model metrics with a field outside every aggregate
    (`E_UNAGGREGATED_FINER_GRAIN_REFERENCE`), an aggregate over several
    datasets or none, such as `COUNT(*)` (`E_AMBIGUOUS_MEASURE_GRAIN`), or
    a window function (`E_DEFERRED_WINDOWED_METRIC`) are rejected too.
    Metrics of unconnected datasets can still be selected together
    without dimensions.
  - Errors follow the specification's order (Section 8, first matching
    row): `E_INVALID_QUERY` (a reference or filter without its dataset or
    field), `E_EMPTY_AGGREGATION_QUERY` (no dimensions and no metrics),
    `E_NAME_NOT_FOUND`, `E_METRIC_IN_DIMENSIONS`, `E_FIELD_IN_METRICS`,
    then the metric rejections above, then the path errors, then
    `E_UNSUPPORTED_QUERY`.
  - A query with dimensions and no metrics returns the distinct
    dimension values from its *anchor*: the dimension dataset that
    reaches every other dimension dataset (`E_NO_ANCHOR` if none,
    `E_AMBIGUOUS_PATH` if several).
  - Beyond the specification, which allows one filter and no sorting:
    every filter applies in every branch (each filter dataset must be
    reachable from every metric), sorts (by a dimension or a selected
    metric) and the limit apply to the combined result, and an
    aggregation override applies only to a metric that is a single
    `SUM`/`AVG`/`MIN`/`MAX`/`COUNT` call without `DISTINCT` or `FILTER`
    (otherwise `E_UNSUPPORTED_QUERY`). `factDataset` is ignored: branches
    come from the metrics and the anchor from the dimensions.
  - When the data violates a relationship's declared cardinality (a
    "many-to-one" key that matches several rows), a branch still counts
    each home row once per group: it aggregates the distinct home rows
    of each group, identified by a row number synthesized over the home
    dataset (`ROW_NUMBER() OVER ()`, the "row numbering" of the Layer 2
    reference evaluation, Section 9). A declared `primary_key` is not
    trusted to be unique: the result is the Layer 2 one whether or not
    the data satisfies it, so a joined dataset whose key repeats does
    not repeat home rows, and home rows that repeat one key value still
    each count. Only a branch that joins nothing skips this. (A trusted,
    "RELY"-style opt-in that skips it for keys known to be unique may
    come later.)
  - Cost: every branch that joins another dataset takes `SELECT
    DISTINCT` over the numbered home rows before aggregating, which
    grows with the number of home rows. On a clean star (unique keys,
    0.2.0 against the previous trusted-key plan), it takes roughly 5 to
    10 times as long on PostgreSQL at 1 to 2 million home rows (2M
    orders against 1k customers: 206 ms to 2173 ms grouped by a customer
    column, 159 ms to 758 ms filtered on one), about 1.4 to 2.7 times on
    DuckDB, and about 2 to 4 times on H2 and MySQL at smaller sizes.
    PostgreSQL suffers most because the row numbering
    (`ROW_NUMBER() OVER ()`) keeps it from planning the query in
    parallel: it numbers every row in one serial pass and then
    de-duplicates every joined row in one hash aggregate, where the
    trusted-key plan aggregated in parallel workers. The ratio therefore
    grows with the table.
  - Legacy documents (`0.1.x`, `0.2.0.dev0`) do not get this: their
    shelf queries join the datasets plainly (star-join semantics), so a
    "many-to-one" key that matches several rows repeats the rows it
    matches. Move the document to `0.3.0.dev0` to count each row once.
  - Known limit: several branches are combined with `MAX`, which
    Postgres does not define for `BOOLEAN`, so a boolean-valued
    component (e.g. `BOOL_AND(x)`) fails on Postgres when combined with
    another branch; cast it to an integer in the metric instead.
  - `primary_key`, `from_columns` and `to_columns` name fields. The
    auto-join and the `<from>_JOIN_<to>` views join on the source
    column each key field reads. A key field must be a single source
    column: with a computed key the auto-join fails with an error
    naming the field, and the join view is not registered. A key column
    that the source table does not have also fails, naming the
    relationship and the column (before 0.2.0 the datasets stayed cross
    joined, which multiplied every value).
  - Expressions use the portable syntax: double-quoted identifiers,
    standard `CAST(x AS type)`, no subqueries. Postgres `::` casts and
    backtick or bracket identifiers are not accepted. Unquoted niladic
    functions (`CURRENT_DATE`, `CURRENT_TIMESTAMP`, …) stay functions.
  - On the raw-SQL connection, a metric view or join view that doesn't
    resolve is skipped with a warning in the `OssieSchema` log, so the
    query fails with "Object not found"; `engine.compile(...)` on the
    same metric reports the resolution error itself. A model metric
    whose aggregates read several datasets (e.g.
    `SUM(orders.amount) / COUNT(DISTINCT customers.id)`) has no metric
    view either, as one `SELECT` over joined datasets would disagree
    with the shelf query; query it through `OssieQuery`.
  - A structured `source: {kind: table, identifier: [...]}` reads the
    table named by the last identifier part; any other `kind` makes
    `OssieEngine.build()` throw.
- **`0.1.x` / `0.2.0.dev0` — legacy.** A field's
  `expression.dialects.ANSI_SQL` entry is the raw warehouse column (the
  field name when absent), a metric's `ANSI_SQL` text is emitted
  verbatim, and relationship columns are warehouse columns. A shelf
  query whose datasets no chain of relationships joins, or that several
  equally short join paths could join, fails with `E_NO_PATH` or
  `E_AMBIGUOUS_PATH` (before 0.2.0 it ran as a cross join that repeated
  every row; only a `WARN` was logged). Datasets on the relationship
  path between the ones a shelf query names are joined in (rows by
  `regions.label` on an `orders` fact read through `customers`); before
  0.2.0 they were left out and the named datasets were cross joined.

### What's supported

- Dimensions on Rows and Columns shelves, mapped to field expressions
  (see above)
- Metrics with inline SQL expressions (aggregations, ratios,
  arbitrary scalar arithmetic — TPC-DS's `SUM(sales) / COUNT(DISTINCT
  customer)` shape works verbatim)
- Aggregation override at query time (`.values("net_revenue", "AVG")`)
- Filters: EQ, NEQ, LT, LTE, GT, GTE, IN, BETWEEN, IS_NULL,
  IS_NOT_NULL. A filter value compares with the type of its field: on a
  text field `'007'` matches only `'007'`, on numeric and date fields it
  is converted to that type. `execute` passes values on text fields to the
  warehouse as bind parameters (any character, quotes and backslashes
  included, round-trips) and writes IN lists on text fields as escaped
  string literals, and other values as literals of the field's type. A
  value that is not valid for its field's type (`'abc'` on a number, an
  impossible date) is rejected with `IllegalArgumentException`. Numbers
  are plain digits with an optional `-` and decimals (no `+1`, `1.` or
  scientific notation); booleans are `true`, `false`, `1` or `0`; dates are
  `yyyy-MM-dd`; times and timestamps (`HH:mm[:ss[.SSS]]`, date and time
  separated by a space or `T`) carry at most millisecond precision, the
  precision Calcite compares at, so a finer value is rejected. An IN list
  with a null is rejected; use IS_NULL. IN lists may hold up to 500 values
  with characters outside ISO-8859-1, which are bound. Very long lists need
  stack: if planning runs out of it, `execute` throws an `SQLException`
  saying the filter is too large. `compile` shows every value as a string
  literal.
- Sorts by metric alias or by dimension
- Row limits
- Cross-dataset joins driven by the `relationships` block, injected
  by Calcite's planner via `OssieAutoJoinRule`
- Metric views (`SELECT * FROM "total_revenue"` where metric names
  are addressable as views — useful for tools that want the
  aggregated columns as first-class relations)

### Warehouse compatibility

Anything with a JDBC driver + a Calcite dialect: Postgres, MySQL /
MariaDB, Oracle, MSSQL, DuckDB, H2, HSQLDB, Snowflake, BigQuery,
ClickHouse. Dialect resolution flows through Calcite's
`SqlDialectFactoryImpl`; unknown warehouses fall back to the
ANSI-SQL dialect with a warning. MySQL and MariaDB use Calcite's MySQL
dialect with string literals escaped as MySQL reads them (backslashes
included) and `||` written as `CONCAT` (MySQL reads `||` as logical OR
unless `PIPES_AS_CONCAT` is set), for documents of every version; when
the server's `sql_mode` includes `NO_BACKSLASH_ESCAPES`, only quotes are
doubled.

On MySQL / MariaDB, fixed-width `CHAR(n)` columns reach Calcite as
`VARCHAR(n)`, for documents of every version, through the engine and
through your own `OssieSchemaFactory` connection alike. Calcite would
otherwise compare a `CHAR(n)` column with string literals padded to `n`
characters, which MySQL's default (no-pad) collations never match: filters
such as `c IN ('EAST', 'WEST')` returned no rows. Literals now reach MySQL
as written and it applies its own `CHAR` rules, as in SQL run on it
directly; `CHAR` values come back without trailing spaces, as MySQL
returns them.

On MySQL / MariaDB, unsigned integer columns are given signed types so
that Calcite never handles a value as unsigned (it handed a `BIGINT
UNSIGNED` value of 2^63 or more that it held itself to the result as a
negative number, and a NULL `INT UNSIGNED` as 0). `TINYINT`, `SMALLINT`
and `INT UNSIGNED` become `SMALLINT`, `INTEGER` and `BIGINT`. `BIGINT
UNSIGNED` becomes `DECIMAL(20, 0)`, so all of its values are exact, in
documents of every version (all of them use the Ossie type system's
38-digit `DECIMAL`).

A cast of a column to a narrower integer type (`CAST(u AS BIGINT)`,
`CAST(ui AS INTEGER)`, `CAST(us AS SMALLINT)`, `CAST(ut AS TINYINT)`)
is range-checked on MySQL / MariaDB. MySQL's `CAST(x AS SIGNED)`
reinterprets the bits of an unsigned value (2^64 - 1 came back as -1),
and Calcite wrote casts to `SMALLINT` / `TINYINT`, which MySQL does not
parse. A value that does not fit now raises an error that says so. This
applies to integer and scale-0 `DECIMAL` operands.

DuckDB's unsigned and `HUGEINT` columns reach Calcite untyped, and their
values pass through as the driver returns them.

`CHAR(n)` values follow Postgres's model on every warehouse, for documents
of every version:

- A `CHAR(n)` value keeps its pad inside expressions: concatenation,
  `CHAR_LENGTH`, `POSITION`, `SUBSTRING` and the value returned
  (`c || '|'` is `'ab   |'` for a `CHAR(5)` column holding `'ab'`, on
  warehouses that store the pad: H2 and Postgres).
- A cast or conversion of a `CHAR(n)` value to `VARCHAR`, written in the
  query or added by Calcite (as when a `CHAR` value is compared with a
  `VARCHAR` one, or combined with one in `COALESCE`, `CASE` or `UNION`),
  drops the pad, as Postgres converts `bpchar` to `text`:
  `CAST(c AS VARCHAR(5)) || '|'` is `'ab|'`. A cast to a shorter
  `VARCHAR(m)` keeps the pad up to `m` characters.
- In comparisons the `CHAR` side's pad never counts, so a `CHAR(5)` key
  joins a `VARCHAR(5)` key holding the same text, and `UPPER(c) = 'AB'`
  is true. Trailing spaces in a `VARCHAR` value do count: `c = v` is false
  when `v` holds `'ab '`, as on Postgres, MySQL and DuckDB.
- Trailing characters in a `VARCHAR` value also count on MySQL and
  MariaDB where the column's collation pads with spaces (every MariaDB
  default, MySQL's `utf8mb4_bin`): `=`, `<>` and `IS DISTINCT FROM`
  compare `CHAR_LENGTH` too, so `v = 'abc'` no longer matches `'abc  '`;
  `<`, `<=`, `>` and `>=` (and `IN`, `BETWEEN`) decide by length when one
  string's bytes begin the other's, as in Calcite, so `'abc'` sorts below
  `'abc  '` and below `'abc'` followed by a tab, whatever the column's
  character set. Against a literal of printable ASCII characters MySQL
  still reads an index range; against other literals and columns it reads
  the whole index, and every ordering comparison costs some time per row.
- **Grouping, `DISTINCT`, `UNION`, joins and every other comparison of
  strings follow the warehouse's collation**, with its case, accent and
  pad rules, where Calcite compares the characters themselves. On MySQL
  8.4's default collation (`utf8mb4_0900_ai_ci`) `'abc' = 'ABC'` and
  `'e' = 'é'` are true, `'ß' < 'ss'` is false, and `GROUP BY` puts each
  pair in one group; on MariaDB's defaults (PAD SPACE) `GROUP BY` and
  `DISTINCT` also put `'abc'` and `'abc  '` in one group. Use a binary
  collation (`utf8mb4_bin`, `utf8mb4_0900_bin`) on the columns where that
  matters.

MySQL strips the pad when it reads a `CHAR` column and DuckDB has no `CHAR`
type, so there `c || '|'` is `'ab|'`. Value changes for existing 0.1 / 0.2
documents and raw SQL (`c` a `CHAR(5)` column holding `'ab'`, `v` and `s`
`VARCHAR` columns):

- Postgres: `CHAR_LENGTH(c)` is 5 (was 2), so a filter such as
  `CHAR_LENGTH(c) = 2` keeps no rows (it kept the row); `c || s` keeps the
  pad (`'ab   abc'`, was `'ababc'`); `UPPER(c) = 'AB'`,
  `LOWER(c) IN ('ab', 'cd')` and `c || '' = 'ab'` are true (were false).
- H2: a `CHAR` key joined to a `VARCHAR` key now matches (it matched no
  rows); trailing spaces in a `VARCHAR` value now count when it is compared
  with a `CHAR` value, so `c = v` is false when `v` holds `'ab '` (it was
  true) and `c < v` is then true (it was false); `CAST(c AS VARCHAR(5)) =
  'ab   '` is false (was true); `UPPER(c) = UPPER(v)` is true for equal
  text (it was false); values converted to `VARCHAR` lose the pad, so
  `COALESCE(c, v) || '|'` and `CASE WHEN ... THEN c ELSE v END || '|'` are `'ab|'` (were `'ab   |'`), a
  `UNION` of `c` and `v` no longer keeps `'ab   '` and `'ab'` as two
  values, and `GROUP BY CASE WHEN ... THEN c ELSE v END` puts them in one
  group; `c LIKE 'ab'` is false (was true).
- MySQL, Postgres and DuckDB: `CAST(s AS CHAR(5)) || '|'` is padded
  (`'abc  |'`), `CHAR_LENGTH(CAST(s AS CHAR(5)))` is 5, and on DuckDB
  `CAST(s AS CHAR(2))` truncates to `'ab'`.

A row-value IN subquery, `(a, b) [NOT] IN (SELECT c, d ...)`, follows SQL's
three-valued logic in raw SQL on a connection that holds an Ossie schema (engine
or factory), in every document version. A row is FALSE as soon as one pair of
non-null values differs, UNKNOWN if no pair differs but one value is NULL, and
TRUE if every pair is equal. Calcite's own rewrite returns UNKNOWN whenever any
left-hand column is NULL. So `NOT IN` dropped rows that differed in another
column, and `IN` used as a value gave NULL instead of FALSE, with no error.
Ossie rewrites the parse tree (through a global Calcite hook, only for Ossie
connections) into a correlated scalar subquery that ranks the subquery rows as
equal, not different, or different; in a `WHERE` or `ON` condition `NOT IN`
becomes `NOT EXISTS` of the rows not different. A plain `IN` in a `WHERE`,
`HAVING` or `ON` condition is left as it is, because Calcite already gets that
right.
`(a, b) <> ALL (...)` is rewritten as `NOT IN` and `(a, b) = ANY (...)` as `IN`.
A `NOT IN` that is a top-level `AND` conjunct of `HAVING` and compares only
`GROUP BY` columns (no `ROLLUP`, `CUBE` or `GROUPING SETS`) is moved to `WHERE`,
where it filters the same rows. When the left side holds an aggregate or a
window, or a row-value IN in `HAVING` cannot move (next to an aggregate under
`OR`, say), the rewrite cannot apply, so such a query fails if a compared column
can be NULL. On MySQL / MariaDB, Calcite's `IS [NOT] DISTINCT FROM` (which its
decorrelator writes) is sent as `<=>`, and a cast of a boolean to `BOOLEAN` as
its operand. On Calcite 1.41, two row-value IN subqueries used as values in one
select list, a `NOT IN` in a join condition, and a `NOT IN` over a subquery with
`ORDER BY ... LIMIT` fail to prepare in Calcite's decorrelator (1.42 plans
them).

Calcite's decorrelator answers some correlated subqueries wrongly with no error,
handwritten `EXISTS` ones included. Ossie plans two of them another way: a derived
table's `WHERE` is merged with the one around it, and `EXISTS` of a query that refers
to no outer row but has a subquery of its own (it was true for every row) runs as
`COUNT(*) > 0`. It refuses the others, with an error that says what to write instead:

- `NOT EXISTS` or a row-value `NOT IN` that refers to a row of a query further out
  than the one it is in;
- a subquery over a derived table with its own `DISTINCT`, `GROUP BY`, `UNION` or
  `LIMIT`, when both refer to the outer row and the derived table compares the same
  outer column by anything but `=`, or the subquery is an `EXISTS` with an `=` of its
  own. A row-value `IN` used as a value counts as such a subquery.

The rewrite costs more than a plain `NOT IN`, because the warehouse compares
every row with every subquery row on a non-equi condition instead of running a
hash anti-join, so the time grows with the product of the two row counts. In a
`WHERE` or `ON` condition `NOT IN` becomes `NOT EXISTS (SELECT 1 FROM q WHERE
<not different>)`. With 10,000 × 10,000 rows on PostgreSQL that took 5.1 s,
against 5.4 s before (when the answer was wrong). With 20,000 × 20,000 rows on
DuckDB it took 5.9 s, against 1.1 s before. `IN` / `NOT IN` used as a value is a
correlated scalar subquery, which costs more: 15 s and 25 s on the same data
(6.5 s and 1.0 s before).
A cheaper split (an equi anti-join plus `NOT EXISTS` branches for the NULL cases)
is answered wrongly by Calcite 1.42's decorrelator, so it is not used.

IN lists stay predicates, pushed to the warehouse as `IN (...)`, in shelf
filters, in raw SQL run on a connection that holds an Ossie schema (engine or
factory), and in the expressions of metrics read through their views. By
default Calcite turns an IN list of 20 or more values into a join with
`VALUES`; on Postgres those values are compared with a `CHAR(n)` column as
text, so the list matched no rows and NOT IN matched every row. Ossie sets
Calcite's IN-list threshold through a global Calcite hook that applies only to
statements on connections with an Ossie schema; other Calcite connections in
the same JVM keep the default. Calcite expands views without that hook, so a
metric view's SQL has each long list rewritten as ORs of IN lists (ANDs of NOT
IN lists) of at most 19 values. This is tested on Postgres, MySQL, DuckDB and
H2 with lists of up to 3001 values. A pushed-down list is not split for
warehouses that cap its length: Oracle rejects more than 1000 values in one
IN list (ORA-01795).

A `LIKE` without `ESCAPE` has no escape character (only `%` and `_` are
special). On Postgres and H2, which read a backslash in a pattern as an
escape by default, it is pushed down as `LIKE pattern ESCAPE ''`, for
documents of every version. MariaDB still reads a backslash as the escape
with `ESCAPE ''`, and under `NO_BACKSLASH_ESCAPES` too, so on MySQL and
MariaDB, in either sql_mode, the pattern is written with `!` as its escape
and each `!` in it doubled (`LIKE 'a\\_b!!' ESCAPE '!'` for
`LIKE 'a\_b!'`; `REPLACE(pattern, '!', '!!')` when the pattern is not a
literal). This does not depend on what the server reports itself as, so a
proxy that rewrites the server version does not change it.

`SIMILAR TO` has no escape character either unless `ESCAPE` names one,
and `.` is any character, as in Calcite. On Postgres (which reads a
backslash as an escape and `.` as itself) and DuckDB (which reads the
pattern as a regular expression) a literal pattern is translated to a
regular expression with that meaning, matched with `~ '^(?:...)$'` on
Postgres and `regexp_full_match` on DuckDB. A pattern that is not a
literal, or one using `[:class:]`, a backslash or `&` in brackets, or
`(?`, fails with an error on these two warehouses, as does one Calcite
rejects (`| * % _ ( ) + ? { }` in brackets). H2 and MySQL / MariaDB
do not run `SIMILAR TO`.

Date parts keep Calcite's numbering on Postgres, MySQL / MariaDB, DuckDB
and H2, for documents of every version: `EXTRACT(DOW FROM d)` and
`DAYOFWEEK(d)` in raw SQL and legacy expressions count Sunday as 1 and
Saturday as 7, and `EXTRACT(WEEK FROM d)` / `WEEK(d)` is the ISO 8601 week
number. Postgres and DuckDB count `DOW` from Sunday as 0, H2's `DOW` and
`WEEK` follow the JVM's locale, and MySQL's `EXTRACT(WEEK)` starts weeks on
Sunday from 0, so these are pushed down as `MOD(EXTRACT(ISODOW FROM d), 7) + 1`,
`ISO_WEEK(d)` (H2) and `WEEK(d, 3)` (MySQL). In a `0.3.0.dev0` field or
metric, `DAYOFWEEK` is the ISO day number (Monday 1), as the spec defines it.

Arithmetic follows Calcite (standard SQL) on every warehouse, for documents
of every version, the shelf, raw SQL and `OssieSchemaFactory` connections:

- `x / 0` and `MOD(x, 0)` raise an error, for integer, DECIMAL and DOUBLE
  `x` alike (a NULL operand still gives NULL). Postgres and H2 do this
  natively; on MySQL, MariaDB and DuckDB, which return NULL (or Infinity),
  Ossie writes the division as `COALESCE(a / NULLIF(b, 0), <error>)`. DuckDB
  reports `Invalid Input Error: Division by zero`. MySQL and MariaDB have no
  function that raises an error in a query, so the error is an overflow whose
  message quotes the text: `Data truncation: BIGINT UNSIGNED value is out of
  range in '(~(0) + char_length('Division by zero'))'`. To keep the error out
  of rows that a condition excludes, the dividing operands of `AND` and `OR`
  are written last, and an aggregate whose `CASE` or `FILTER` guards a
  division keeps the guard around it. On MySQL / MariaDB this makes
  `WHERE i / z > 4 OR z = 0` return rows where Postgres, which does not
  reorder `OR`, raises the error.
- Dividing an integer by an integer truncates toward zero (`-7 / 2` is
  `-3`), unsigned integers included. DuckDB's unsigned columns, which its
  JDBC driver reports untyped, are typed from their type names: `UTINYINT`,
  `USMALLINT` and `UINTEGER` as the signed type that holds every value.
  `UBIGINT` (and `HUGEINT`) have no such type and stay untyped, so a
  division with one raises an error asking for a cast first, to `BIGINT`
  or `DECIMAL(38, 0)`; comparisons, joins and plain reads of them are exact.
  `OSSIE_SQL_2026` expressions in 0.3 documents use true division instead
  (below).
- `CAST(x AS TINYINT)` is a `TINYINT` cast on DuckDB (the Postgres dialect
  writes `SMALLINT`, which read 255 back as -1), so a value out of range
  raises DuckDB's error.
- `MOD` keeps the sign of the dividend and the fraction of a DECIMAL or
  DOUBLE dividend (`MOD(-7.50, 2)` is `-1.50`, also on H2).
- `^` is bitwise XOR, as in Calcite, not POWER (`2 ^ 3` is `1`); use
  `POWER(a, b)` for powers.

Calcite's `TIMESTAMP` and `TIME` have millisecond precision, so Ossie reads
times and timestamps at milliseconds on every warehouse. A time or timestamp
column that can hold more than three fractional digits (Postgres and H2 above
precision 3, every DuckDB `TIMESTAMP` and `TIME`, MySQL / MariaDB `DATETIME`,
`TIMESTAMP` and `TIME` above fsp 3, H2 `WITH TIME ZONE` types above precision 3,
DuckDB `TIMESTAMPTZ`, `TIMETZ` and `TIMESTAMP_NS`) is read truncated to milliseconds in the
SQL sent to the warehouse, so a value is the same wherever it is used: returned,
grouped, joined, counted, or compared, whether the warehouse or Calcite does the
comparison. `10:00:00.123456` and `10:00:00.123457` are the same value,
`10:00:00.123`. A comparison of such a column with a literal is sent as a range
on the column (`ts = TIMESTAMP '… .123'` as `ts >= '… .123' AND ts < '… .124'`),
so an index on the column still serves it. A cast to a smaller precision
(`CAST(ts AS TIMESTAMP)` is `TIMESTAMP(0)`) truncates, as Calcite does, on every
warehouse; the warehouses themselves round. A typed time or timestamp literal
with more than three fractional digits (`TIMESTAMP '… .123456'`) is rejected in
SQL on an Ossie connection, because Calcite would truncate it, as is an interval
literal with more than three fractional second digits (`INTERVAL '0.123456'
SECOND`) and text with more digits compared with a column Calcite types as ANY.
Text cast to or compared with a time or timestamp (`ts = '… .123456'`,
`CAST('… .1239' AS TIMESTAMP(3))`, an IN list) is read as Calcite reads it: to
milliseconds, rounding up when the fourth digit is 5 or more (`.1239` is `.124`).
Shelf filter values with more than milliseconds are rejected.

Bound parameters follow the same rule. A date, time or timestamp parameter in SQL
sent to the warehouse is bound as the text of its wall-clock value, so the JVM's
time zone and its daylight-saving changes don't move it. On a connection from
`OssieEngine` (`openConnection`, `execute`, `executeSql`), `setTimestamp` and
`setObject` reject a value with more than milliseconds. On both those connections
and `jdbc:calcite:model` connections, a parameter sent to the warehouse is
rejected if it is text with more than three fractional digits, a `java.time` value
with more than milliseconds, a value with a time zone or offset (`OffsetDateTime`,
`ZonedDateTime`, `Instant`; bind a `LocalDateTime`), text that isn't a date or
time, or a date or timestamp outside years 0001 to 9999. A `java.time` value is
bound as a proleptic Gregorian date, so dates before 1582 match the rows the
warehouse stores for them.

Limits:

- On `jdbc:calcite:model` connections, Avatica truncates a bound `java.sql.Timestamp`
  to milliseconds as it is set, and drops the era of a `java.sql.Timestamp` or
  `java.sql.Date` before year 1 (6 BC is bound as 0006), with no error. Use
  `OssieEngine.openConnection` for checked binds, where both are rejected.
- A column Calcite types as `ANY` (DuckDB `TIMESTAMPTZ`, `TIMETZ`, `TIMESTAMP_S`,
  `TIMESTAMP_MS`, `TIMESTAMP_NS`, and H2 `WITH TIME ZONE` types) is read at
  milliseconds, but Calcite can't use it in a date function (`EXTRACT`, `FLOOR`), and
  a `setTimestamp` value compared with it reaches the warehouse as a number. Those
  queries fail with an error rather than return a wrong value. Compare it with a
  literal or text, or `CAST` it to `TIMESTAMP` first.

---

## OSSIE_SQL_2026 semantics

`ossie-sql` evaluates portable expressions (`OSSIE_SQL_2026`) with the semantics Apache Ossie
fixes, whatever the warehouse does natively. `OssieSql2026Rewriter` rewrites each portable
expression for the target engine (detected from the JDBC URL) before Calcite plans it:

| Rule | Postgres | MySQL | DuckDB | H2 |
| --- | --- | --- | --- | --- |
| `/` is true division | dividend × `1.0` | dividend × `1.000000` (see below) | dividend × `1.0` | dividend × `1.0` |
| `ROUND` half away from zero, of the decimal value (see below) | `NUMERIC` | `DECIMAL(65, 30)` | native or `DECIMAL(38, s)` | native |
| `GREATEST`/`LEAST` NULL if any argument is NULL | `CASE` | `CASE` | `CASE` | `CASE` |
| `DAYOFWEEK` is ISO (Mon 1 .. Sun 7): `DAYOFWEEK(d)`, `EXTRACT`, `DATE_PART` | `EXTRACT(ISODOW)` | shifted `DAYOFWEEK()` | `EXTRACT(ISODOW)` | `EXTRACT(ISODOW)` |
| `DATE_TRUNC(part, d)`, weeks start on Monday, operand's type kept | `DATE_TRUNC` | `DATE_FORMAT` (ISO `%x%v` weeks; quarter from the year's start) | `time_bucket` (see below) | `DATE_TRUNC` (`ISO_WEEK`) |
| `DATEDIFF` counts boundaries crossed | calendar parts / Julian day | same | same | same |
| ASC NULLS LAST, DESC NULLS FIRST by default (see below) | native | `IS NULL` sort key | explicit `NULLS FIRST` | explicit clause |

MySQL gives a DECIMAL quotient only `div_precision_increment` (default 4) more decimal places than
the dividend, so its dividend gets six places (Calcite pushes `CAST(x AS DECIMAL(p, 6)) / y`) and
`1 / 3` is `0.3333333333` rather than `0.33333`. `DATE_TRUNC` takes the parts `year`, `quarter`,
`month`, `week`, `day`, `hour`, `minute` and `second` as a string literal; any other part is
rejected. It is rewritten to Calcite's `FLOOR(d TO unit)`, which each pushdown dialect prints as
the warehouse's truncation; `week` is rewritten to `FLOOR((d - INTERVAL '1' DAY) TO WEEK) +
INTERVAL '1' DAY`, the Monday, and printed as the warehouse's week truncation.

Calcite's own `FLOOR(d TO WEEK)`, in raw SQL and in documents of every version, starts weeks on
Sunday (`FLOOR(DATE '2024-01-31' TO WEEK)` is 2024-01-28), and is pushed down so on Postgres,
DuckDB, MySQL / MariaDB and H2: the warehouse's Monday truncation of the next day, minus a day
(`DATE_TRUNC('WEEK', d + INTERVAL '1' DAY) - INTERVAL '1' DAY`), or on DuckDB a 7-day
`time_bucket` from a Sunday. On H2, legacy documents keep Calcite's stock dialect, which writes
`FLOOR(d TO WEEK)`, and H2 rejects it. `CEIL(d TO WEEK)` is not pushed down on any of them: the
warehouse rejects the statement.

`ROUND` and DECIMAL quotients give Calcite's answer on every engine, or fail with an error:

- `ROUND(x, d)` of a DOUBLE rounds the shortest decimal form of `x` (the digits Java prints),
  half away from zero, so `ROUND(1.005, 2)` is `1.01` and `ROUND(2.675, 2)` is `2.68`, although
  the binary DOUBLE nearest 1.005 is slightly below it. Postgres rounds `CAST(CAST(x AS TEXT) AS
  NUMERIC)`. MySQL and MariaDB round `CAST(x AS DECIMAL(65, 30))`; a column or literal `x` above
  10^(16 − d) is returned unchanged (it has no digits below the d-th place). DuckDB uses its own
  `ROUND` where that is exact (`|x|·10^d` below 10^15 and not near a tie) and otherwise a
  DECIMAL(38, s) that holds `x` exactly. NULL gives NULL, also for NULL places.
- A cast in the query to fewer decimal places truncates, as Calcite does, on every engine:
  `CAST(276.1666 AS DECIMAL(10, 2))` is `276.16`. Use `ROUND` to round. Values Calcite computes
  itself (`AVG`, `VAR_*`, `STDDEV_*` and quotients) are rounded.
- A DECIMAL quotient has the scale Calcite gives it, rounded half away from zero. DuckDB computes
  it exactly in HUGEINT; Postgres, MySQL and H2 divide a widened dividend natively.
- A product of quotients, `(a / b) * (c / e)`, is computed as one quotient, `(a * c) / (b * e)`,
  rounded once at the product's scale (Postgres keeps only about 20 significant digits in a
  quotient). A windowed `AVG` divides its sum as computed and rounds once. Windows run on H2 too
  (Calcite's stock H2 dialect evaluates them itself and its casts truncate). On DuckDB, `HAVING`
  and window functions over quotients, means and deviations run; a mean of a quotient computed
  below the aggregate (`AVG(d / 3)`) reads the sum at the places DuckDB computed; the variance
  under `STDDEV_*` is a DOUBLE quotient of its exact parts, so a small variance keeps its digits;
  a DOUBLE cast to a DECIMAL is rounded half away from zero first.
- Known: a variance of a quotient (`VAR_POP(d / 3)`) can differ in the last places of its scale.
  Calcite squares the quotient cast to its type but sums it as computed, and Postgres, MySQL and
  H2 compute it with more places, so a one-row `VAR_POP(d / 3)` gives 0.0000000000001 there, not
  0. DuckDB uses Calcite's type for both.
- Known errors, never wrong values: on MySQL / MariaDB, `ROUND` of a DOUBLE expression that is not
  a column or literal fails at more than 12 places, or from about 8.3 × 10^34; `ROUND` of a value
  below 10^-13 to more than 12 places fails. On DuckDB, `ROUND` of a value below 10^-20 to 20 or
  more places, and of a value from 10^38 to fewer than −21 places, fails.
- A quotient nested inside another is rounded to its own scale first, and that scale follows
  each engine's DECIMAL rules, so digits beyond the intermediate scale of `a / b / c` can differ
  by engine.

DuckDB's own `date_trunc` turns the date parts of a TIMESTAMP into a DATE and the clock parts of a
DATE into a TIMESTAMP, so the DuckDB pushdown picks its form by the operand's type:

| Operand type | Pushed down as | Result |
| --- | --- | --- |
| `DATE`, `TIMESTAMP` | `time_bucket(INTERVAL '1 month', d)` (weeks: `'7 days'`, from a Monday) | the operand's type |
| any type Calcite sees as `ANY` because DuckDB's JDBC driver reports no standard type for it: `TIMESTAMPTZ`, `TIMESTAMP_S`, `TIMESTAMP_MS`, `TIMESTAMP_NS`, and also non-timestamp types such as `INTERVAL`, `UUID` and `JSON` | `(date_trunc('MONTH', (d)) + ((d) - (d)))` | `TIMESTAMP` for the `TIMESTAMP_*` types; `TIMESTAMPTZ` truncated in the session time zone; for other types whatever DuckDB gives (an error for `UUID` and `JSON`) |
| any other operand type | `date_trunc('MONTH', d)` | as DuckDB returns it |

Adding the zero interval `d - d` turns a DATE result back into a TIMESTAMP and leaves a TIMESTAMPTZ
(and NULL) as it is. `time_bucket` would truncate a TIMESTAMPTZ in UTC, not the session zone.

A DuckDB `TIMESTAMPTZ` value comes back as an `OffsetDateTime` for the instant DuckDB stores, on
every path (shelf queries, `executeSql`, `openConnection` and `OssieSchemaFactory` connections over
`jdbc:duckdb:`). DuckDB's JDBC driver in versions after 1.1.3 (seen with 2.0.1) converts the value to the
JVM's default time zone and takes the offset at the wrong instant, so near a daylight-saving
transition it returns another instant (Europe/London: `2024-10-27 00:30Z` read as `01:30Z`). Ossie
computes the value from the stored microseconds instead and keeps the offset the driver gives
(UTC from older drivers; the JVM zone's offset at that instant from newer ones). Over the Quack
driver (`jdbc:quack:`) values are read as that driver returns them.

Which expressions are portable, and how far the semantics reach, depends on the document
`version` (this builds on the name resolution in "How field and metric names are resolved"):

- **`0.3.0.dev0` and later — every expression.** The top-level `expression.sql` is resolved by
  `FieldNameResolver` and the resolved expression is then rewritten for the engine, for fields
  (rows, columns, filters, sorts), dataset and model metrics, and the metric views reached through
  raw SQL (`executeSql`, `openConnection`). `nonportable_dialects` entries are never executed. The
  engine-wide changes below always apply.
- **`0.2.0.dev0` — portable-only expressions.** An expression with an `ANSI_SQL` entry runs that
  entry verbatim, exactly as before, even if it also has an `OSSIE_SQL_2026` entry, so no legacy
  model that ran before changes behaviour. Only an expression whose `dialects` list has an
  `OSSIE_SQL_2026` entry and no `ANSI_SQL` entry (`ossie-core` also copies it into `sql`) is
  rewritten; such expressions did not run at all before. A portable field expression that is not a
  bare column has its unqualified columns qualified with its dataset (`UPPER(STATUS)` in `orders`
  becomes `UPPER("orders"."STATUS")`), so joined datasets sharing a column name are not ambiguous.
  Only the expression text is rewritten: the engine-wide changes below do **not** apply.
- **`0.1.x` — nothing.** Every dialect entry is opaque; the `ANSI_SQL` entry runs verbatim, exactly
  as before OSSIE_SQL_2026 support.

**Engine-wide changes for `0.3.0.dev0` documents.** For every query on a `0.3.0.dev0` document,
raw `executeSql` included:

- *Default NULL placement.* On DuckDB (`jdbc:duckdb:`, `jdbc:quack:`) and H2 (`jdbc:h2:`) URLs the
  pushdown dialect (`OssieSqlDialects`) describes the warehouse's real NULL ordering, so pushed-down
  sorts keep Calcite's (and Ossie's) default: `ASC NULLS LAST`, `DESC NULLS FIRST`.
- *38-digit DECIMALs* (`OssieTypeSystem`), on the Calcite connection and in every pushdown dialect:
  the Postgres, DuckDB and H2 dialects above, the MySQL dialect (65 digits), and for unknown
  engines (Snowflake, Redshift, SQL Server, Oracle…) Calcite's auto-detected dialect rebuilt with a
  38-digit DECIMAL limit, keeping its syntax. True division of a BIGINT or wide DECIMAL, and the
  expanded `ROUND(a / b, 2)`, therefore push down no `DECIMAL(19, …)` cast that would overflow.
- *`AVG` keeps its fraction* (`OssieTypeSystem`): the mean of an integer or DECIMAL argument is a
  `DECIMAL(38, max(s, 6))`, so `AVG` of the integers 1, 2 and 5 is `2.666667`, not `2`. Calcite's
  default types the mean as its argument and casts the warehouse's result back to it. The places
  are kept even when they take integer digits from the argument: `AVG` of a `DECIMAL(38, 0)` is a
  `DECIMAL(38, 6)` (1 and 2 give `1.5`). On Postgres, H2 and DuckDB a mean or sum with more than
  32 integer digits then fails with the warehouse's overflow error. MySQL and MariaDB are the
  exception: their `CAST` would clamp such a value, so it is sent as `DECIMAL(65, s)`, their
  widest, and the mean comes back exact even though it does not fit the declared type.
  Windowed `STDDEV` and `VAR` (`STDDEV_POP(x) OVER (...)`) run too, and are rounded at the same
  scale as the grouped forms.
  Warehouse DECIMAL columns keep their declared precision, up to the connection's limit. A column
  the connection cannot type exactly (no declared precision, as Postgres `numeric` and H2
  `NUMERIC`; more digits than the limit; a scale above it) fails, naming the column, in any query
  that reads it; other queries on its table run. Comparing two exact numbers whose common DECIMAL
  type would need more digits than the limit (a `DECIMAL(38, 0)` column with `1.2345`) is made
  exact: with a literal (`k = 1.2345` is false, `k < 1.2345` is `k <= 1`, also in `HAVING`), and
  when the common type has no decimal places, with a column, subquery or join key too (`k = s`
  compares `k` with `s` only where `s` is whole, `k > s` is `k > FLOOR(s)`, and `IN`, `NOT IN`,
  `ALL` and `SOME` subqueries are rewritten the same way). It fails with an error saying it
  `cannot be compared exactly` when the common type keeps some decimal places (a `DECIMAL(38, 2)`
  with a `DECIMAL(10, 4)` column), or when the statement casts to a DECIMAL of 19 or more digits
  itself. Giving such values one type anywhere else (`COALESCE(k, 1.5)`, a `CASE`, `NULLIF`, the
  columns of a `UNION`, `INTERSECT`, `EXCEPT` or `VALUES`, a cast of the full precision with
  fewer places) fails with an error saying it `would drop decimal places`; so does
  `COALESCE(b, 1.5)` on a BIGINT on a legacy connection, whose limit is 19 digits. These checks
  apply to statements on a connection that holds an Ossie schema, at any depth, unless the
  statement reads only tables of other schemas; other Calcite connections in the same JVM are
  unchanged. A `Hook.PROGRAM` handler of your own that replaces Calcite's program, rather than
  wrapping the one it is given, makes such a statement fail, as the exact plan would not run.
  `AVG` of a floating-point argument stays floating-point. `STDDEV_POP`, `STDDEV_SAMP`, `VAR_POP`
  and `VAR_SAMP`, which Calcite computes from the same mean, keep their fractions too
  (`STDDEV_POP` of 1, 2, 2, 2 is `0.433013`). A Calcite connection you open yourself over
  `OssieSchemaFactory` (your own `model.json`) gets this, and the 38-digit DECIMALs, only with the
  connection property `typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE`
  (`OssieSchemaFactory.connectionProperties`); without it, queries on a document of any version
  fail rather than return different numbers.

**Full OSSIE_SQL_2026 guarantees are for `0.3.0.dev0` documents.** Legacy documents (any version)
keep the previous pushdown dialects, so ANSI_SQL expressions and sorts push down as before (except
for the integer-division and division-by-zero changes listed in the release notes), but
since 0.2.0 they share the Ossie type system: `AVG` of an integer or DECIMAL column keeps its
fraction (`AVG` of 5 and 6 is `5.5`; before 0.2.0 it was `5` on Postgres and H2 and `6` on MySQL
and DuckDB). The previous dialects push down DECIMAL casts of up to 38 digits, as that type system
derives them, so the mean of a column whose sum passes 10^13 (epoch milliseconds, say) is not
cast into a 19-digit DECIMAL that overflows. In a `0.2.0.dev0` document a portable-only expression
gets the text rewrites with the previous dialects: its sorts use the warehouse's native NULL
placement. Move the document to `0.3.0.dev0` for the full semantics.

**Known gaps.**

- Unknown engines (`OTHER`): `DAYOFWEEK` and `DATE_TRUNC('week', ...)` are rejected with an
  error, because the ISO mapping and the first day of the week are engine-specific; NULL placement is whatever Calcite's auto-detected dialect assumes. The
  38-digit DECIMAL limit assumes the warehouse accepts `DECIMAL(38, s)` (engines capped lower,
  such as DB2 at 31 digits, reject the cast); a dialect class that cannot be rebuilt fails the
  connection rather than pushing down 19-digit casts. A rebuilt dialect that ignores the type
  system it is given (BigQuery's still reports 19 digits) is used as is; BigQuery prints a bare
  `NUMERIC` cast, so this does not cap its casts.
- A text value with a backslash is refused, with an error, on a warehouse that may read the
  backslash as an escape and that Ossie has no dialect of its own for (Snowflake, BigQuery,
  ClickHouse, Redshift, Hive, Spark, Firebolt, ParAccel, Phoenix, Netezza and databases it does not recognise).
  MySQL and MariaDB are recognised by product name when another driver's URL is used, and
  escape it.
- A range on a Postgres ENUM column (`BETWEEN`, or a lower and an upper bound) fails with the
  warehouse's "operator does not exist"; list the values with `IN` instead. Other comparisons
  work.
- A `NUMERIC` column without a declared precision (Postgres, H2) cannot be read: a query that
  uses it fails with an error naming the column, because its values would be rounded to whole
  numbers. Declare it `NUMERIC(p, s)` or read it through a view that casts it. Other columns of
  the table are unaffected (with Calcite 1.41, Calcite itself rejects the whole table).
- `DATE_PART` parts other than year, quarter, month, day, hour, minute, second, dayofyear and
  dayofweek (for example `week`, `millisecond`) are passed through unchanged.
- NULL placement assumes the warehouse's default session settings (H2 `DEFAULT_NULL_ORDERING`,
  etc.); a changed setting is not detected.
- Window frames are passed through as written; MySQL's `RANGE` frame support differs from the
  other engines' and is not adjusted.
- Arguments of expanded `ROUND`, `GREATEST`, `LEAST` and `DATEDIFF` are evaluated more than once.

## Related

- [Apache Ossie](https://github.com/apache/ossie) — the OSI
  specification and reference schema.
- [Open Semantic Interchange initiative](https://open-semantic-interchange.org/).
- [Saiku](https://github.com/spiculedata/saiku) — the
  reference JVM consumer this library was extracted from.

## Contributing

Issues and PRs welcome at
[github.com/spiculedata/ossie](https://github.com/spiculedata/ossie).

`mvn test` runs the round-trip suite. `mvn verify` also runs
[Spotless](https://github.com/diffplug/spotless) using Palantir Java
Format — apply with `mvn spotless:apply` before opening a PR.

## Licence

Apache License 2.0.
