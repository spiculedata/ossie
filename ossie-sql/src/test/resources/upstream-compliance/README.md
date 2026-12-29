# Vendored Apache Ossie compliance fixtures

Copied unchanged from [apache/ossie](https://github.com/apache/ossie) at commit
`ea92bb72733e9adf9ec3b1be3b213986422ad3df`, licensed under the Apache License,
Version 2.0 (each file keeps its ASF licence header). See the repository NOTICE.

| Here | Upstream path |
| --- | --- |
| `expressions/valid.txt` | `compliance/expressions/valid.txt` |
| `expressions/invalid.txt` | `compliance/expressions/invalid.txt` |
| `query/scott/scott.sql` | `compliance/query/scott/scott.sql` |

Files written here, not upstream:

- `expressions/expected-failures-valid.txt` and `expressions/expected-failures-invalid.txt`
  pin, with a reason each, the lines where our parse-level pipeline disagrees with upstream
  (`ExpressionComplianceTest`).

`OssieSql2026H2QueryTest` re-states, as JUnit assertions over `scott.sql` on H2, the
expected results of these upstream cases (same commit): `compliance/query/greatest_least_null.ost`,
`integer_true_division.ost`, `numeric_semantics.ost` (queries 1–3), `decimal_division.ost`,
`round_fallback.ost`, `dayofweek_iso.ost` (query 1) and the `DATEDIFF` queries of
`date_time_construction.ost`.

To refresh: copy the files again from a newer upstream commit, update the SHA above and in
the test class comments, and re-pin the expected-failure files.
