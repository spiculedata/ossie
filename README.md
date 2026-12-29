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
// FROM "orders", "customers"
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
    dataset-scoped metric with `AGG(dataset.metric)`, which is
    inlined as that metric's aggregate over the query's joined rows.
    `AGG` takes no `DISTINCT`, `FILTER`, `WITHIN GROUP` or `OVER`.
    **Fan-out check:** because `AGG` reads the joined rows rather than
    the dataset's own rows, `AGG(a.metric)` is rejected when any other
    dataset in the query is reached from `a` across a relationship
    step towards its *many* side — directly or along a chain
    (`a → b → c`), and whether that dataset comes from the metric or
    only from the shelf (fact dataset, rows, columns, filters, sorts).
    A dataset metric selected directly (`.values("a.metric")`) is
    checked the same way. Paths are the shortest within the query's
    datasets.
  - **Join paths:** every dataset a query or model metric reads must be
    connected through the `relationships` block (names match
    case-insensitively). Where two datasets are related only through a
    third (`orders → customers → countries`), the intermediate dataset
    is added to the FROM list automatically. Datasets no chain of
    relationships connects are rejected with `OssieJoinPathException`
    (an `IllegalArgumentException`) naming them, instead of running a
    cross join that multiplies rows; a model metric like that has no
    metric view (skipped with a warning). When a dataset can be joined
    in more than one equally good way — two relationships between the
    same pair, a cycle (`orders → customers`, `orders → addresses`,
    `addresses → customers`), or a diamond with two equally short
    paths (`orders → customers → countries` and `orders → stores →
    countries`) — the query is rejected with `OssieJoinPathException`
    (`isAmbiguous()`) listing the alternatives, instead of picking one
    by declaration order. Naming the intermediate dataset in the query
    (e.g. a `customers` field on the shelf) picks the path.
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
    same metric reports the resolution error itself.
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
  IS_NOT_NULL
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
ANSI-SQL dialect with a warning.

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
  the Postgres, DuckDB and H2 dialects above, MySQL's stock dialect (65 digits), and for unknown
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
  connection property `typeSystem=bi.saiku.ossie.sql.internal.OssieTypeSystem#INSTANCE`.

**Full OSSIE_SQL_2026 guarantees are for `0.3.0.dev0` documents.** Legacy documents (any version)
keep the previous dialects and Calcite's default type system, so ANSI_SQL expressions and sorts
push down exactly as before; that includes `AVG` of an integer or DECIMAL column, which Calcite
returns in the column's type (an integer mean is truncated). In a `0.2.0.dev0` document a portable-only expression gets the text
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
