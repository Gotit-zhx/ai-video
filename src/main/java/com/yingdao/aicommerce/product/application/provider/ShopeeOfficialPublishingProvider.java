package com.yingdao.aicommerce.product.application.provider;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.application.ProductPrintProductionService;
import com.yingdao.aicommerce.product.application.ProductPrintListingProfile;
import com.yingdao.aicommerce.product.application.CommerceSourceColorResolver;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import com.yingdao.aicommerce.product.domain.ProductCaptureSku;
import com.yingdao.aicommerce.product.mapper.ProductCaptureImageMapper;
import com.yingdao.aicommerce.product.mapper.ProductCaptureSkuMapper;
import com.yingdao.aicommerce.shop.application.MarketplaceAccess;
import com.yingdao.aicommerce.shop.application.ShopAuthorizationService;
import com.yingdao.aicommerce.shop.domain.MarketplacePlatform;
import com.yingdao.aicommerce.shop.infrastructure.MarketplaceApiException;
import com.yingdao.aicommerce.shop.infrastructure.MarketplaceHttp;
import com.yingdao.aicommerce.shop.infrastructure.MarketplaceImageDownloader;
import com.yingdao.aicommerce.shop.infrastructure.ShopeeOfficialClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;

@Component
public class ShopeeOfficialPublishingProvider implements ProductPublishingProvider {
    private static final Logger log = LoggerFactory.getLogger(ShopeeOfficialPublishingProvider.class);
    private static final String UPLOAD_IMAGE = "/api/v2/media_space/upload_image";
    private static final String ADD_ITEM = "/api/v2/product/add_item";
    private static final String INIT_VARIATION = "/api/v2/product/init_tier_variation";
    private static final String ADD_MODEL = "/api/v2/product/add_model";
    private static final String GET_MODEL_LIST = "/api/v2/product/get_model_list";
    private static final String GET_ITEM_BASE_INFO = "/api/v2/product/get_item_base_info";
    private static final String UNLIST_ITEM = "/api/v2/product/unlist_item";
    private static final int MODEL_BATCH_SIZE = 50;
    private static final int MODEL_READBACK_ATTEMPTS = 5;
    private static final long MODEL_READBACK_DELAY_MILLIS = 1_000L;
    private static final int ITEM_STATUS_READBACK_ATTEMPTS = 5;
    private static final long ITEM_STATUS_READBACK_DELAY_MILLIS = 1_000L;
    private static final long VARIATION_INITIALIZATION_DELAY_MILLIS = 5_000L;
    private static final long ACTIVATION_RETRY_DELAY_MILLIS = 10_000L;
    private static final String GENERIC_ACTIVATION_REJECTION =
            "Shopee 官方接口 /api/v2/product/unlist_item 失败：Unlist item all failed.";
    private static final int IMAGE_UPLOAD_ATTEMPTS = 3;
    private static final long IMAGE_UPLOAD_RETRY_DELAY_MILLIS = 1_000L;
    private static final Pattern HTTP_FAILURE_STATUS = Pattern.compile("^店铺官方接口 HTTP ([0-9]{3})(?:：|:|\\s|$)");
    private static final Pattern TRANSIENT_API_ERROR = Pattern.compile(
            "(?i)^(?:error[._-])?(?:system|internal|server|service_unavailable|timeout|rate_limit|too_many_requests|busy)(?:[._-]error)?$");

    private final ShopAuthorizationService shopAuthorizationService;
    private final ShopeeOfficialClient client;
    private final ProductCaptureSkuMapper skuMapper;
    private final ProductCaptureImageMapper imageMapper;
    private final MarketplaceImageDownloader imageDownloader;
    private final ObjectMapper objectMapper;
    private final ShopeeProductVideoUploader videoUploader;
    private final ShopeeSizeChartExtractor sizeCharts;
    @org.springframework.beans.factory.annotation.Autowired
    private ShopeeAttributeResolver attributeResolver;
    @org.springframework.beans.factory.annotation.Autowired
    private com.yingdao.aicommerce.product.application.ProductListingTitleService listingTitles;
    @org.springframework.beans.factory.annotation.Autowired
    private com.yingdao.aicommerce.product.application.ProductListingLogisticsService listingLogistics;

    public ShopeeOfficialPublishingProvider(ShopAuthorizationService shopAuthorizationService,
                                            ShopeeOfficialClient client,
                                            ProductCaptureSkuMapper skuMapper,
                                            ProductCaptureImageMapper imageMapper,
                                            MarketplaceImageDownloader imageDownloader,
                                            ObjectMapper objectMapper,
                                            ShopeeProductVideoUploader videoUploader) {
        this(shopAuthorizationService,client,skuMapper,imageMapper,imageDownloader,objectMapper,videoUploader,null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ShopeeOfficialPublishingProvider(ShopAuthorizationService shopAuthorizationService, ShopeeOfficialClient client,
        ProductCaptureSkuMapper skuMapper, ProductCaptureImageMapper imageMapper, MarketplaceImageDownloader imageDownloader,
        ObjectMapper objectMapper, ShopeeProductVideoUploader videoUploader, ShopeeSizeChartExtractor sizeCharts) {
        this.sizeCharts=sizeCharts;
        this.shopAuthorizationService = shopAuthorizationService;
        this.client = client;
        this.skuMapper = skuMapper;
        this.imageMapper = imageMapper;
        this.imageDownloader = imageDownloader;
        this.objectMapper = objectMapper;
        this.videoUploader = videoUploader;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.yingdao.aicommerce.product.application.ProductMainImageAssets mainImageAssets;

    @org.springframework.beans.factory.annotation.Autowired
    private com.yingdao.aicommerce.product.application.ProductPublicationSkuNaming publicationSkuNaming;

    @Override public String code() { return "SHOPEE_OFFICIAL_V2"; }
    @Override public boolean dryRun() { return false; }
    @Override public boolean supports(String destinationPlatform) {
        return "SHOPEE".equalsIgnoreCase(destinationPlatform);
    }

    @Override
    public PublishResult publish(ProductCapture capture, String destinationPlatform,
                                 String shopId, Map<String, Object> request,
                                 ExternalCreateBoundary externalCreateBoundary) {
        MarketplaceAccess.Connection connection = shopAuthorizationService.connectionForPublishing(
                capture.getOrganizationId(), shopId, MarketplacePlatform.SHOPEE);
        verifyLocalProductRoute(connection);
        ShopeePublishPricing.validate(connection.shop().getRegion(), capture.getCurrency(), request);
        List<ProductCaptureSku> allSkus = skus(capture);
        if (!com.yingdao.aicommerce.product.application.ProductPublicationSkuNaming.style(request.get("merchantStyleCode")).isEmpty())
            allSkus = publicationSkuNaming.apply(capture, allSkus, request);
        boolean printProduction = !com.yingdao.aicommerce.product.application.ProductPrintProductionService.skuSuffix(capture, objectMapper).isEmpty();
        List<ProductCaptureImage> referenceImages = images(capture);
        List<ProductCaptureImage> images = referenceImages;
        var styleGallery = mainImageAssets == null ? null : mainImageAssets.gallery(capture, request);
        boolean directListing = ProductPrintProductionService.directListing(request);
        if (directListing && styleGallery == null) throw conflict("印花合成图尚未就绪");
        boolean hasPrintColorImages = directListing && styleGallery.stream().anyMatch(image -> "VARIANT".equals(image.getRoleName()));
        if (directListing) {
            images = styleGallery;
            if (hasPrintColorImages) allSkus = mainImageAssets.assignPrintColorImages(allSkus, styleGallery);
        }
        allSkus = com.yingdao.aicommerce.product.application.ProductPrintListingProfile.applyOffer(allSkus, request, objectMapper);
        if (client.isSandboxEnvironment() && printProduction && allSkus.size() > 50) {
            throw conflict("Shopee 沙盒最多上传 50 个规格，请减少颜色或尺码后重试");
        }
        List<ProductCaptureSku> skus = client.isSandboxEnvironment() ? allSkus.stream().limit(50).toList() : allSkus;
        boolean variants = hasVariants(skus);
        rejectDryRunImages(images);
        int publishStock = requiredStock(request);
        var shippingSnapshot = com.yingdao.aicommerce.product.application.ProductListingLogisticsService.snapshotFrom(request);
        List<Map<String, Object>> logisticInfo = !shippingSnapshot.isEmpty() && listingLogistics != null
                ? listingLogistics.resolve(connection, shippingSnapshot) : requiredLogisticInfo(request.get("logisticInfo"));
        BigDecimal weightKg = requiredDecimal(request, "weightGrams", "Shopee 发布前必须填写包裹重量")
                .divide(BigDecimal.valueOf(1000), 3, RoundingMode.UP);
        BigDecimal itemPrice = requiredPrice(ShopeePublishPricing.price(basePrice(capture, skus), request), "Shopee 发布价格必须大于 0");
        skus.forEach(this::shopeeSku);
        if (variants) {
            Map<String, Object> preflight = variationPayload(
                    "0", skus, publishStock, Map.of(), request);
            ensureUniqueTierIndexes(modelList(preflight, "model"));
        }

        List<BigDecimal> publishPrices = new ArrayList<>();
        publishPrices.add(itemPrice);
        for (ProductCaptureSku sku : skus) publishPrices.add(requiredPrice(
                ShopeePublishPricing.price(ShopeePublishPricing.sourcePrice(sku), request), "SKU 缺少有效发布价格"));
        boolean templateOffer = ProductPrintListingProfile.templateOffer(request);
        ProductCapture titleSource = capture;
        if (templateOffer && capture.getTitle().isBlank()) {
            String title = listingTitles.generatePrintTitle(capture, referenceImages, "SHOPEE");
            titleSource = capture.forListing(title, capture.getDescription(), capture.getCurrency(),
                    capture.getPriceMin(), capture.getBrandName());
        }
        long categoryId;
        if (templateOffer && !request.containsKey("categoryId")) {
            String productName = ProductPrintListingProfile.categoryProductName(capture, request, objectMapper);
            if (productName.isEmpty() && capture.getTitle().isBlank()) productName = titleSource.getTitle();
            categoryId = matchCategory(connection, productName);
        } else {
            categoryId = requiredLong(request, "categoryId", "Shopee 发布前必须选择官方叶子类目");
        }
        List<?> publishAttributes = attributeResolver == null ? ShopeeMaterialDefaults.prepare(client, connection, categoryId, request)
                : attributeResolver.prepare(capture, templateOffer ? referenceImages : images, connection, categoryId, request);
        String publishTitle = ShopeeProductTitle.prepare(titleSource, client, connection, categoryId, publishPrices);

        Map<String,Object> sizeChart = sizeCharts == null ? Map.of() : sizeCharts.prepare(capture, images, connection, categoryId, request);

        // A still-transcoding video should not cause gallery images to be staged on every poll.
        ShopeeProductVideoUploader.UploadedVideo video = videoUploader.upload(capture, connection);
        Map<String, String> uploadedByUrl = uploadImages(connection, images);
        if (styleGallery != null && !directListing) {
            var allUploaded = new LinkedHashMap<>(uploadedByUrl);
            allUploaded.putAll(uploadImages(connection, styleGallery));
            uploadedByUrl = allUploaded;
        }
        final Map<String, String> galleryUploads = uploadedByUrl;
        List<String> galleryImageIds = (styleGallery == null ? images : styleGallery).stream()
                .filter(image -> !hasPrintColorImages || !"VARIANT".equals(image.getRoleName()))
                .sorted(Comparator.comparingInt(ProductCaptureImage::getSortOrder))
                .map(this::publishUrl)
                .map(galleryUploads::get)
                .filter(value -> value != null && !value.isBlank())
                .distinct().limit(9).toList();
        if (galleryImageIds.isEmpty()) {
            throw conflict("Shopee 发布至少需要一张处理完成的商品图");
        }

        Map<String, Object> addItem = mutableMap(request.get("shopeePayload"));
        addItem.putIfAbsent("brand", Map.of("brand_id", 0, "original_brand_name", "NoBrand"));
        addItem.put("category_id", categoryId);
        addItem.put("item_name", publishTitle);
        if (!sizeChart.isEmpty()) addItem.put("size_chart_info", sizeChart);
        addItem.put("description", com.yingdao.aicommerce.product.application.ProductListingTemplateService.publicationDescription(capture, request));
        addItem.put("item_status", "UNLIST");
        addItem.put("condition", fallbackText(addItem.get("condition"), "NEW"));
        addItem.put("original_price", itemPrice);
        addItem.remove("normal_stock");
        addItem.remove("tier_variation");
        // ADD_ITEM requires initial stock even before tier variations are initialized.
        addItem.put("seller_stock", sellerStock(publishStock));
        addItem.put("weight", weightKg);
        addItem.put("image", Map.of("image_id_list", galleryImageIds));
        String sellerSku = variants || skus.isEmpty() ? null : shopeeSku(skus.getFirst());
        if (sellerSku != null) addItem.put("item_sku", sellerSku);
        putOptional(addItem, "dimension", dimension(request));
        addItem.put("logistic_info", logisticInfo);
        addItem.remove("attribute_list");
        putOptional(addItem, "attribute_list", publishAttributes);
        // Only the tenant's archived capture video can supply this media reference.
        addItem.remove("video_upload_id");
        if (video.present()) addItem.put("video_upload_id", List.of(video.uploadId()));

        boolean sharedColorImage = !hasPrintColorImages && ProductPrintProductionService.sharedColorImage(capture, objectMapper);
        Map<String, Object> fullVariationPayload = variants
                ? variationPayload("0", skus, publishStock, sharedColorImage ? Map.of() : uploadedByUrl, request)
                : Map.of();

        // Everything above is local validation or media staging. Once ADD_ITEM can start,
        // a timeout/crash has an unknowable remote result and must never be retried blindly.
        if (styleGallery != null) mainImageAssets.verifyCurrentGallery(capture, request, styleGallery);
        externalCreateBoundary.enter();
        Map<String, Object> created = client.shopPost(ADD_ITEM, connection, addItem);
        String itemId = nestedText(created, "response", "item_id");
        if (itemId == null) itemId = text(created, "item_id");
        if (itemId == null) throw conflict("Shopee 创建商品成功响应缺少 item_id，已停止后续操作");
        long numericItemId = positiveLong(itemId,
                "Shopee 创建商品响应的 item_id 格式不正确，已停止后续操作");

        try {
            Map<String, Object> variationResponse = Map.of();
            int addModelBatchCount = 0;
            List<Map<String, Object>> publishedModels = List.of();
            if (variants) {
                waitForVariationInitializationWindow();
                Map<String, Object> submissionPayload = new LinkedHashMap<>(fullVariationPayload);
                submissionPayload.put("item_id", numericItemId);
                VariationSubmission variationSubmission = submitVariations(connection, submissionPayload);
                variationResponse = variationSubmission.initResponse();
                addModelBatchCount = variationSubmission.addModelResponses().size();
                publishedModels = readPublishedModels(connection, itemId,
                        modelList(submissionPayload, "model"));
            }
            Map<String, Object> pending = client.shopGet(GET_ITEM_BASE_INFO, connection,
                    Map.of("item_id_list", numericItemId));
            String remoteStatus = itemStatus(pending, numericItemId);
            if (!"UNLIST".equals(remoteStatus)) throw conflict("商品上传后未确认待上架状态：" + remoteStatus);
            if (directListing) {
                remoteStatus = activateExistingItem(connection, numericItemId, Thread::sleep);
            }
            Map<String, Object> receipt = new LinkedHashMap<>();
            receipt.put("platform", "SHOPEE");
            receipt.put("apiVersion", "v2");
            receipt.put("externalShopId", connection.shop().getExternalShopId());
            receipt.put("itemId", itemId);
            receipt.put("categoryId", categoryId);
            receipt.put("publishedTitle", publishTitle);
            receipt.put("sizeChartUploaded", !sizeChart.isEmpty());
            receipt.put("priceBasis", request.containsKey("publishPrice") ? "EXPLICIT_PRICE" : "SKU_ORIGINAL_PRICE_WITH_CURRENT_FALLBACK");
            receipt.put("titleAdjusted", !publishTitle.equals(capture.getTitle()));
            receipt.put("imageCount", galleryImageIds.size());
            receipt.put("videoCount", video.present() ? 1 : 0);
            receipt.put("sourceVideoCount", video.sourceCount());
            if (video.present()) {
                receipt.put("videoUploadId", video.uploadId());
                receipt.put("sourceVideoId", video.sourceVideoId());
                if (video.sourceCount() > 1) receipt.put("videoNotice", "Shopee 每件商品支持 1 个视频，已上传首个采集视频，其余视频保留在采集记录中");
            }
            receipt.put("skuCount", skus.size());
            receipt.put("sourceSkuCount", allSkus.size());
            receipt.put("sandboxSkuLimited", allSkus.size() != skus.size());
            receipt.put("variantInitialized", !variationResponse.isEmpty());
            receipt.put("addModelBatchCount", addModelBatchCount);
            receipt.put("models", publishedModels);
            receipt.put("listingMode", directListing ? "DIRECT_LISTING" : "PENDING_LISTING");
            receipt.put("remoteStatus", remoteStatus);
            return new PublishResult(itemId, receipt);
        } catch (RuntimeException exception) {
            String reason = fallbackText(exception.getMessage(), "Shopee 官方接口未确认完成");
            throw conflict("Shopee 商品 " + itemId
                    + " 已按未上架状态创建，但后续发布未确认完成：" + truncate(reason, 500)
                    + "；请先到 Seller Center 核查，避免重复创建");
        }
    }

    Map<String, String> uploadImages(MarketplaceAccess.Connection connection,
                                     List<ProductCaptureImage> images) {
        return uploadImages(connection, images,
                delay -> pause(delay, "Shopee 图片上传等待重试时任务被中断；商品尚未提交"));
    }

    Map<String, String> uploadImages(MarketplaceAccess.Connection connection,
                                     List<ProductCaptureImage> images, LongConsumer sleeper) {
        Map<String, String> result = new LinkedHashMap<>();
        int index = 0;
        for (ProductCaptureImage image : images) {
            index++;
            String url = publishUrl(image);
            if (url == null) continue;
            String imageId = result.get(url);
            if (imageId == null) {
                MarketplaceImageDownloader.ImageBinary binary = imageDownloader.downloadProductImage(url, image);
                Map<String, Object> response = uploadImageBinary(connection, binary, index, images.size(), sleeper);
                imageId = nestedText(response, "response", "image_info", "image_id");
                if (imageId == null) imageId = nestedText(response, "response", "image_id");
                if (imageId == null) throw conflict("Shopee 图片上传响应缺少 image_id");
            }
            result.put(url, imageId);
            if (image.getOriginalUrl() != null && !image.getOriginalUrl().isBlank()) {
                result.put(image.getOriginalUrl(), imageId);
            }
            if (image.getProcessedUrl() != null && !image.getProcessedUrl().isBlank()) {
                result.put(image.getProcessedUrl(), imageId);
            }
        }
        return result;
    }

    private Map<String, Object> uploadImageBinary(MarketplaceAccess.Connection connection,
                                                 MarketplaceImageDownloader.ImageBinary binary,
                                                 int index, int total, LongConsumer sleeper) {
        for (int attempt = 1; attempt <= IMAGE_UPLOAD_ATTEMPTS; attempt++) {
            try {
                return client.shopMultipart(UPLOAD_IMAGE, connection,
                        "product-" + index + binary.extension(), binary.contentType(), binary.bytes(),
                        Map.of("scene", "normal"));
            } catch (MarketplaceApiException exception) {
                boolean retry = attempt < IMAGE_UPLOAD_ATTEMPTS && retryableImageUpload(exception);
                String causeType = imageUploadCauseType(exception);
                Integer status = imageUploadHttpStatus(exception);
                // Never log the remote message/cause: a transport exception may include a signed URL.
                log.warn("Shopee image upload failed: image={}/{}, api={}, attempt={}/{}, causeType={}, httpStatus={}, retry={}",
                        index, total, UPLOAD_IMAGE, attempt, IMAGE_UPLOAD_ATTEMPTS, causeType, status, retry);
                if (!retry) {
                    throw new MarketplaceApiException("Shopee 第 " + index + "/" + total
                            + " 张图片上传失败（接口 " + UPLOAD_IMAGE + "，尝试 " + attempt
                            + " 次，异常 " + causeType + (status == null ? "" : "，HTTP " + status)
                            + "）；商品尚未提交");
                }
                // Retry only this media request. Earlier image IDs and this image's downloaded
                // bytes stay in memory; no product create request has been sent at this point.
                sleeper.accept(IMAGE_UPLOAD_RETRY_DELAY_MILLIS * attempt);
            }
        }
        throw new IllegalStateException("Shopee 图片上传重试状态错误");
    }

    private boolean retryableImageUpload(MarketplaceApiException exception) {
        Integer status = imageUploadHttpStatus(exception);
        if (status != null) return (status == 500 || status == 502 || status == 503 || status == 504)
                && !explicitImageUploadBusinessRejection(exception);
        boolean network = false;
        Throwable cause = exception;
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
            String className = cause.getClass().getName();
            boolean responseEof = "店铺官方接口请求失败".equals(exception.getMessage())
                    && (className.equals("tools.jackson.core.exc.UnexpectedEndOfInputException")
                    || className.equals("com.fasterxml.jackson.core.io.JsonEOFException"));
            if (cause instanceof InterruptedException
                    || cause instanceof javax.net.ssl.SSLHandshakeException
                    || cause instanceof javax.net.ssl.SSLPeerUnverifiedException
                    || cause instanceof java.io.InterruptedIOException && !(cause instanceof java.net.SocketTimeoutException)
                    || (className.startsWith("tools.jackson.") || className.startsWith("com.fasterxml.jackson.")) && !responseEof) return false;
            if (cause instanceof IOException || responseEof) network = true;
        }
        return network;
    }

    private boolean explicitImageUploadBusinessRejection(MarketplaceApiException exception) {
        var matcher = HTTP_FAILURE_STATUS.matcher(exception.getMessage() == null ? "" : exception.getMessage());
        if (!matcher.find()) return false;
        try {
            Map<?, ?> response = objectMapper.readValue(exception.getMessage().substring(matcher.end()).trim(), Map.class);
            Object raw = response.get("error");
            if (raw == null || Boolean.FALSE.equals(raw)) return false;
            String error = String.valueOf(raw).trim();
            return !error.isEmpty() && !"0".equals(error) && !TRANSIENT_API_ERROR.matcher(error).matches();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private Integer imageUploadHttpStatus(MarketplaceApiException exception) {
        var matcher = HTTP_FAILURE_STATUS.matcher(exception.getMessage() == null ? "" : exception.getMessage());
        return matcher.find() ? Integer.valueOf(matcher.group(1)) : null;
    }

    private String imageUploadCauseType(Throwable exception) {
        Throwable cause = exception;
        for (int depth = 0; cause.getCause() != null && depth < 16; depth++) cause = cause.getCause();
        return cause.getClass().getSimpleName();
    }

    Map<String, Object> variationPayload(String itemId, List<ProductCaptureSku> skus,
                                         int stock, Map<String, String> uploadedByUrl,
                                         Map<String, Object> request) {
        List<Map<String, String>> attributes = skus.stream().map(this::attributes).toList();
        LinkedHashSet<String> dimensionNames = new LinkedHashSet<>();
        attributes.forEach(map -> dimensionNames.addAll(map.keySet()));
        if (dimensionNames.isEmpty()) dimensionNames.add("Variation");
        if (dimensionNames.size() > 2) {
            throw conflict("Shopee 最多支持两层销售规格；请在发布前调整 SKU 规格");
        }
        // Shopee displays the first tier as the outer group. Color must own its
        // image and the sizes must sit beneath it regardless of JSON key order.
        List<String> dimensions = new ArrayList<>(dimensionNames);
        boolean printListing = ProductPrintProductionService.directListing(request);
        dimensions.sort(Comparator.comparingInt(name -> CommerceSourceColorResolver.salesDimensionOrder(name, printListing)));
        List<Map<String, Object>> tiers = new ArrayList<>();
        List<Map<String, Integer>> optionIndexes = new ArrayList<>();
        for (String dimension : dimensions) {
            List<String> options = new ArrayList<>();
            for (int i = 0; i < skus.size(); i++) {
                String option = option(attributes.get(i), skus.get(i), dimension, dimensions.size());
                if (!options.contains(option)) options.add(option);
            }
            if (Set.of("size","sizes","尺码","尺碼","尺寸").contains(dimension.strip().toLowerCase(Locale.ROOT)))
                options.sort(Comparator.comparingInt(ShopeeOfficialPublishingProvider::sizeOrder).thenComparing(String::compareTo));
            List<Map<String, Object>> optionList = new ArrayList<>();
            Map<String, Integer> indexes = new LinkedHashMap<>();
            for (int i = 0; i < options.size(); i++) {
                String option = options.get(i);
                indexes.put(option, i);
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("variation_option_id", 0);
                value.put("variation_option_name", option);
                if (tiers.isEmpty()) {
                    ProductCaptureSku matching = firstSkuForOption(skus, attributes, dimension,
                            dimensions.size(), option);
                    String imageId = matching == null ? null : uploadedByUrl.get(matching.getImageUrl());
                    if (imageId != null) value.put("image_id", imageId);
                }
                optionList.add(value);
            }
            tiers.add(Map.of(
                    "variation_id", 0,
                    "variation_group_id", 0,
                    "variation_name", dimension,
                    "variation_option_list", optionList));
            optionIndexes.add(indexes);
        }
        Map<String, Integer> stockBySku = integerMap(request.get("skuStocks"));
        List<Map<String, Object>> models = new ArrayList<>();
        for (int i = 0; i < skus.size(); i++) {
            ProductCaptureSku sku = skus.get(i);
            List<Integer> tierIndex = new ArrayList<>();
            for (int d = 0; d < dimensions.size(); d++) {
                String value = option(attributes.get(i), sku, dimensions.get(d), dimensions.size());
                tierIndex.add(optionIndexes.get(d).get(value));
            }
            Map<String, Object> model = new LinkedHashMap<>();
            model.put("tier_index", tierIndex);
            model.put("original_price", requiredPrice(
                    ShopeePublishPricing.price(ShopeePublishPricing.sourcePrice(sku), request),
                    "Shopee SKU “" + fallbackText(sku.getVariationName(), sku.getSkuKey())
                            + "” 的发布价格必须大于 0"));
            model.put("seller_stock", sellerStock(stockBySku.getOrDefault(sku.getSkuKey(), stock)));
            String modelSku = shopeeSku(sku);
            if (modelSku != null) model.put("model_sku", modelSku);
            models.add(model);
        }
        validateStockKeys(stockBySku, skus);
        return Map.of("item_id", longNumber(itemId), "standardise_tier_variation", tiers, "model", models);
    }

    private static int sizeOrder(String name) {
        var match=Pattern.compile("^(S|M|L|XL|XXL|XXXL|[2-9]XL)(?:\\b|\\()",
                Pattern.CASE_INSENSITIVE).matcher(name);
        if(!match.find())return 100;
        return switch(match.group(1).toUpperCase(Locale.ROOT)){
            case "S"->0;case "M"->1;case "L"->2;case "XL"->3;
            case "XXL","2XL"->4;case "XXXL","3XL"->5;default->6;
        };
    }

    VariationSubmission submitVariations(MarketplaceAccess.Connection connection,
                                          Map<String, Object> fullPayload) {
        List<Map<String, Object>> models = modelList(fullPayload, "model");
        if (models.isEmpty()) throw conflict("Shopee 多规格商品至少需要一个型号");
        ensureUniqueTierIndexes(models);

        int firstBatchEnd = Math.min(MODEL_BATCH_SIZE, models.size());
        Map<String, Object> initPayload = new LinkedHashMap<>(fullPayload);
        initPayload.put("model", List.copyOf(models.subList(0, firstBatchEnd)));
        Map<String, Object> initResponse = client.shopPost(INIT_VARIATION, connection, initPayload);

        if (firstBatchEnd < models.size()) {
            // Shopee acknowledges initialization before all downstream writers observe its tiers.
            readPublishedModels(connection, String.valueOf(fullPayload.get("item_id")),
                    models.subList(0, firstBatchEnd));
        }
        List<Map<String, Object>> addModelResponses = new ArrayList<>();
        for (int offset = firstBatchEnd; offset < models.size(); offset += MODEL_BATCH_SIZE) {
            int end = Math.min(offset + MODEL_BATCH_SIZE, models.size());
            Map<String, Object> addModelPayload = Map.of(
                    "item_id", fullPayload.get("item_id"),
                    "model_list", List.copyOf(models.subList(offset, end)));
            addModelResponses.add(appendModels(connection, addModelPayload));
        }
        return new VariationSubmission(initResponse, List.copyOf(addModelResponses));
    }

    Map<String,Object> appendModels(MarketplaceAccess.Connection connection, Map<String,Object> payload) {
        for (int attempt=0;attempt<4;attempt++) {
            try { return client.shopPost(ADD_MODEL, connection, payload); }
            catch (MarketplaceApiException error) {
                // Explicit validation rejection guarantees this batch was not accepted.
                // Never retry timeouts/unknown errors after an external mutation.
                if (attempt==3 || !confirmedTierNotReady(error.getMessage())) throw error;
                pause(2000L*(attempt+1), "Shopee 规格同步等待已中断");
            }
        }
        throw conflict("Shopee 规格同步未完成");
    }

    static boolean confirmedTierNotReady(String message) {
        return "Shopee 官方接口 /api/v2/product/add_model 失败：Model tier_index error. : model in position []".equals(message);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> modelList(Map<String, Object> payload, String key) {
        Object raw = payload.get(key);
        if (!(raw instanceof List<?> values)) return List.of();
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object value : values) {
            if (!(value instanceof Map<?, ?> source)) throw conflict("Shopee 型号数据格式不正确");
            Map<String, Object> model = new LinkedHashMap<>();
            source.forEach((field, item) -> model.put(String.valueOf(field), item));
            result.add(model);
        }
        return result;
    }

    private void ensureUniqueTierIndexes(List<Map<String, Object>> models) {
        LinkedHashSet<String> tierIndexes = new LinkedHashSet<>();
        for (Map<String, Object> model : models) {
            String key = tierIndexKey(model.get("tier_index"));
            if (key == null || !tierIndexes.add(key)) {
                throw conflict("Shopee SKU 规格组合必须完整且不能重复；商品仍保持未上架");
            }
        }
    }

    private List<Map<String, Integer>> sellerStock(int stock) {
        return List.of(Map.of("stock", stock));
    }

    private void waitForVariationInitializationWindow() {
        pause(VARIATION_INITIALIZATION_DELAY_MILLIS,
                "Shopee 商品已按未上架状态创建，但等待规格初始化时任务被中断");
    }

    String activateExistingItem(MarketplaceAccess.Connection connection, long itemId, ItemStatusReadbackSleeper sleeper) {
        var payload = Map.of("item_list", List.of(Map.of("item_id", itemId, "unlist", false)));
        try {
            verifyActivationResponse(client.shopPost(UNLIST_ITEM, connection, payload), itemId);
        } catch (ShopeeOfficialClient.ApiFailure rejection) {
            if (rejection.hasWarning() || !GENERIC_ACTIVATION_REJECTION.equals(rejection.getMessage())) throw rejection;
            try {
                sleeper.sleep(ACTIVATION_RETRY_DELAY_MILLIS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw conflict("Shopee 商品等待核对上架状态时任务被中断");
            }
            String status = Objects.toString(itemStatus(client.shopGet(GET_ITEM_BASE_INFO, connection,
                    Map.of("item_id_list", itemId)), itemId), "").strip().toUpperCase(Locale.ROOT);
            if ("NORMAL".equals(status) || "REVIEWING".equals(status)) return status;
            // A retry can only activate the same verified unlisted item. Product creation stays quarantined.
            if (!"UNLIST".equals(status)) throw rejection;
            verifyActivationResponse(client.shopPost(UNLIST_ITEM, connection, payload), itemId);
        }
        return readActivatedItemStatus(connection, itemId, sleeper);
    }

    void verifyActivationResponse(Map<String, Object> activation, long itemId) {
        Object rawResponse = nestedValue(activation, "response");
        Map<?, ?> response = rawResponse instanceof Map<?, ?> values ? values : activation;
        Map<?, ?> failure = itemEntry(response.get("failure_list"), itemId);
        if (failure != null) {
            String reason = firstEntryText(failure, "failed_reason", "failure_reason", "message");
            throw conflict("Shopee 商品激活失败："
                    + truncate(fallbackText(reason, "官方返回 failure_list"), 500));
        }

        Map<?, ?> success = itemEntry(response.get("success_list"), itemId);
        if (success == null) {
            throw conflict("Shopee 激活响应未在 success_list 中确认目标商品");
        }
        if (!Boolean.FALSE.equals(success.get("unlist"))) {
            throw conflict("Shopee 激活响应未确认目标商品 unlist=false");
        }
    }

    String readActivatedItemStatus(MarketplaceAccess.Connection connection, long itemId,
                                   ItemStatusReadbackSleeper sleeper) {
        String lastStatus = null;
        for (int attempt = 1; attempt <= ITEM_STATUS_READBACK_ATTEMPTS; attempt++) {
            Map<String, Object> response = client.shopGet(GET_ITEM_BASE_INFO, connection,
                    Map.of("item_id_list", itemId));
            String status = itemStatus(response, itemId);
            if (status != null) {
                lastStatus = status.trim().toUpperCase(Locale.ROOT);
                if ("NORMAL".equals(lastStatus) || "REVIEWING".equals(lastStatus)) {
                    return lastStatus;
                }
                if (!"UNLIST".equals(lastStatus)) {
                    throw conflict("Shopee 商品激活后状态为 " + truncate(lastStatus, 80)
                            + "，不能标记为提交成功");
                }
            }
            if (attempt < ITEM_STATUS_READBACK_ATTEMPTS) {
                try {
                    sleeper.sleep(ITEM_STATUS_READBACK_DELAY_MILLIS * attempt);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw conflict("Shopee 商品已请求激活，但等待状态回读时任务被中断");
                }
            }
        }
        if ("UNLIST".equals(lastStatus)) {
            throw conflict("Shopee 商品激活后回读仍为 UNLIST，不能标记为提交成功");
        }
        throw conflict("Shopee 商品激活后未能回读到目标商品状态");
    }

    private String itemStatus(Map<String, Object> response, long itemId) {
        Object rawItems = nestedValue(response, "response", "item_list");
        if (!(rawItems instanceof List<?>)) rawItems = response.get("item_list");
        Map<?, ?> item = itemEntry(rawItems, itemId);
        return item == null ? null : firstEntryText(item, "item_status");
    }

    private Map<?, ?> itemEntry(Object rawEntries, long itemId) {
        if (!(rawEntries instanceof List<?> entries)) return null;
        for (Object rawEntry : entries) {
            if (!(rawEntry instanceof Map<?, ?> entry)) continue;
            if (sameItemId(entry.get("item_id"), itemId)) return entry;
        }
        return null;
    }

    private boolean sameItemId(Object rawItemId, long itemId) {
        try {
            return new BigDecimal(String.valueOf(rawItemId)).longValueExact() == itemId;
        } catch (Exception ignored) {
            return false;
        }
    }

    private String firstEntryText(Map<?, ?> values, String... keys) {
        for (String key : keys) {
            Object value = values.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value).trim();
            }
        }
        return null;
    }

    private List<Map<String, Object>> readPublishedModels(MarketplaceAccess.Connection connection,
                                                           String itemId,
                                                           List<Map<String, Object>> expectedModels) {
        List<Map<String, Object>> mappings = List.of();
        for (int attempt = 0; attempt < MODEL_READBACK_ATTEMPTS; attempt++) {
            Map<String, Object> response = client.shopGet(GET_MODEL_LIST, connection,
                    Map.of("item_id", longNumber(itemId)));
            mappings = modelMappings(response);
            if (completeModelMappings(mappings, expectedModels)) return mappings;
            if (attempt + 1 < MODEL_READBACK_ATTEMPTS) {
                pause(MODEL_READBACK_DELAY_MILLIS * (attempt + 1),
                        "Shopee 商品已保持未上架，但等待规格回读时任务被中断");
            }
        }
        throw conflict("Shopee 规格回读不完整（已读取 " + mappings.size() + " / 应有 "
                + expectedModels.size() + " 个 model_id）；商品仍保持未上架，请稍后检查");
    }

    boolean completeModelMappings(List<Map<String, Object>> mappings,
                                  List<Map<String, Object>> expectedModels) {
        if (mappings.size() != expectedModels.size()) return false;
        LinkedHashSet<String> expectedTierIndexes = new LinkedHashSet<>();
        for (Map<String, Object> expectedModel : expectedModels) {
            String key = tierIndexKey(expectedModel.get("tier_index"));
            if (key == null || !expectedTierIndexes.add(key)) return false;
        }
        LinkedHashSet<String> modelIds = new LinkedHashSet<>();
        LinkedHashSet<String> tierIndexes = new LinkedHashSet<>();
        for (Map<String, Object> mapping : mappings) {
            Object modelId = mapping.get("model_id");
            String tierIndex = tierIndexKey(mapping.get("tier_index"));
            if (modelId == null || String.valueOf(modelId).isBlank() || tierIndex == null) return false;
            modelIds.add(String.valueOf(modelId));
            tierIndexes.add(tierIndex);
        }
        return modelIds.size() == expectedModels.size() && tierIndexes.equals(expectedTierIndexes);
    }

    private String tierIndexKey(Object value) {
        if (!(value instanceof List<?> indexes) || indexes.isEmpty()) return null;
        List<String> parts = new ArrayList<>();
        for (Object index : indexes) {
            try {
                BigDecimal number = new BigDecimal(String.valueOf(index)).stripTrailingZeros();
                if (number.scale() > 0 || number.signum() < 0) return null;
                parts.add(number.toPlainString());
            } catch (Exception exception) {
                return null;
            }
        }
        return String.join(":", parts);
    }

    private void pause(long millis, String interruptedMessage) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw conflict(interruptedMessage);
        }
    }

    private List<Map<String, Object>> modelMappings(Map<String, Object> response) {
        if (response == null || response.isEmpty()) return List.of();
        Object raw = nestedValue(response, "response", "model");
        if (!(raw instanceof List<?>)) raw = nestedValue(response, "response", "model_list");
        if (!(raw instanceof List<?> models)) return List.of();
        List<Map<String, Object>> mappings = new ArrayList<>();
        for (Object entry : models) {
            if (!(entry instanceof Map<?, ?> model)) continue;
            Map<String, Object> mapping = new LinkedHashMap<>();
            copyIfPresent(model, mapping, "model_id");
            copyIfPresent(model, mapping, "model_sku");
            copyIfPresent(model, mapping, "tier_index");
            if (mapping.containsKey("model_id")) mappings.add(mapping);
        }
        return mappings;
    }

    private void copyIfPresent(Map<?, ?> source, Map<String, Object> target, String key) {
        Object value = source.get(key);
        if (value != null) target.put(key, value);
    }

    void verifyLocalProductRoute(MarketplaceAccess.Connection connection) {
        Map<String, Object> shopInfo = client.shopGet(ShopeeOfficialClient.SHOP_INFO_PATH,
                connection, Map.of());
        Object response = nestedValue(shopInfo, "response");
        Map<?, ?> source = response instanceof Map<?, ?> values ? values : shopInfo;
        Object status = source.get("status");
        if (status == null || !"NORMAL".equalsIgnoreCase(String.valueOf(status))) {
            throw conflict("Shopee 店铺状态不是 NORMAL，已停止本地商品发布");
        }
        Object upgraded = source.get("is_upgraded_cbsc");
        if (upgraded == null) {
            throw conflict("Shopee 店铺信息缺少 is_upgraded_cbsc，无法安全判断本地商品或全球商品发布链路");
        }
        if (booleanValue(upgraded)) {
            throw conflict("该 Shopee 店铺是已升级跨境店，必须使用 global_product 官方链路；当前本地商品发布已安全阻止");
        }
    }

    private boolean booleanValue(Object value) {
        if (value instanceof Boolean bool) return bool;
        if (value instanceof Number number) return number.intValue() != 0;
        return "true".equalsIgnoreCase(String.valueOf(value)) || "1".equals(String.valueOf(value));
    }

    private Object nestedValue(Map<String, Object> map, String... path) {
        Object value = map;
        for (String key : path) {
            if (!(value instanceof Map<?, ?> source)) return null;
            value = source.get(key);
        }
        return value;
    }

    private ProductCaptureSku firstSkuForOption(List<ProductCaptureSku> skus,
                                                 List<Map<String, String>> attributes,
                                                 String dimension, int dimensionCount,
                                                 String option) {
        for (int i = 0; i < skus.size(); i++) {
            if (option.equals(option(attributes.get(i), skus.get(i), dimension, dimensionCount))) return skus.get(i);
        }
        return null;
    }

    private String option(Map<String, String> attributes, ProductCaptureSku sku,
                          String dimension, int dimensionCount) {
        String value = attributes.get(dimension);
        if (value != null && !value.isBlank()) return truncate(value, 20);
        if (dimensionCount == 1 && sku.getVariationName() != null) return truncate(sku.getVariationName(), 20);
        throw conflict("SKU “" + fallbackText(sku.getVariationName(), sku.getSkuKey())
                + "” 缺少规格 “" + dimension + "”");
    }

    private Map<String, String> attributes(ProductCaptureSku sku) {
        if (sku.getAttributesJson() == null || sku.getAttributesJson().isBlank()) return Map.of();
        try {
            Map<String, Object> raw = objectMapper.readValue(sku.getAttributesJson(), new TypeReference<>() {});
            Map<String, String> values = new LinkedHashMap<>();
            raw.forEach((key, value) -> {
                if (value != null && !String.valueOf(value).isBlank()) {
                    values.put(truncate(key, 14), truncate(String.valueOf(value), 20));
                }
            });
            return values;
        } catch (Exception exception) {
            throw conflict("SKU 规格数据无法转换为 Shopee 型号");
        }
    }

    private List<ProductCaptureSku> skus(ProductCapture capture) {
        return skuMapper.selectList(new LambdaQueryWrapper<ProductCaptureSku>()
                .eq(ProductCaptureSku::getOrganizationId, capture.getOrganizationId())
                .eq(ProductCaptureSku::getCaptureId, capture.getId())
                .orderByAsc(ProductCaptureSku::getSortOrder));
    }

    private List<ProductCaptureImage> images(ProductCapture capture) {
        return imageMapper.selectList(new LambdaQueryWrapper<ProductCaptureImage>()
                .eq(ProductCaptureImage::getOrganizationId, capture.getOrganizationId())
                .eq(ProductCaptureImage::getCaptureId, capture.getId())
                .eq(ProductCaptureImage::getStatus, "PROCESSED")
                .orderByAsc(ProductCaptureImage::getSortOrder));
    }

    private void rejectDryRunImages(List<ProductCaptureImage> images) {
        // Original measurement charts intentionally retain their pixels. Ordinary
        // product images must still pass the live-processing guard.
        if (images.stream().anyMatch(image -> !"SIZE_CHART".equals(image.getRoleName())
                && image.getProcessedUrl() != null
                && image.getProcessedUrl().equals(image.getOriginalUrl()))) {
            throw conflict("商品图片仍是去水印 Dry Run 占位结果，禁止提交到真实 Shopee 店铺");
        }
    }

    private String publishUrl(ProductCaptureImage image) {
        return image.getProcessedUrl() == null || image.getProcessedUrl().isBlank()
                ? null : image.getProcessedUrl();
    }

    private boolean hasVariants(List<ProductCaptureSku> skus) {
        return skus.size() > 1 || skus.stream().anyMatch(sku -> !attributes(sku).isEmpty());
    }

    private BigDecimal basePrice(ProductCapture capture, List<ProductCaptureSku> skus) {
        return skus.stream().map(ShopeePublishPricing::sourcePrice).filter(value -> value != null)
                .min(BigDecimal::compareTo)
                .orElseGet(() -> capture == null || capture.getPriceMin() == null
                        ? BigDecimal.ZERO : capture.getPriceMin());
    }

    private BigDecimal requiredPrice(BigDecimal value, String message) {
        if (value == null || value.signum() <= 0) throw conflict(message);
        return value;
    }

    private String shopeeSku(ProductCaptureSku sku) {
        String value = sku.getSellerSku();
        if (value == null || value.isBlank()) return null;
        value = value.trim();
        if (value.length() > 100) {
            throw conflict("Shopee Seller SKU 不能超过 100 个字符；请修正 SKU “"
                    + fallbackText(sku.getVariationName(), sku.getSkuKey()) + "”");
        }
        return value;
    }

    private void validateStockKeys(Map<String, Integer> stockBySku, List<ProductCaptureSku> skus) {
        if (stockBySku.isEmpty()) return;
        LinkedHashSet<String> knownKeys = new LinkedHashSet<>();
        skus.forEach(sku -> knownKeys.add(sku.getSkuKey()));
        List<String> unknown = stockBySku.keySet().stream()
                .filter(key -> !knownKeys.contains(key))
                .limit(3)
                .toList();
        if (!unknown.isEmpty()) {
            throw conflict("SKU 库存映射包含不存在的 SKU Key：" + String.join("、", unknown));
        }
    }

    private Map<String, Object> dimension(Map<String, Object> request) {
        BigDecimal length = decimal(request.get("packageLengthCm"));
        BigDecimal width = decimal(request.get("packageWidthCm"));
        BigDecimal height = decimal(request.get("packageHeightCm"));
        if (length == null || width == null || height == null) return Map.of();
        return Map.of("package_length", length, "package_width", width, "package_height", height);
    }

    int requiredStock(Map<String, Object> request) {
        return strictStock(request.get("publishStock"),
                "发布库存必须是 0 到 999999 的整数；库存无需采集，但发布时必须填写");
    }

    long matchCategory(MarketplaceAccess.Connection connection, String itemName) {
        if (itemName.isBlank()) throw conflict("缺少商品名称或版型名称，无法匹配 Shopee 类目");
        Map<String, Object> recommended = client.shopGet("/api/v2/product/category_recommend", connection,
                Map.of("item_name", itemName));
        if (!(recommended.get("response") instanceof Map<?, ?> suggestions)
                || !(suggestions.get("category_id") instanceof List<?> candidates) || candidates.isEmpty())
            throw conflict("Shopee 没有为此商品推荐类目，请核对商品名称和版型");

        Map<String, Object> catalog = client.shopGet("/api/v2/product/get_category", connection, Map.of("language", "en"));
        if (!(catalog.get("response") instanceof Map<?, ?> response)
                || !(response.get("category_list") instanceof List<?> categories) || categories.isEmpty())
            throw conflict("未能读取目标店铺的 Shopee 类目，请重试");
        var leaves = new LinkedHashSet<String>();
        for (Object row : categories) {
            if (row instanceof Map<?, ?> category && Boolean.FALSE.equals(category.get("has_children"))
                    && category.get("category_id") != null)
                leaves.add(category.get("category_id").toString());
        }
        // Shopee ranks suggestions for this item. Only use IDs present as leaves in the same shop.
        for (Object id : candidates) {
            if (id != null && leaves.contains(id.toString()))
                return positiveLong(id, "Shopee 推荐类目编号无效");
        }
        throw conflict("Shopee 推荐的类目均不在目标店铺的可用叶子类目中，请核对商品名称和版型");
    }

    private long requiredLong(Map<String, Object> request, String key, String message) {
        return positiveLong(request.get(key), message);
    }

    private long positiveLong(Object raw, String message) {
        try {
            long value = Long.parseLong(String.valueOf(raw));
            if (value <= 0) throw new NumberFormatException();
            return value;
        } catch (Exception exception) {
            throw conflict(message);
        }
    }

    private BigDecimal requiredDecimal(Map<String, Object> request, String key, String message) {
        BigDecimal value = decimal(request.get(key));
        if (value == null || value.signum() <= 0) throw conflict(message);
        return value;
    }

    private BigDecimal decimal(Object value) {
        try { return value == null ? null : new BigDecimal(String.valueOf(value)); }
        catch (Exception ignored) { return null; }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> mutableMap(Object value) {
        if (!(value instanceof Map<?, ?> raw)) return new LinkedHashMap<>();
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private List<?> listValue(Object value) { return value instanceof List<?> list ? list : List.of(); }

    List<Map<String, Object>> requiredLogisticInfo(Object value) {
        if (!(value instanceof List<?> raw) || raw.isEmpty()) {
            throw conflict("Shopee 发布前必须选择目标店铺返回的官方物流渠道");
        }
        List<Map<String, Object>> result = new ArrayList<>();
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        boolean hasEnabledChannel = false;
        for (Object item : raw) {
            if (!(item instanceof Map<?, ?> source)) {
                throw conflict("Shopee 物流渠道格式不正确，必须包含 logistic_id 与 enabled");
            }
            long id;
            try {
                id = Long.parseLong(String.valueOf(source.get("logistic_id")));
                if (id <= 0 || !ids.add(id)) throw new NumberFormatException();
            } catch (Exception exception) {
                throw conflict("Shopee 物流渠道 logistic_id 必须是唯一的正整数");
            }
            Object enabledValue = source.get("enabled");
            if (!(enabledValue instanceof Boolean)
                    && !"true".equalsIgnoreCase(String.valueOf(enabledValue))
                    && !"false".equalsIgnoreCase(String.valueOf(enabledValue))) {
                throw conflict("Shopee 物流渠道 enabled 必须是 true 或 false");
            }
            boolean enabled = Boolean.parseBoolean(String.valueOf(enabledValue));
            hasEnabledChannel |= enabled;
            Map<String, Object> normalized = new LinkedHashMap<>();
            source.forEach((key, entry) -> normalized.put(String.valueOf(key), entry));
            normalized.put("logistic_id", id);
            normalized.put("enabled", enabled);
            result.add(normalized);
        }
        if (!hasEnabledChannel) {
            throw conflict("Shopee 发布前至少要启用一个目标店铺可用的官方物流渠道");
        }
        return List.copyOf(result);
    }
    private void putOptional(Map<String, Object> target, String key, Object value) {
        if (value instanceof Map<?, ?> map && !map.isEmpty()) target.put(key, value);
        if (value instanceof List<?> list && !list.isEmpty()) target.put(key, value);
    }

    private Map<String, Integer> integerMap(Object value) {
        Map<String, Integer> result = new LinkedHashMap<>();
        if (value == null) return result;
        if (!(value instanceof Map<?, ?> raw)) {
            throw conflict("SKU 库存必须按 SKU Key 提交 0 到 999999 的整数映射");
        }
        raw.forEach((key, item) -> result.put(String.valueOf(key), strictStock(item,
                "SKU “" + key + "” 的库存必须是 0 到 999999 的整数")));
        return result;
    }

    private int strictStock(Object raw, String message) {
        try {
            if (raw == null || String.valueOf(raw).isBlank()) throw new NumberFormatException();
            BigDecimal value = new BigDecimal(String.valueOf(raw)).stripTrailingZeros();
            if (value.scale() > 0 || value.signum() < 0
                    || value.compareTo(BigDecimal.valueOf(999_999)) > 0) {
                throw new NumberFormatException();
            }
            return value.intValueExact();
        } catch (Exception exception) {
            throw conflict(message);
        }
    }

    @SuppressWarnings("unchecked")
    private String nestedText(Map<String, Object> map, String... path) {
        Object value = map;
        for (String key : path) {
            if (!(value instanceof Map<?, ?> source)) return null;
            value = source.get(key);
        }
        return value == null ? null : String.valueOf(value);
    }

    private String text(Map<String, ?> map, String key) {
        Object value = map.get(key);
        return value == null ? null : String.valueOf(value);
    }

    private Object longNumber(String value) {
        try { return Long.parseLong(value); }
        catch (NumberFormatException ignored) { return value; }
    }

    private String fallbackText(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value);
    }

    private String truncate(String value, int max) {
        String text = value == null ? "" : value.trim();
        return text.length() <= max ? text : text.substring(0, max);
    }

    private BusinessException conflict(String message) {
        return new BusinessException(HttpStatus.CONFLICT, message);
    }

    record VariationSubmission(Map<String, Object> initResponse,
                               List<Map<String, Object>> addModelResponses) { }

    @FunctionalInterface
    interface ItemStatusReadbackSleeper {
        void sleep(long millis) throws InterruptedException;
    }
}
