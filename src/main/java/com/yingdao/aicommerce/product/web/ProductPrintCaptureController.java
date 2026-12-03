package com.yingdao.aicommerce.product.web;

import com.yingdao.aicommerce.auth.PlatformPrincipal;
import com.yingdao.aicommerce.common.api.ApiResponse;
import com.yingdao.aicommerce.product.application.CommerceSampleService;
import com.yingdao.aicommerce.product.application.ProductPrintCaptureService;
import com.yingdao.aicommerce.product.application.ProductPrintProductionService;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/product-print-capture")
public class ProductPrintCaptureController {
    public record LookupRequest(String url) {}
    public record ExtractRequest(String imageId, boolean confirmed, String sourceSide) {}
    public record BananaRetryRequest(boolean confirmed) {}

    private final ProductPrintCaptureService service;

    private final ProductPrintProductionService production;

    public ProductPrintCaptureController(ProductPrintCaptureService service, ProductPrintProductionService production) {
        this.service = service;
        this.production = production;
    }

    @PostMapping("/lookup")
    public ApiResponse<ProductPrintCaptureService.Lookup> lookup(@RequestBody LookupRequest request,
                                                                 @AuthenticationPrincipal PlatformPrincipal user) {
        return ApiResponse.ok(service.lookup(request.url(), user));
    }

    @GetMapping
    public ApiResponse<java.util.List<com.yingdao.aicommerce.product.application.ProductCaptureService.PrintSourceSummary>> recent(
            @AuthenticationPrincipal PlatformPrincipal user) {
        return ApiResponse.ok(service.recent(user));
    }

    @GetMapping("/{captureId}")
    public ApiResponse<ProductPrintCaptureService.Lookup> fromCapture(@PathVariable String captureId,
            @AuthenticationPrincipal PlatformPrincipal user) {
        return ApiResponse.ok(service.fromCapture(captureId, user));
    }

    @PostMapping(path = "/uploads", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<ProductPrintCaptureService.Lookup> upload(@RequestPart("files") java.util.List<MultipartFile> files,
            @AuthenticationPrincipal PlatformPrincipal user) {
        return ApiResponse.created(service.upload(files, user));
    }

    @DeleteMapping("/{captureId}/images/{imageId}")
    public ApiResponse<ProductPrintCaptureService.Lookup> removeImage(@PathVariable String captureId, @PathVariable String imageId,
            @AuthenticationPrincipal PlatformPrincipal user) {
        return ApiResponse.ok(service.removeImage(captureId, imageId, user));
    }

    @GetMapping("/{captureId}/uploaded-images/{imageId}")
    public ResponseEntity<byte[]> uploadedImage(@PathVariable String captureId, @PathVariable String imageId,
            @AuthenticationPrincipal PlatformPrincipal user) {
        var image = service.uploadedImage(captureId, imageId, user);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType(image.mimeType())).cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff").body(java.util.Base64.getDecoder().decode(image.dataBase64()));
    }

    @GetMapping("/{captureId}/results")
    public ApiResponse<java.util.List<CommerceSampleService.CaptureResult>> results(@PathVariable String captureId,
            @AuthenticationPrincipal PlatformPrincipal user) {
        return ApiResponse.ok(service.results(captureId, user));
    }

    @PostMapping("/results/{id}/archive")
    public ApiResponse<CommerceSampleService.View> archiveResult(@PathVariable String id,
            @AuthenticationPrincipal PlatformPrincipal user) {
        return ApiResponse.ok(service.archiveResult(id, user));
    }

    @GetMapping("/results/{id}/image")
    public ResponseEntity<byte[]> resultImage(@PathVariable String id, @AuthenticationPrincipal PlatformPrincipal user) {
        var image = service.resultImage(id, user);
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff").body(java.util.Base64.getDecoder().decode(image.dataBase64()));
    }

    @PostMapping("/results/{id}/banana")
    public ApiResponse<CommerceSampleService.View> retryWithBanana(@PathVariable String id,
            @RequestBody BananaRetryRequest request, @AuthenticationPrincipal PlatformPrincipal user) {
        return ApiResponse.ok(service.retryWithBanana(id, request.confirmed(), user));
    }

    @PostMapping(path = "/{captureId}/production", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiResponse<ProductPrintProductionService.Draft> prepareProduction(
            @PathVariable String captureId, @RequestPart("settings") ProductPrintProductionService.Settings settings,
            @RequestPart("image") java.util.List<MultipartFile> images,
            @RequestPart(value = "backImage", required = false) java.util.List<MultipartFile> backImages,
            @AuthenticationPrincipal PlatformPrincipal user) {
        return ApiResponse.ok(production.prepare(captureId, settings, images, backImages, user));
    }

    @PostMapping("/{captureId}/analyze-print-sides")
    public ApiResponse<ProductPrintCaptureService.PrintSides> analyzePrintSides(@PathVariable String captureId,
            @RequestBody ExtractRequest request, @AuthenticationPrincipal PlatformPrincipal user) {
        return ApiResponse.ok(service.analyzePrintSides(captureId, request.imageId(), request.confirmed(), user));
    }

    @PostMapping("/{captureId}/extract")
    public ApiResponse<CommerceSampleService.View> extract(@PathVariable String captureId,
                                                            @RequestBody ExtractRequest request,
                                                            @RequestHeader("Idempotency-Key") String key,
                                                            @AuthenticationPrincipal PlatformPrincipal user) {
        return ApiResponse.ok(service.extract(captureId, request.imageId(), request.confirmed(), key, request.sourceSide(), user));
    }
}
