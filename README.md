# ossie-core

JVM library for reading, writing, and round-tripping [Apache
Ossie](https://github.com/apache/ossie) / [Open Semantic
Interchange](https://open-semantic-interchange.org/) semantic model
documents. Zero dependencies beyond Jackson.

## What it does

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

## Quick start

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

var doc = new OssieYamlReader().read(Paths.get("target/osi_document.json"));
System.out.println(doc.getVersion());               // "0.1.1"
System.out.println(doc.getSemanticModel().size());  // 1
System.out.println(doc.getSemanticModel().get(0).getDatasets().size());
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

## Compatibility

- **OSI spec versions** — the DTO tree covers the v0.1.x and v0.2.x
  wire formats. `OssieYamlReader.SUPPORTED_VERSIONS` names the exact
  versions the reader knows about. Unknown top-level and per-entity
  fields are silently ignored (`@JsonIgnoreProperties(ignoreUnknown =
  true)`), so additive spec changes round-trip without breaking older
  consumers.
- **JDK** — 21+.
- **dbt Core** — reads `target/osi_document.json` from dbt 1.12 and up
  verbatim.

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
