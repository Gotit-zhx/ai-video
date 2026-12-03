package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "CAPTURE_TEMPLATE_QA_JDBC",
        matches = "jdbc:mysql://127\\.0\\.0\\.1:\\d+/capture_template_qa_[a-f0-9]+\\?.*")
class ProductPrintFaceArtworkMySqlTest {
    @TempDir Path directory;

    @Test void onlyPrintsFromTheFrozenSourceAndTenantCanBeUsedByTheWorker() throws Exception {
        var connection = new SingleConnectionDataSource(System.getenv("CAPTURE_TEMPLATE_QA_JDBC"),
                System.getenv("CAPTURE_TEMPLATE_QA_USER"), System.getenv("CAPTURE_TEMPLATE_QA_PASSWORD"), true);
        var db = new JdbcTemplate(connection);
        var json = new ObjectMapper();
        var archive = new CommerceImageArchive(directory.toString());
        var service = new CommerceSampleService(db, null, null, archive, null, json);
        boolean created = false;
        try {
            int existing = db.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='commerce_sample_previews'", Integer.class);
            if (existing == 0) {
                // MySQL cannot self-join a temporary table. Use a regular table in the disposable test schema.
                db.execute("""
                    CREATE TABLE commerce_sample_previews (id VARCHAR(36) PRIMARY KEY, organization_id VARCHAR(36),
                        created_by VARCHAR(36), request_key VARCHAR(80), parent_id VARCHAR(36), asset_kind VARCHAR(32),
                        prompt TEXT, status VARCHAR(32), storage_key VARCHAR(160), result_json MEDIUMTEXT,
                        product VARCHAR(24), variant_index INT, model_id VARCHAR(160), created_at TIMESTAMP(6), updated_at TIMESTAMP(6))
                    """);
                created = true;
            }
            db.execute("START TRANSACTION");
            String org = UUID.randomUUID().toString(), owner = UUID.randomUUID().toString();
            String capture = UUID.randomUUID().toString(), different = UUID.randomUUID().toString();
            String source = sample(db, org, owner, null, "PRODUCT_IMAGE", "来源采集商品 " + capture + " / 正面");
            String otherSource = sample(db, org, owner, null, "PRODUCT_IMAGE", "来源采集商品 " + different + " / 背面");
            String result = sample(db, org, owner, source, "PRINT_EXTRACT", "");
            assertEquals("key-" + result, service.captureArtworkKey(org, capture, result));
            assertThrows(BusinessException.class, () -> service.captureArtworkKey(UUID.randomUUID().toString(), capture, result));
            assertThrows(BusinessException.class, () -> service.captureArtworkKey(org, different, result));
            String wrongCapture = sample(db, org, owner, otherSource, "PRINT_EXTRACT", "");
            String wrongOwner = sample(db, org, UUID.randomUUID().toString(), source, "PRINT_EXTRACT", "");
            String otherKind = sample(db, org, owner, source, "PRODUCT_IMAGE", "");
            for (String invalid : new String[]{wrongCapture, wrongOwner, otherKind, UUID.randomUUID().toString()})
                assertThrows(BusinessException.class, () -> service.captureArtworkKey(org, capture, invalid));
            var image = new BufferedImage(100, 100, BufferedImage.TYPE_INT_ARGB);
            var paint = image.createGraphics();
            paint.setColor(Color.WHITE);
            paint.fillRect(25, 25, 50, 50);
            paint.dispose();
            var png = new ByteArrayOutputStream();
            ImageIO.write(image, "png", png);
            var bytes = png.toByteArray();
            String inline = Base64.getEncoder().encodeToString(bytes);
            db.update("UPDATE commerce_sample_previews SET status='RESULT_RECEIVED',storage_key=NULL,result_json=? WHERE id=?",
                    json.writeValueAsString(Map.of("artifact",Map.of("dataBase64", inline))),result);
            String key = service.captureArtworkKey(org, capture, result);
            assertArrayEquals(bytes, Base64.getDecoder().decode(archive.read(org, key).dataBase64()));
            db.update("UPDATE commerce_sample_previews SET status='FAILED' WHERE id=?",result);
            assertThrows(BusinessException.class, () -> service.captureArtworkKey(org, capture, result));
        } finally {
            try {
                db.execute("ROLLBACK");
                if (created) db.execute("DROP TABLE commerce_sample_previews");
            } finally {
                connection.destroy();
            }
        }
    }

    private static String sample(JdbcTemplate db, String org, String owner, String parent, String kind, String prompt) {
        String id = UUID.randomUUID().toString();
        String key = ("PRINT_EXTRACT".equals(kind) ? "capture-v2-art-" : "capture-v2-src-") + id;
        db.update("""
                INSERT INTO commerce_sample_previews (id,organization_id,created_by,request_key,parent_id,
                    asset_kind,prompt,status,storage_key,product,variant_index,model_id,created_at,updated_at)
                    VALUES (?,?,?,?,?,?,?,'READY',?,'UPLOADED',0,'model',NOW(6),NOW(6))
                """, id, org, owner, key, parent, kind, prompt, "key-" + id);
        return id;
    }
}
