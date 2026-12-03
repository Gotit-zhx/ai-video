package com.yingdao.aicommerce.shop.infrastructure;

import com.yingdao.aicommerce.product.application.CommerceImageArchive;
import com.yingdao.aicommerce.product.application.CommercePublicationDrafts;
import com.yingdao.aicommerce.product.application.SafeProductImageUrl;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "CAPTURE_TEMPLATE_QA_JDBC", matches = ".+")
class MarketplacePrintImageOwnershipMySqlTest {
    @TempDir Path root;
    private SingleConnectionDataSource connection;
    private JdbcTemplate db;
    private MarketplaceImageDownloader downloader;
    private final String org = UUID.randomUUID().toString();
    private final String capture = UUID.randomUUID().toString();
    private final String result = UUID.randomUUID().toString();
    private final String suffix = "6BC31C12";
    private String patternKey;
    private String key;
    private String url;
    private byte[] pixels;
    private ProductCaptureImage main;

    @BeforeEach void setUp() throws Exception {
        String jdbc = System.getenv("CAPTURE_TEMPLATE_QA_JDBC");
        assertTrue(jdbc.matches("jdbc:mysql://[^/]+/capture_template_qa_[a-f0-9]+\\?.*"),
                "Requires a disposable capture_template_qa schema");
        connection = new SingleConnectionDataSource(jdbc, System.getenv("CAPTURE_TEMPLATE_QA_USER"),
                System.getenv("CAPTURE_TEMPLATE_QA_PASSWORD"), true);
        db = new JdbcTemplate(connection);
        db.execute("CREATE TEMPORARY TABLE commerce_source_copies (organization_id CHAR(36), capture_id CHAR(36))");
        db.execute("CREATE TEMPORARY TABLE commerce_batch_publications (organization_id CHAR(36), capture_id CHAR(36))");
        db.execute("""
                CREATE TEMPORARY TABLE product_sku_pattern_codes (
                    organization_id CHAR(36), pattern_key CHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
                    style_code CHAR(3) CHARACTER SET ascii COLLATE ascii_bin,
                    random_suffix CHAR(8) CHARACTER SET ascii COLLATE ascii_bin)
                """);
        db.execute("""
                CREATE TEMPORARY TABLE product_captures (
                    organization_id CHAR(36), id CHAR(36), data_module VARCHAR(24), idempotency_key VARCHAR(128),
                    request_fingerprint CHAR(64), raw_data JSON)
                """);
        db.execute("""
                CREATE TEMPORARY TABLE product_capture_images (
                    organization_id CHAR(36), capture_id CHAR(36), id CHAR(36), original_url TEXT, processed_url TEXT,
                    role_name VARCHAR(40), status VARCHAR(32), sort_order INT, source_json JSON)
                """);
        db.execute("""
                CREATE TEMPORARY TABLE product_capture_skus (
                    organization_id CHAR(36), capture_id CHAR(36), image_source VARCHAR(40), image_url TEXT)
                """);
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB), "png", bytes);
        pixels = bytes.toByteArray();
        var archive = new CommerceImageArchive(root.toString());
        key = archive.store(org, pixels).storageKey();
        var digest = MessageDigest.getInstance("SHA-256");
        String contentHash = HexFormat.of().formatHex(digest.digest(pixels));
        patternKey = HexFormat.of().formatHex(digest.digest(
                ("print-composition\n" + result + "\n" + contentHash).getBytes(StandardCharsets.UTF_8)));
        url = CommercePublicationDrafts.PREFIX + key;
        main = image(org, capture, url);
        downloader = new MarketplaceImageDownloader(new SafeProductImageUrl());
        ReflectionTestUtils.setField(downloader, "commerceDb", db);
        ReflectionTestUtils.setField(downloader, "commerceArchive", archive);
    }

    private ProductCaptureImage image(String organization, String captureId, String imageUrl) {
        var image = new ProductCaptureImage(organization, captureId, imageUrl + "?original", "MAIN", "T-shirt",
                0, "image/png", "{\"commerceStorageKey\":\"" + key + "\"}");
        image.processed(imageUrl);
        return image;
    }

    private void savePrintComposition() {
        String hash = "1".repeat(64);
        db.update("""
                INSERT INTO product_captures VALUES (?,?, 'CAPTURE',?,?, JSON_OBJECT(
                    'printProductionTemplateId', ?, 'printCaptureId', ?, 'printResultId', ?, 'printSkuSuffix', ?))
                """, org, capture, "print-production-" + hash, hash,
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), result, suffix);
        db.update("INSERT INTO product_capture_images VALUES (?,?,?,?,?, 'MAIN','PROCESSED',0,?)", org,
                capture, main.getId(), main.getOriginalUrl(), main.getProcessedUrl(), main.getSourceJson());
        db.update("INSERT INTO product_sku_pattern_codes VALUES (?,?,'A12',?)", org, patternKey, suffix);
    }

    @AfterEach void close() throws Exception {
        if (downloader != null) downloader.close();
        if (connection != null) connection.destroy();
    }

    @Test void readsOnlyTheSavedMainImageOfThisPrintDraft() {
        savePrintComposition();
        assertArrayEquals(pixels, downloader.downloadProductImage(url, main).bytes());
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, image(org, capture, url)));
        var otherDraft = image(org, UUID.randomUUID().toString(), url);
        var otherOrg = image(UUID.randomUUID().toString(), capture, url);
        ReflectionTestUtils.setField(otherDraft, "id", main.getId());
        ReflectionTestUtils.setField(otherOrg, "id", main.getId());
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, otherDraft));
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, otherOrg));
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url + "?original", main));
        db.update("UPDATE product_capture_images SET source_json=JSON_OBJECT('commerceStorageKey', 'different')");
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, main));
    }

    @Test void requiresThePatternAllocatedForThisCompositionAndOrganization() {
        savePrintComposition();
        db.update("UPDATE product_sku_pattern_codes SET organization_id=?", UUID.randomUUID().toString());
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, main));
        db.update("UPDATE product_sku_pattern_codes SET organization_id=?, pattern_key=?", org, "e".repeat(64));
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, main));
        db.update("UPDATE product_sku_pattern_codes SET pattern_key=?, random_suffix='00000000'", patternKey);
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, main));
    }

    @Test void earlierArtworkAllocationRequiresThisDraftsGeneratedSkuToPinTheSameImage() throws Exception {
        savePrintComposition();
        String oldPattern = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(("print-artwork\n" + result).getBytes(StandardCharsets.UTF_8)));
        db.update("UPDATE product_sku_pattern_codes SET pattern_key=?", oldPattern);
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, main));
        db.update("INSERT INTO product_capture_skus VALUES (?,?, 'COMMERCE_GENERATED',?)", org, capture,
                main.getOriginalUrl());
        assertArrayEquals(pixels, downloader.downloadProductImage(url, main).bytes());
        db.update("UPDATE product_capture_skus SET capture_id=?", UUID.randomUUID().toString());
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, main));
        db.update("UPDATE product_capture_skus SET capture_id=?, image_url=?", capture, url);
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, main));
        db.update("UPDATE product_capture_skus SET image_url=?, image_source='EXPLICIT'", main.getOriginalUrl());
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, main));
    }

    @Test void generatedLookingImageWithoutThePrintDraftIsRejected() {
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, main));
        savePrintComposition();
        db.update("UPDATE product_captures SET data_module='FISSION'");
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, main));
        db.update("UPDATE product_captures SET data_module='CAPTURE'");
        db.update("UPDATE product_captures SET idempotency_key = 'unrelated'");
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, main));
    }

    @Test void multiStyleRequiresTheExactStyleSlotArchiveAndAllocation() {
        savePrintComposition();
        String first = UUID.randomUUID().toString(), second = UUID.randomUUID().toString();
        // Two styles may have byte-identical images; the persisted slot still identifies the style.
        db.update("""
                UPDATE product_captures SET raw_data=JSON_SET(raw_data,'$.printCompositions',JSON_ARRAY(
                    JSON_OBJECT('style', JSON_OBJECT('id',?), 'storageKey',?, 'skuSuffix',?),
                    JSON_OBJECT('style', JSON_OBJECT('id',?), 'storageKey',?, 'skuSuffix',?)))
                """, first, key, suffix, second, key, suffix);
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, main));
        var image = new ProductCaptureImage(org, capture, url + "?original&variant=" + second,
                "MAIN", "T-shirt", 1, "image/png", null);
        image.processed(url);
        db.update("""
                INSERT INTO product_capture_images VALUES (?,?,?,?,?,'MAIN','PROCESSED',1,
                      JSON_OBJECT('commerceStorageKey',?, 'printVariantId',?))
                """, org, capture, image.getId(), image.getOriginalUrl(), url, key, second);
        assertArrayEquals(pixels, downloader.downloadProductImage(url, image).bytes());
        db.update("UPDATE product_capture_images SET sort_order=0 WHERE id=?", image.getId());
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, image));
        db.update("UPDATE product_capture_images SET sort_order=1 WHERE id=?", image.getId());
        db.update("UPDATE product_captures SET raw_data=JSON_SET(raw_data,'$.printCompositions[1].skuSuffix','00000000')");
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, image));
        db.update("UPDATE product_captures SET raw_data=JSON_SET(raw_data,'$.printCompositions[1].skuSuffix',?,'$.printCompositions[1].storageKey','wrong')", suffix);
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, image));
    }

    @Test void legacyCommerceCopyAndPublicationKeepTheirArchivedImages() {
        db.update("INSERT INTO commerce_source_copies VALUES (?,?)", org, capture);
        assertArrayEquals(pixels, downloader.downloadProductImage(url, main).bytes());
        db.update("DELETE FROM commerce_source_copies");
        db.update("INSERT INTO commerce_batch_publications VALUES (?,?)", org, capture);
        assertArrayEquals(pixels, downloader.downloadProductImage(url, main).bytes());
        db.update("UPDATE commerce_batch_publications SET capture_id='other-draft'");
        assertThrows(MarketplaceApiException.class, () -> downloader.downloadProductImage(url, main));
    }
}
