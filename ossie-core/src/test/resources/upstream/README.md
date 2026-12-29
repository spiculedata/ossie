# Vendored Apache Ossie fixtures

Copied verbatim from [apache/ossie](https://github.com/apache/ossie) at commit
`ea92bb72733e9adf9ec3b1be3b213986422ad3df` (2026-12-28). Licensed under the
Apache License, Version 2.0 (see `LICENSE` in this directory and the
repository's `NOTICE`). The files keep their ASF licence headers where the
format allows one (JSON has none).

| Here | Upstream path |
| --- | --- |
| `core-spec/ossie-schema.json` | `core-spec/ossie-schema.json` |
| `examples/*` | `examples/` — the semantic model documents only (ontology and mapping documents are not vendored) |
| `compliance/portability/m*/*.ossie.yaml` | `compliance/portability/m*/` — the fixture models only (the Python grader is not vendored) |
| `ontology/flights.yaml` | `examples/flights.yaml` — an ontology document whose semantic model sits inside `ontology_mappings` (used by `ShapeDetectionTest`, not by `UpstreamFixturesTest`) |

To refresh: copy the same paths from a newer upstream commit, update the
commit above, and re-run `mvn test`; `UpstreamFixturesTest` reports the
per-category counts.
