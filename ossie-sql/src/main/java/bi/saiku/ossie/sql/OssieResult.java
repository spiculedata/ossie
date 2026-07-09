/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import java.util.List;
import java.util.Map;

/**
 * Result of executing an {@link OssieQuery} through {@link OssieEngine#execute(OssieQuery)}.
 *
 * <p>Records-shaped by default. Each {@code Map<String, Object>} in {@link #getRecords()} is one
 * row; keys are the same aliases produced in the emitted SQL ({@code "<dataset>.<field>"} for
 * dimensions, the metric name for aggregates).
 *
 * <p>{@link #getGeneratedSql()} exposes the SQL string the engine compiled — useful for auditing
 * what actually hit the warehouse, or for pointing an external tool (BI query editor, LLM code
 * path) at the same generated query.
 */
public final class OssieResult {

    private final String generatedSql;
    private final List<Column> columns;
    private final List<Map<String, Object>> records;
    private final long runtimeMs;

    public OssieResult(String generatedSql, List<Column> columns, List<Map<String, Object>> records, long runtimeMs) {
        this.generatedSql = generatedSql;
        this.columns = List.copyOf(columns);
        this.records = List.copyOf(records);
        this.runtimeMs = runtimeMs;
    }

    public String getGeneratedSql() {
        return generatedSql;
    }

    public List<Column> getColumns() {
        return columns;
    }

    public List<Map<String, Object>> getRecords() {
        return records;
    }

    public long getRuntimeMs() {
        return runtimeMs;
    }

    public int getRowCount() {
        return records.size();
    }

    /**
     * Column descriptor. {@code type} is one of "dimension" (a shelved field) or "metric" (an
     * aggregated column). {@code sqlType} is the JDBC type name reported by the warehouse.
     */
    public static final class Column {
        private final String key;
        private final String type;
        private final String sqlType;

        public Column(String key, String type, String sqlType) {
            this.key = key;
            this.type = type;
            this.sqlType = sqlType;
        }

        public String getKey() {
            return key;
        }

        public String getType() {
            return type;
        }

        public String getSqlType() {
            return sqlType;
        }
    }
}
