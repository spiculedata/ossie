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

## Compatibility

- **OSI spec versions** — DTOs cover the v0.1.x and v0.2.x wire
  formats. Version strings on documents are not validated at read time;
  future spec additions are ignored via
  `@JsonIgnoreProperties(ignoreUnknown = true)`.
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
