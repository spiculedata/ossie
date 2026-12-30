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

Add the dependency (Maven Central release is pending; snapshots are
published to GitHub Packages under `spiculedata/ossie` in the meantime):

```xml
<dependency>
    <groupId>bi.saiku.ossie</groupId>
    <artifactId>ossie-core</artifactId>
    <version>0.1.0</version>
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
    <version>0.1.0</version>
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

`customers` and `orders` are Ossie datasets, not warehouse tables.
Calcite's auto-join rule wires the join between them from the
`relationships` block in the YAML — you don't write the ON clause.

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

### Your own Calcite connection (`OssieSchemaFactory`)

An application that opens its own `jdbc:calcite:` connection with a
Calcite model naming `bi.saiku.ossie.sql.internal.OssieSchemaFactory`
(operands `ossieYaml` or `ossieDocumentInline`, `modelName`, `jdbcUrl`,
`jdbcUser`, `jdbcPassword`) gets the same schema, pushdown dialects and
planner rules as `openConnection()`. Calcite fixes a connection's type
system before it reads the model, so the factory cannot set it: for a
`0.3.0.dev0` document, open the connection with the properties
`OssieSchemaFactory.connectionProperties(version)` returns, which is
`typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE`:

```
jdbc:calcite:model=/path/to/model.json;caseSensitive=false;typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE
```

Without it, a query that reads the model on a `0.3.0.dev0` document
fails with a message naming the property, instead of returning, for
example, an integer `AVG` truncated or rounded by the warehouse. Legacy
documents need no extra property and keep Calcite's default type
system, as before. Unlike the engine, such a connection reads the
warehouse catalog when it is opened and uses Calcite's own connection
pool; and filter values are whatever literals your SQL contains.

Connections over the engine and over the factory are read-only, for
documents of every version: INSERT, UPDATE, DELETE and MERGE into a
source table through the hidden `__<model>_jdbc` sub-schema fail with
"the Ossie warehouse sub-schema is read-only", and into the model's own
tables with "Ossie model tables are read-only".

### How field and metric names are resolved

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
    each home row once per group if its home dataset declares a
    `primary_key`: it aggregates the distinct home rows of each group.
    A branch whose joins all match the joined dataset's `primary_key`
    skips this, as no home row can repeat. Known limit: a home dataset
    without a `primary_key` (or with a computed one) counts a home row
    once per matching row.
  - A declared `primary_key` is trusted to be unique, in the spirit of
    the specification's "RELY" constraints (Appendix A.1); it is not
    checked against the data. If it is not unique:
    - a joined dataset whose `primary_key` has duplicates matches a home
      row more than once, and since the join is on that key the
      `DISTINCT` above is skipped, so values can be inflated (e.g.
      `order_lines` → `orders` → `customers` with a customer duplicated
      counts that customer's lines twice: 4 instead of 2);
    - a home dataset with exact duplicate rows under its `primary_key`
      counts such a row once in each group (the `DISTINCT` collapses
      it) but twice in a query without dimensions, so the groups do not
      add up to the total.
  - Known limit: several branches are combined with `MAX`, which
    Postgres does not define for `BOOLEAN`, so a boolean-valued
    component (e.g. `BOOL_AND(x)`) fails on Postgres when combined with
    another branch; cast it to an integer in the metric instead.
  - `primary_key`, `from_columns` and `to_columns` name fields. The
    auto-join and the `<from>_JOIN_<to>` views join on the source
    column each key field reads. A key field must be a single source
    column: with a computed key the auto-join fails with an error
    naming the field, and the join view is not registered.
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
  verbatim, and relationship columns are warehouse columns. Shelf
  queries keep their previous behaviour: datasets with no relationship
  path between them are **not** rejected, so they still run as a cross
  join (wrong totals), and datasets with several join paths are not
  rejected either; ossie-sql logs a `WARN` from
  `OssieShelfSqlTranslator` naming the datasets. Add the missing
  relationship, or move the document to `0.3.0.dev0` to have such
  queries rejected. Intermediate datasets are not added for legacy
  documents.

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
  or, in a 0.3 document, `DECIMAL(38, 0)` (legacy documents' DECIMALs stop
  at 19 digits); comparisons, joins and plain reads of them are exact.
  `OSSIE_SQL_2026` expressions in 0.3 documents use true division instead
  (below).
- `CAST(x AS TINYINT)` is a `TINYINT` cast on DuckDB (the Postgres dialect
  writes `SMALLINT`, which read 255 back as -1), so a value out of range
  raises DuckDB's error.
- `MOD` keeps the sign of the dividend and the fraction of a DECIMAL or
  DOUBLE dividend (`MOD(-7.50, 2)` is `-1.50`, also on H2).
- `^` is bitwise XOR, as in Calcite, not POWER (`2 ^ 3` is `1`); use
  `POWER(a, b)` for powers.

---

## OSSIE_SQL_2026 semantics

`ossie-sql` evaluates portable expressions (`OSSIE_SQL_2026`) with the semantics Apache Ossie
fixes, whatever the warehouse does natively. `OssieSql2026Rewriter` rewrites each portable
expression for the target engine (detected from the JDBC URL) before Calcite plans it:

| Rule | Postgres | MySQL | DuckDB | H2 |
| --- | --- | --- | --- | --- |
| `/` is true division | dividend × `1.0` | dividend × `1.000000` (see below) | dividend × `1.0` | dividend × `1.0` |
| `ROUND` half away from zero | spec equivalent (`SIGN`/`FLOOR`) | spec equivalent | native | native |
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
the warehouse's truncation.

DuckDB's own `date_trunc` turns the date parts of a TIMESTAMP into a DATE and the clock parts of a
DATE into a TIMESTAMP, so the DuckDB pushdown picks its form by the operand's type:

| Operand type | Pushed down as | Result |
| --- | --- | --- |
| `DATE`, `TIMESTAMP` | `time_bucket(INTERVAL '1 month', d)` (weeks: `'7 days'`, from a Monday) | the operand's type |
| any type Calcite sees as `ANY` because DuckDB's JDBC driver reports no standard type for it: `TIMESTAMPTZ`, `TIMESTAMP_S`, `TIMESTAMP_MS`, `TIMESTAMP_NS`, and also non-timestamp types such as `INTERVAL`, `UUID` and `JSON` | `(date_trunc('MONTH', (d)) + ((d) - (d)))` | `TIMESTAMP` for the `TIMESTAMP_*` types; `TIMESTAMPTZ` truncated in the session time zone; for other types whatever DuckDB gives (an error for `UUID` and `JSON`) |
| any other operand type | `date_trunc('MONTH', d)` | as DuckDB returns it |

Adding the zero interval `d - d` turns a DATE result back into a TIMESTAMP and leaves a TIMESTAMPTZ
(and NULL) as it is. `time_bucket` would truncate a TIMESTAMPTZ in UTC, not the session zone.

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
  default types the mean as its argument and casts the warehouse's result back to it. The added
  places never take integer digits from the argument: for a `DECIMAL(p, s)` that Calcite types
  with `p` digits (for example through a `CAST`), `DECIMAL(38, 0)` keeps scale 0 and
  `DECIMAL(36, 0)` gets 2, because Calcite casts the sum to the mean's type before dividing.
  Warehouse columns wider than 19 digits currently reach Calcite as `DECIMAL(19, s)`, a
  pre-existing limit of the JDBC schema's column metadata, so a mean of such a column has 32
  integer digits (19 before this change).
  `AVG` of a floating-point argument stays floating-point. `STDDEV_POP`, `STDDEV_SAMP`, `VAR_POP`
  and `VAR_SAMP`, which Calcite computes from the same mean, keep their fractions too
  (`STDDEV_POP` of 1, 2, 2, 2 is `0.433013`). DuckDB divides the DECIMAL sum by the count in
  `DOUBLE`, so there a mean of large BIGINTs or wide DECIMALs is good to about 16 significant
  digits. The same applies to variance and standard deviation, which Calcite computes as sums of
  squares, so on DuckDB they lose precision when the values are large and close together
  (`VAR_POP` of 3000000000 … 3000000003 gives `0`, not `1.25`). A Calcite connection you open yourself over
  `OssieSchemaFactory` (your own `model.json`) gets this, and the 38-digit DECIMALs, only with the
  connection property `typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE`
  (`OssieSchemaFactory.connectionProperties`); without it, queries on a `0.3.0.dev0` document
  fail rather than return different numbers.

**Full OSSIE_SQL_2026 guarantees are for `0.3.0.dev0` documents.** Legacy documents (any version)
keep the previous dialects and Calcite's default type system, so ANSI_SQL expressions and sorts
push down as before, except for the integer-division and division-by-zero changes listed in the
release notes. `AVG` of an integer or DECIMAL column is still returned in the column's type, and an
integer mean is truncated toward zero. On DuckDB and MySQL the division in Calcite's `AVG` and
`STDDEV` / `VAR` expansions used to be exact and is now an integer division, so these results
change for small values too: `AVG` of {1, -2, 3} is `0` (it was `1`), and these engines now agree
with H2, PostgreSQL and Calcite. In a `0.2.0.dev0` document a portable-only expression gets the text
rewrites under that legacy type system: its sorts use the warehouse's native NULL placement, and
DECIMAL casts Calcite pushes down stay capped at 19 digits, so true division of values from about
10^18, and the expanded `ROUND` of a quotient from about 10^10, can overflow (known gap). Move the
document to `0.3.0.dev0` for the full semantics.

**Known gaps.**

- Unknown engines (`OTHER`): `DAYOFWEEK` and `DATE_TRUNC('week', ...)` are rejected with an
  error, because the ISO mapping and the first day of the week are engine-specific; NULL placement is whatever Calcite's auto-detected dialect assumes. The
  38-digit DECIMAL limit assumes the warehouse accepts `DECIMAL(38, s)` (engines capped lower,
  such as DB2 at 31 digits, reject the cast); a dialect class that cannot be rebuilt fails the
  connection rather than pushing down 19-digit casts. A rebuilt dialect that ignores the type
  system it is given (BigQuery's still reports 19 digits) is used as is; BigQuery prints a bare
  `NUMERIC` cast, so this does not cap its casts.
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
