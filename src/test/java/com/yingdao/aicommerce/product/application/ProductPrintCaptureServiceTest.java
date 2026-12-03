package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.auth.PlatformPrincipal;
import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import com.yingdao.aicommerce.shop.infrastructure.MarketplaceImageDownloader;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.matches;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ProductPrintCaptureServiceTest {
    private final PlatformPrincipal editor = principal("product:edit");
    private final ProductCaptureService captures = mock(ProductCaptureService.class);
    private final CommerceCaptureSourceArchiveService sourceArchives = mock(CommerceCaptureSourceArchiveService.class);
    private final CommerceImageArchive archive = mock(CommerceImageArchive.class);
    private final MarketplaceImageDownloader downloader = mock(MarketplaceImageDownloader.class);
    private final CommerceSampleService samples = mock(CommerceSampleService.class);
    private final ProductMainImageStyleVision vision = mock(ProductMainImageStyleVision.class);
    private final ProductPrintCaptureService service = new ProductPrintCaptureService(
            captures, new SafeProductImageUrl(), sourceArchives, archive, downloader, samples, vision);

    @Test
    void lookupExposesOnlyUsableOriginalsAndSkipsSizeCharts() {
        var capture = new ProductCapture("org-a", "u", "key", "hash", "SHOPEE",
                "https://shopee.ph/product/105/209", "105", "209", "印花 T 恤", null, null, null,
                null, null, null, "{}", "{}");
        var original = image(capture, "https://images.example.com/t-shirt.jpg", "MAIN");
        var sizeChart = image(capture, "https://images.example.com/chart.jpg", "SIZE_CHART");
        var legacyUnsafe = image(capture, "https://127.0.0.1/image.jpg", "DETAIL");
        when(captures.findPrintSource(capture.getSourceUrl(), editor))
                .thenReturn(new ProductCaptureService.PrintSource(capture, List.of(original, sizeChart, legacyUnsafe)));

        var result = service.lookup(capture.getSourceUrl(), editor);
        assertEquals(capture.getId(), result.captureId());
        assertEquals("印花 T 恤", result.title());
        assertEquals(List.of(new ProductPrintCaptureService.Image(original.getId(), original.getOriginalUrl())),
                result.images());
        verifyNoInteractions(sourceArchives, archive, downloader, samples);
    }

    @Test
    void historyRequiresAccessToTheV2RecordAndReturnsOnlyThatRecordsResults() {
        var capture = new ProductCapture("org-a", "u", "key", "hash", "SHOPEE",
                "https://shopee.ph/product/105/209", "105", "209", "印花 T 恤", null, null, null,
                null, null, null, "{}", "{}");
        var result = new CommerceSampleService.CaptureResult("image", "print", "READY", "/image", null, false);
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(BusinessException.class,
                () -> service.results(capture.getId(), principal("product:view"))).getStatus());
        when(captures.getPrintSource("missing", editor))
                .thenThrow(new BusinessException(HttpStatus.NOT_FOUND, "找不到采集记录"));
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(BusinessException.class,
                () -> service.results("missing", editor)).getStatus());
        verifyNoInteractions(samples);

        when(captures.getPrintSource(capture.getId(), editor))
                .thenReturn(new ProductCaptureService.PrintSource(capture, List.of()));
        when(samples.captureResults(capture.getId(), editor)).thenReturn(List.of(result));
        assertEquals(List.of(result), service.results(capture.getId(), editor));
        verifyNoInteractions(sourceArchives, archive, downloader);
    }

    @Test
    void removalOmitsTheSourceFromFutureExtractionWhileKeepingExistingResults() {
        var capture = new ProductCapture("org-a", "u", "key", "hash", "SHOPEE",
                "https://shopee.ph/product/105/209", "105", "209", "印花 T 恤", null, null, null,
                null, null, null, "{}", "{}");
        var removed = image(capture, "https://images.example.com/removed.jpg", "MAIN");
        var remaining = image(capture, "https://images.example.com/remaining.jpg", "SKU");
        var source = new ProductCaptureService.PrintSource(capture, List.of(removed, remaining));
        var result = new CommerceSampleService.CaptureResult(removed.getId(), "print", "READY", "/image", null, false);
        when(captures.getPrintSource(capture.getId(), editor)).thenReturn(source);
        when(captures.printSourceImageHidden(removed)).thenReturn(true);

        assertEquals(HttpStatus.FORBIDDEN, assertThrows(BusinessException.class,
                () -> service.removeImage(capture.getId(), removed.getId(), principal("product:view"))).getStatus());
        var updated = service.removeImage(capture.getId(), removed.getId(), editor);
        verify(captures).removePrintSourceImage(capture.getId(), removed.getId(), editor);
        assertEquals(List.of(new ProductPrintCaptureService.Image(remaining.getId(), remaining.getOriginalUrl())),
                updated.images());
        assertEquals(HttpStatus.NOT_FOUND, assertThrows(BusinessException.class,
                () -> service.extract(capture.getId(), removed.getId(), true, "request-id", editor)).getStatus());
        verifyNoInteractions(sourceArchives, archive, downloader, samples);

        when(samples.captureResults(capture.getId(), editor)).thenReturn(List.of(result));
        assertEquals(List.of(result), service.results(capture.getId(), editor));
    }

    @Test
    void extractionNeedsEditPermissionAndExplicitConfirmationBeforeAnyRead() {
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(BusinessException.class,
                () -> service.extract("capture", "image", true, "request-id", principal("product:view"))).getStatus());
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(BusinessException.class,
                () -> service.extract("capture", "image", false, "request-id", editor)).getStatus());
        verifyNoInteractions(captures, sourceArchives, archive, downloader, samples);
    }

    @Test
    void extractionRetryUsesTheSameArchivedSourceAndRefusesChangingImage() {
        var db = mock(JdbcTemplate.class);
        var actual = new CommerceSampleService(db, null, null, archive, downloader, null);
        var existing = Map.<String, Object>of("id", "original-id", "prompt", "来源采集商品 capture-a / image-a",
                "status", "READY", "product", "UPLOADED", "asset_kind", "PRODUCT_IMAGE");
        when(db.queryForList(contains("request_key=?"), eq("org-a"), eq("u"),
                matches("capture-v2-src-[a-f0-9]{64}"))).thenReturn(List.of(existing));
        var started = Map.<String, Object>of("id", "print-id", "parent_id", "original-id", "product", "UPLOADED",
                "variant_index", 0, "status", "SUBMITTING", "asset_kind", "PRINT_EXTRACT", "model_id", "gpt-image-2");
        when(db.queryForList(contains("request_key=?"), eq("org-a"), eq("u"),
                matches("capture-v2-art-[a-f0-9]{64}"))).thenReturn(List.of(started));
        when(db.queryForList(contains("WHERE id=?"), eq("print-id"), eq("org-a"), eq("u")))
                .thenReturn(List.of(started));

        var result = actual.extractCapturePrint("request-id", "capture-a", "image-a",
                () -> fail("Retry must reuse the archived product image"), editor);
        assertEquals("print-id", result.id());
        assertEquals("gpt-image-2", result.model());
        assertEquals(HttpStatus.CONFLICT, assertThrows(BusinessException.class,
                () -> actual.extractCapturePrint("request-id", "capture-a", "another-image",
                        () -> fail("The same key is bound to the original image"), editor)).getStatus());
        verifyNoInteractions(archive, downloader);
    }

    @Test
    void recognizesBothPrintsFromTheSelectedPhotoOnly() {
        var capture = new ProductCapture("org-a", "u", "key", "hash", "SHOPEE",
                "https://shopee.ph/product/105/209", "105", "209", "T恤", null, null, null, null, null, null, "{}", "{}");
        var photo = image(capture, "https://images.example.com/front-back.jpg", "MAIN");
        var source = new ProductCaptureService.PrintSource(capture, List.of(photo));
        var ref = new CommerceDesignImageGateway.Reference("image/jpeg", "AA==");
        when(captures.getPrintSource(capture.getId(), editor)).thenReturn(source);
        when(sourceArchives.find(capture.getId(), photo.getId(), capture.getVersion(), editor)).thenReturn("owned");
        when(archive.read("org-a", "owned")).thenReturn(ref);
        when(vision.analyze("org-a", "GARMENT_PRINT_SIDES_V1", List.of(ref), Map.of())).thenReturn(
                Map.of("prints", List.of(Map.of("side","FRONT","description","左胸小花"),Map.of("side","BACK","description","数字28"))),
                Map.of("prints",List.of()), Map.of("prints", List.of(Map.of("side","BAD","description","文字"))));
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(BusinessException.class,
                () -> service.analyzePrintSides(capture.getId(),photo.getId(),false,editor)).getStatus());
        verifyNoInteractions(vision, archive);
        var result = service.analyzePrintSides(capture.getId(),photo.getId(),true,editor);
        assertEquals(List.of("FRONT","BACK"),result.prints().stream().map(ProductPrintCaptureService.VisiblePrint::side).toList());
        assertEquals(List.of(),service.analyzePrintSides(capture.getId(),photo.getId(),true,editor).prints());
        assertEquals(HttpStatus.BAD_GATEWAY,assertThrows(BusinessException.class,
                () -> service.analyzePrintSides(capture.getId(),photo.getId(),true,editor)).getStatus());
        verifyNoInteractions(downloader,samples);
    }

    private static PlatformPrincipal principal(String permission) {
        return new PlatformPrincipal("u", "org-a", "org", "user", "用户", "", true,
                List.of(), List.of(permission));
    }

    private static ProductCaptureImage image(ProductCapture capture, String url, String role) {
        return new ProductCaptureImage(capture.getOrganizationId(), capture.getId(), url, role,
                null, 0, "image/jpeg", "{}");
    }
}
