package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.auth.PlatformPrincipal;
import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import com.yingdao.aicommerce.shop.infrastructure.MarketplaceApiException;
import com.yingdao.aicommerce.shop.infrastructure.MarketplaceImageDownloader;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

@Service
public class ProductPrintCaptureService {
    public record Image(String id, String url) {}
    public record Lookup(String captureId, String sourceUrl, String title, List<Image> images) {}

    private final ProductCaptureService captures;
    private final SafeProductImageUrl imageUrls;
    private final CommerceCaptureSourceArchiveService sourceArchives;
    private final CommerceImageArchive archive;
    private final MarketplaceImageDownloader downloader;
    private final CommerceSampleService samples;
    private final ProductMainImageStyleVision vision;

    public ProductPrintCaptureService(ProductCaptureService captures, SafeProductImageUrl imageUrls,
                                      CommerceCaptureSourceArchiveService sourceArchives, CommerceImageArchive archive,
                                      MarketplaceImageDownloader downloader, CommerceSampleService samples, ProductMainImageStyleVision vision) {
        this.captures = captures;
        this.imageUrls = imageUrls;
        this.sourceArchives = sourceArchives;
        this.archive = archive;
        this.downloader = downloader;
        this.samples = samples;
        this.vision = vision;
    }

    public Lookup lookup(String url, PlatformPrincipal user) {
        requireEdit(user);
        return lookupView(captures.findPrintSource(url, user));
    }

    public List<ProductCaptureService.PrintSourceSummary> recent(PlatformPrincipal user) {
        requireEdit(user);
        return captures.recentPrintSources(user);
    }

    public Lookup fromCapture(String id, PlatformPrincipal user) {
        requireEdit(user);
        return lookupView(captures.getPrintSource(id, user));
    }

    public Lookup removeImage(String captureId, String imageId, PlatformPrincipal user) {
        requireEdit(user);
        captures.removePrintSourceImage(captureId, imageId, user);
        return fromCapture(captureId, user);
    }

    private Lookup lookupView(ProductCaptureService.PrintSource source) {
        var images = source.images().stream().map(image -> displayImage(source, image)).filter(Objects::nonNull).toList();
        return new Lookup(source.capture().getId(), source.capture().getSourceUrl(), source.capture().getTitle(), images);
    }

    public Lookup upload(List<MultipartFile> files, PlatformPrincipal user) {
        requireEdit(user);
        if (files == null || files.isEmpty() || files.size() > 10)
            throw new BusinessException(HttpStatus.BAD_REQUEST, "请选择 1 至 10 张图片");
        var images = new LinkedHashMap<String, CommerceImageArchive.Archived>();
        try {
            for (var file : files) {
                if (file.getSize() > ProductCaptureTemplateService.MAX_IMAGE_BYTES)
                    throw new BusinessException(HttpStatus.BAD_REQUEST, "每张图片最大 8 MB");
                byte[] bytes = file.getBytes();
                ProductCaptureTemplateService.dimensions(bytes);
                String hash = CommerceImageArchive.sha(bytes);
                images.computeIfAbsent(hash, ignored -> archive.store(user.organizationId(), bytes));
            }
        } catch (IOException invalid) {
            throw new BusinessException(HttpStatus.BAD_REQUEST, "图片读取失败，请重新选择");
        }
        return fromCapture(captures.importUploadedPrintSource(List.copyOf(images.values()), user), user);
    }

    public CommerceDesignImageGateway.Reference uploadedImage(String captureId, String imageId, PlatformPrincipal user) {
        requireEdit(user);
        var source = captures.getPrintSource(captureId, user);
        var image = source.images().stream().filter(candidate -> candidate.getId().equals(imageId)).findFirst();
        if (!uploaded(source) || image.isEmpty() || !image.get().getOriginalUrl().startsWith(CommercePublicationDrafts.PREFIX))
            throw new BusinessException(HttpStatus.NOT_FOUND, "找不到上传图片");
        return archive.read(user.organizationId(), image.get().getOriginalUrl().substring(CommercePublicationDrafts.PREFIX.length()));
    }

    public record VisiblePrint(String side, String description) {}
    public record PrintSides(String imageId, List<VisiblePrint> prints) {}

    public PrintSides analyzePrintSides(String captureId, String imageId, boolean confirmed, PlatformPrincipal user) {
        requireEdit(user);
        if (!confirmed) throw new BusinessException(HttpStatus.BAD_REQUEST, "请确认本次印花面向识别");
        var source = captures.getPrintSource(captureId, user);
        var image = requireImage(source, imageId);
        var result = vision.analyze(user.organizationId(), "GARMENT_PRINT_SIDES_V1",
                List.of(readSource(source, image, user)), java.util.Map.of());
        if (!(result.get("prints") instanceof List<?> entries))
            throw new BusinessException(HttpStatus.BAD_GATEWAY, "印花面向识别结果不完整，请重试");
        var prints = new java.util.ArrayList<VisiblePrint>();
        var sides = new java.util.HashSet<String>();
        for (Object entry : entries) {
            if (!(entry instanceof java.util.Map<?, ?> print) || !(print.get("side") instanceof String side)
                    || !List.of("FRONT", "BACK", "UNKNOWN").contains(side) || !sides.add(side)
                    || !(print.get("description") instanceof String description) || description.isBlank() || description.length() > 300)
                throw new BusinessException(HttpStatus.BAD_GATEWAY, "印花面向识别结果无效，请重试");
            prints.add(new VisiblePrint(side, description));
        }
        return new PrintSides(image.id(), List.copyOf(prints));
    }

    public CommerceSampleService.View extract(String captureId, String imageId, boolean confirmed, String key,
                                               PlatformPrincipal user) {
        return extract(captureId, imageId, confirmed, key, null, user);
    }

    public CommerceSampleService.View extract(String captureId, String imageId, boolean confirmed, String key,
                                               String sourceSide, PlatformPrincipal user) {
        requireEdit(user);
        if (!confirmed) throw new BusinessException(HttpStatus.BAD_REQUEST, "请确认本次印花提取会调用图片模型");
        var source = captures.getPrintSource(captureId, user);
        var image = requireImage(source, imageId);
        return samples.extractCapturePrint(key, captureId, image.id(), sourceSide,
                () -> Base64.getDecoder().decode(readSource(source, image, user).dataBase64()), user);
    }

    private Image requireImage(ProductCaptureService.PrintSource source, String imageId) {
        return source.images().stream().filter(candidate -> candidate.getId().equals(imageId))
                .map(candidate -> displayImage(source, candidate)).filter(Objects::nonNull).findFirst()
                .orElseThrow(() -> new BusinessException(HttpStatus.NOT_FOUND, "找不到所选商品图片"));
    }

    private CommerceDesignImageGateway.Reference readSource(ProductCaptureService.PrintSource source, Image image,
                                                              PlatformPrincipal user) {
        String captureId = source.capture().getId();
        if (uploaded(source)) return uploadedImage(captureId, image.id(), user);
        String archived = sourceArchives.find(captureId, image.id(), source.capture().getVersion(), user);
        if (archived != null) return archive.read(user.organizationId(), archived);
        try {
            var binary = downloader.download(image.url());
            return new CommerceDesignImageGateway.Reference(binary.contentType(), Base64.getEncoder().encodeToString(binary.bytes()));
        } catch (MarketplaceApiException unavailable) {
            throw new BusinessException(HttpStatus.BAD_GATEWAY, "商品原图读取失败，请更换商品图片后重试");
        }
    }

    public List<CommerceSampleService.CaptureResult> results(String captureId, PlatformPrincipal user) {
        requireEdit(user);
        var source = captures.getPrintSource(captureId, user);
        return samples.captureResults(source.capture().getId(), user);
    }

    public CommerceSampleService.View archiveResult(String id, PlatformPrincipal user) {
        requireEdit(user);
        return samples.archiveCaptureResult(id, user);
    }

    public CommerceSampleService.View retryWithBanana(String id, boolean confirmed, PlatformPrincipal user) {
        requireEdit(user);
        return samples.retryCaptureWithBanana(id, confirmed, user);
    }

    public CommerceDesignImageGateway.Reference resultImage(String id, PlatformPrincipal user) {
        requireEdit(user);
        return samples.captureResultImage(id, user);
    }

    private static boolean uploaded(ProductCaptureService.PrintSource source) {
        return "UPLOAD".equals(source.capture().getSourcePlatform());
    }

    private Image displayImage(ProductCaptureService.PrintSource source, ProductCaptureImage image) {
        if ("SIZE_CHART".equals(image.getRoleName()) || captures.printSourceImageHidden(image)) return null;
        if (uploaded(source)) return new Image(image.getId(), "/api/v1/product-print-capture/"
                + source.capture().getId() + "/uploaded-images/" + image.getId());
        try {
            return new Image(image.getId(), imageUrls.validate(image.getOriginalUrl()));
        } catch (BusinessException invalid) {
            return null;
        }
    }

    private static void requireEdit(PlatformPrincipal user) {
        if (user == null) throw new BusinessException(HttpStatus.UNAUTHORIZED, "请先登录");
        if (user.organizationId() == null || user.organizationId().isBlank()
                || !user.permissionCodes().contains("product:edit")) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "缺少印花采集权限");
        }
    }
}
