/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package bi.saiku.ossie.sql;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import bi.saiku.ossie.OssieVersions;
import bi.saiku.ossie.model.Dataset;
import bi.saiku.ossie.model.Expression;
import bi.saiku.ossie.model.Field;
import bi.saiku.ossie.model.Metric;
import bi.saiku.ossie.model.OssieDocument;
import bi.saiku.ossie.model.SemanticModel;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A document handed to {@link OssieEngine.Builder#semanticModel(OssieDocument)} meets the same
 * rules as one the reader reads: a document built in code does not skip them.
 */
class DocumentBuiltInCodeTest {

    private static Field field(String name) {
        Field f = new Field();
        f.setName(name);
        f.setExpression(Expression.portable(name));
        return f;
    }

    private static Metric metric(String name, String sql) {
        Metric m = new Metric();
        m.setName(name);
        m.setExpression(Expression.portable(sql));
        return m;
    }

    private static OssieDocument document(String version, List<Field> fields, List<Metric> metrics) {
        Dataset orders = new Dataset();
        orders.setName("orders");
        orders.setSource("orders");
        orders.setPrimaryKey(List.of("id"));
        orders.setFields(fields);
        orders.setMetrics(metrics);
        SemanticModel model = new SemanticModel();
        model.setName("M");
        model.setDatasets(List.of(orders));
        OssieDocument doc = new OssieDocument();
        doc.setVersion(version);
        doc.setModel(model);
        return doc;
    }

    private static OssieEngine build(OssieDocument doc) {
        return OssieEngine.builder()
                .semanticModel(doc)
                .jdbcUrl("jdbc:h2:mem:built-in-code")
                .build();
    }

    @Test
    void aCurrentDocumentBuiltInCodeIsChecked() {
        OssieDocument doc = document(
                OssieVersions.CURRENT, List.of(field("id"), field("total")), List.of(metric("total", "SUM(total)")));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> build(doc));
        assertTrue(
                e.getMessage().contains("field 'total'") && e.getMessage().contains("one namespace"), e.getMessage());
    }

    @Test
    void aValidDocumentBuiltInCodeIsAccepted() {
        OssieDocument doc = document(
                OssieVersions.CURRENT, List.of(field("id"), field("price")), List.of(metric("total", "SUM(price)")));
        try (OssieEngine engine = build(doc)) {
            assertNotNull(engine.compile(OssieQuery.builder()
                    .factDataset("orders")
                    .values("orders.total")
                    .build()));
        }
    }

    @Test
    void aLegacyDocumentBuiltInCodeIsAcceptedWithAWarning() {
        OssieDocument doc = document(
                OssieVersions.V0_1_0, List.of(field("id"), field("total")), List.of(metric("total", "SUM(total)")));
        try (OssieEngine engine = build(doc)) {
            assertNotNull(engine);
        }
    }

    private static OssieDocument twoDatasetsDifferingInCase(String version) {
        OssieDocument doc = document(version, List.of(field("id")), List.of());
        Dataset upper = new Dataset();
        upper.setName("ORDERS");
        upper.setSource("orders_upper");
        upper.setFields(List.of(field("id")));
        doc.getModel().setDatasets(List.of(doc.getModel().getDatasets().get(0), upper));
        return doc;
    }

    @Test
    void legacyDatasetNamesDifferingInCaseStillBuildWhenBuiltInCode() {
        try (OssieEngine engine = build(twoDatasetsDifferingInCase(OssieVersions.V0_1_0))) {
            assertNotNull(engine);
        }
    }

    @Test
    void currentDatasetNamesDifferingInCaseAreRejectedWhenBuiltInCode() {
        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class, () -> build(twoDatasetsDifferingInCase(OssieVersions.CURRENT)));
        assertTrue(e.getMessage().contains("'ORDERS'"), e.getMessage());
    }
}
