package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.auth.PlatformPrincipal;
import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "CAPTURE_TEMPLATE_QA_JDBC", matches = ".+")
class ProductMainImageTemplateImageRemovalMySqlTest {
    private SingleConnectionDataSource connection;
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private final ObjectMapper json = new ObjectMapper();
    private final CommerceImageArchive archive = mock(CommerceImageArchive.class);
    private final ProductMainImageStyleVision vision = mock(ProductMainImageStyleVision.class);
    private final List<Runnable> queue = new ArrayList<>();
    private final PlatformPrincipal editor = ProductCaptureTemplateServiceTest.user("org", "product:edit");
    private ProductMainImageTemplateService service;

    @BeforeEach void setUp() {
        String jdbc = System.getenv("CAPTURE_TEMPLATE_QA_JDBC");
        assertTrue(jdbc.matches("jdbc:mysql://[^/]+/capture_template_qa_[a-f0-9]+\\?.*"));
        connection = new SingleConnectionDataSource(jdbc, System.getenv("CAPTURE_TEMPLATE_QA_USER"),
                System.getenv("CAPTURE_TEMPLATE_QA_PASSWORD"), true);
        db = new JdbcTemplate(connection);
        tx = new TransactionTemplate(new DataSourceTransactionManager(connection));
        db.execute("""
                CREATE TEMPORARY TABLE product_main_image_templates (
                    id CHAR(36) PRIMARY KEY, organization_id CHAR(36), name VARCHAR(120), archived BOOLEAN DEFAULT FALSE,
                    capture_template_id CHAR(36), active_capture_template_id CHAR(36) GENERATED ALWAYS AS
                    (CASE WHEN archived=FALSE THEN capture_template_id ELSE NULL END) STORED, created_at DATETIME(6))
                """);
        db.execute("""
                CREATE TEMPORARY TABLE product_main_image_template_images (
                    id CHAR(36) PRIMARY KEY, template_id CHAR(36), organization_id CHAR(36), sort_order INT, storage_key VARCHAR(160),
                    width INT, height INT, status VARCHAR(24), analysis_json JSON, error_message VARCHAR(1000), updated_at DATETIME(6))
                """);
        db.update("INSERT INTO product_main_image_templates(id,organization_id,name,capture_template_id,created_at) VALUES('t','org','A12','style',NOW(6))");
        service = new ProductMainImageTemplateService(db, archive, vision, json, queue::add);
    }

    @AfterEach void close() {
        if (connection != null) connection.destroy();
    }

    private void add(int index, String status) {
        db.update("INSERT INTO product_main_image_template_images VALUES(?, 't','org',?,?,1024,1024,?,?,NULL,NOW(6))",
                "image-" + index, index, "key-" + index, status, json.writeValueAsString(ProductMainImageStylePolicyTest.analysis()));
    }

    private ProductMainImageTemplateService.View remove(int index, boolean archiveLast) {
        return tx.execute(status -> service.deleteImage("t", "image-" + index, editor, "style", archiveLast));
    }

    private ProductPrintImagePlan plan() {
        var capture = mock(ProductCapture.class);
        when(capture.getRawData()).thenReturn("{}");
        var detail = new ProductCaptureService.CaptureDetail(capture, List.of(), List.of(), List.of(), Map.of(), Map.of());
        return ProductPrintImagePlan.create(detail, service.currentForCapture("style", "org"), null, "", json);
    }

    @Test void removalOfThirdReferencePersistsAndOnlyFuturePlansContainFivePosters() {
        for (int i = 0; i < 6; i++) add(i, "READY");
        var savedPlan = plan();
        var result = remove(2, false);
        assertEquals("READY", result.status());
        assertEquals(5, result.imageCount());
        assertEquals(List.of(0, 1, 2, 3, 4), result.images().stream().map(ProductMainImageTemplateService.ImageView::index).toList());
        assertEquals(result, service.get("t", editor, "style"));
        assertEquals(result, remove(2, false));
        assertEquals(List.of("key-0","key-1","key-3","key-4","key-5"),
                plan().slots().stream().map(ProductPrintImagePlan.Slot::referenceKey).toList());
        assertEquals(List.of("key-0","key-1","key-2","key-3","key-4","key-5"),
                savedPlan.slots().stream().map(ProductPrintImagePlan.Slot::referenceKey).toList());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(BusinessException.class,
                () -> service.image("t", "image-2", editor, "style")).getStatus());
        verifyNoInteractions(archive, vision);
    }

    @Test void queuedReferenceCannotRestartAndFinalRemovalNeedsExplicitArchiveConsent() {
        add(0, "READY");
        add(1, "PENDING");
        service.poll();
        assertEquals(1, queue.size());
        assertEquals("READY", remove(1, false).status());
        queue.getFirst().run();
        assertEquals(HttpStatus.CONFLICT, assertThrows(BusinessException.class, () -> remove(0, false)).getStatus());
        assertEquals(1, service.get("t", editor, "style").imageCount());
        var archived = remove(0, true);
        assertEquals("ARCHIVED", archived.status());
        assertEquals(0, archived.imageCount());
        assertEquals(archived, remove(0, true));
        assertTrue(service.currentForCapture("style", "org").isEmpty());
        assertTrue(service.list(editor, "style").isEmpty());
        verifyNoInteractions(archive, vision);
    }

    @Test void itemCannotBeRemovedThroughAnotherOrganizationTemplateOrImageId() {
        add(0, "READY");
        var other = ProductCaptureTemplateServiceTest.user("other", "product:edit");
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(BusinessException.class, () ->
                service.deleteImage("t", "image-0", other, "style", true)).getStatus());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(BusinessException.class, () ->
                service.deleteImage("t", "image-0", editor, "", true)).getStatus());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(BusinessException.class, () ->
                service.deleteImage("t", "other-image", editor, "style", true)).getStatus());
        assertEquals(1, service.get("t", editor, "style").imageCount());
    }
}
