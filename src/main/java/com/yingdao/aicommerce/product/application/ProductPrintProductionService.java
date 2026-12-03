package com.yingdao.aicommerce.product.application;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingdao.aicommerce.auth.PlatformPrincipal;
import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import com.yingdao.aicommerce.product.domain.ProductCaptureSku;
import com.yingdao.aicommerce.product.mapper.ProductCaptureImageMapper;
import com.yingdao.aicommerce.product.mapper.ProductCaptureMapper;
import com.yingdao.aicommerce.product.mapper.ProductCaptureSkuMapper;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class ProductPrintProductionService {
    static final String BLANK_STYLE_IMAGE = "printBlankStyleImageId";
    public static final String DIRECT_LISTING = "printDirectListing";
    private static final String KEY_PREFIX = "print-production-";
    private static final String TEMPLATE_KEY = "printProductionTemplateId";
    private static final String MEASUREMENT_KEY = "printSizeMeasurements";
    private static final String SKU_SUFFIX_KEY = "printSkuSuffix";
    private static final String SKU_ORDER = "STYLE_COLOR_SIZE";
    private static final String SHARED_IMAGE_KEY = "printSharedColorImage";

    public record Settings(String resultId, String templateId, Long templateVersion, boolean templateOnly, List<String> variantIds,
                           List<SideSelection> printSides) {
        public Settings(String resultId, String templateId, Long templateVersion, boolean templateOnly, List<String> variantIds) {
            this(resultId, templateId, templateVersion, templateOnly, variantIds, null);
        }

        public Settings(String resultId, String templateId, Long templateVersion, boolean templateOnly) {
            this(resultId, templateId, templateVersion, templateOnly, null);
        }

        public Settings(String resultId, String templateId, Long templateVersion) {
            this(resultId, templateId, templateVersion, false);
        }
    }
    public record SideSelection(String variantId, String frontResultId, String backResultId) {}
    public record Draft(String id, String title, String status, String thumbnailUrl, int skuCount,
                        List<ProductPublishWorkflowService.PrintSkuView> printSkus) {}
    private static final int DEFAULT_STOCK = 999;

    private final ProductCaptureService captures;
    private final ProductPrintCaptureService print;
    private final ProductCaptureTemplateService templates;
    private final CommerceImageArchive archive;
    private final ProductCaptureMapper captureMapper;
    private final ProductCaptureImageMapper imageMapper;
    private final ProductCaptureSkuMapper skuMapper;
    private final ObjectMapper json;
    private final ProductSkuNamingService naming;
    @org.springframework.beans.factory.annotation.Autowired
    private ProductListingTemplateService listingTemplates;

    public ProductPrintProductionService(ProductCaptureService captures, ProductPrintCaptureService print,
                                         ProductCaptureTemplateService templates, CommerceImageArchive archive,
                                         ProductCaptureMapper captureMapper, ProductCaptureImageMapper imageMapper,
                                         ProductCaptureSkuMapper skuMapper, ObjectMapper json, ProductSkuNamingService naming) {
        this.captures = captures;
        this.print = print;
        this.templates = templates;
        this.archive = archive;
        this.captureMapper = captureMapper;
        this.imageMapper = imageMapper;
        this.skuMapper = skuMapper;
        this.json = json;
        this.naming = naming;
    }

    @Transactional
    public Draft prepare(String sourceId, Settings settings, MultipartFile image, PlatformPrincipal user) {
        return prepare(sourceId, settings, java.util.Collections.singletonList(image), user);
    }

    @Transactional
    public Draft prepare(String sourceId, Settings settings, List<MultipartFile> images, PlatformPrincipal user) {
        return prepare(sourceId, settings, images, List.of(), user);
    }

    @Transactional
    public Draft prepare(String sourceId, Settings settings, List<MultipartFile> images, List<MultipartFile> backImages,
                         PlatformPrincipal user) {
        if (user == null) throw new BusinessException(HttpStatus.UNAUTHORIZED, "请先登录");
        if (!user.permissionCodes().containsAll(List.of("product:edit", "product:publish"))) {
            throw new BusinessException(HttpStatus.FORBIDDEN, "缺少商品制作和上传权限");
        }
        var available = print.results(sourceId, user).stream().filter(result -> result.imageUrl() != null)
                .map(CommerceSampleService.CaptureResult::id).collect(Collectors.toSet());
        if (settings == null || !available.contains(settings.resultId())) throw bad("请选择可用的印花提取结果");
        var template = templates.requirePrintBase(settings.templateId(), user);
        if (settings.templateVersion() != null && settings.templateVersion() != template.version()) {
            throw new BusinessException(HttpStatus.CONFLICT, "采集模板已有更新，请刷新后重新制作");
        }
        String templateId = template.id();
        var layouts = PrintLayout.select(template.variants(), settings, images, backImages == null ? List.of() : backImages, available);
        var first = layouts.getFirst();
        var variant = first.style();
        boolean multi = layouts.size() > 1;
        String style = variant.styleCode();
        var colors = variant.colors();
        var sizes = variant.sizes();
        var profiles = ProductPrintListingProfile.normalize(template.variants().getFirst().listingProfiles()).stream()
                .map(profile -> profile.withTemplateAttributes(template.fixedAttributes())).toList();
        boolean templateOnly = multi || settings.templateOnly() || !profiles.isEmpty()
                || (template.fixedAttributes() != null && !template.fixedAttributes().isEmpty());
        var sourceDetail = templateOnly ? null : captures.printSourceForProduction(sourceId, user);
        var source = templateOnly ? captures.getPrintSource(sourceId, user).capture() : sourceDetail.capture();
        var sourceSkus = templateOnly ? List.<ProductCaptureSku>of() : sourceDetail.skus();
        ProductPrintListingProfile primary = null;
        String description;
        if (templateOnly) {
            if (template.draft() || layouts.stream().anyMatch(layout -> layout.style().styleCode().isBlank() || layout.style().colors().isEmpty()))
                throw bad("请先保存采集模板的款式编码、底图和颜色");
            if (layouts.stream().anyMatch(layout -> layout.style().colors().stream()
                    .map(color -> color.name().toUpperCase(Locale.ROOT)).distinct().count() != layout.style().colors().size()))
                throw bad("采集模板的颜色名称不能重复");
            if (profiles.isEmpty()) throw bad("请在采集模板填写上架资料");
            var complete = profiles.stream().filter(profile -> profile.missing().isEmpty()).toList();
            if (complete.isEmpty()) profiles.getFirst().requireComplete();
            String configured = "";
            for (var profile : complete) {
                configured = listingTemplates.configuredPrintDescription(user.organizationId(), templateId, profile.platform());
                if (!configured.isEmpty()) {
                    primary = profile;
                    break;
                }
            }
            if (primary == null) throw bad("请在采集模板保存对应平台的详情文案和包裹规格");
            description = configured;
        } else {
            description = ProductListingTemplateService.sourceDescription(source, json);
        }
        if (multi) {
            var labels = new HashSet<String>();
            for (var layout : layouts) {
                for (var color : layout.style().colors()) {
                    String label = PrintComposition.option(layout.style(), color);
                    if (!labels.add(label.toUpperCase(Locale.ROOT))) throw bad("版型和颜色组合名称重复：" + label);
                }
            }
        }
        var options = layouts.stream().flatMap(layout -> layout.sizesByColor().entrySet().stream()).toList();
        boolean hasSizes = options.stream().anyMatch(entry -> !entry.getValue().isEmpty());
        if (templateOnly && hasSizes) {
            for (var layout : layouts) {
                if (layout.sizesByColor().values().stream().allMatch(List::isEmpty)) continue;
                var unconfigured = layout.sizesByColor().entrySet().stream().filter(entry -> entry.getValue().isEmpty())
                        .map(entry -> entry.getKey().name()).toList();
                if (!unconfigured.isEmpty()) throw bad("请在采集模板为这些颜色配置尺码：" + String.join("、", unconfigured));
            }
        }
        int skuCount = templateOnly ? options.stream().mapToInt(entry -> Math.max(entry.getValue().size(), 1)).sum()
                : sourceSkus.size();
        if (templateOnly && skuCount > 500) throw bad("颜色与尺码组合不能超过 500 个 SKU");
        String title = templateOnly
                ? (primary.title().isBlank() ? template.name() : primary.title()) : source.getTitle();
        BigDecimal priceMin = templateOnly ? primary.price()
                : sourceSkus.stream().map(ProductCaptureSku::getPrice).min(Comparator.naturalOrder()).orElseThrow();
        BigDecimal priceMax = templateOnly ? primary.price()
                : sourceSkus.stream().map(ProductCaptureSku::getPrice).max(Comparator.naturalOrder()).orElseThrow();
        // The explicit and legacy representations of the same front-only request must recover the same draft.
        boolean standardFront = layouts.stream().allMatch(layout -> layout.sides() == null ||
                (layout.sides().backResultId() == null && settings.resultId().equals(layout.sides().frontResultId())));
        Object layoutIdentity;
        if (!standardFront) {
            layoutIdentity = layouts.stream().map(layout -> List.of(layout.style().id(), layout.sides(),
                    CommerceImageArchive.sha(layout.png()), layout.backPng() == null ? "" : CommerceImageArchive.sha(layout.backPng()))).toList();
        } else {
            layoutIdentity = template.variants().size() == 1 ? first.hash()
                    : layouts.stream().map(layout -> List.of(layout.style().id(), layout.hash())).toList();
        }
        String org = user.organizationId();
        String hash = CommerceImageArchive.sha(json.writeValueAsBytes(List.of(
                templateOnly ? "template-listing" : "source-specs", user.userId(), sourceId, source.getId(), source.getVersion(), settings.resultId(), templateId,
                template.version(), layoutIdentity, SKU_ORDER)));
        String key = KEY_PREFIX + hash;
        ProductCapture existing = captureMapper.selectOne(query(org, key));
        if (existing != null) {
            return draftView(existing, CommercePublicationDrafts.PREFIX + archive.store(org, first.cover()).storageKey());
        }

        var archived = layouts.stream().map(layout -> archive.store(org, layout.cover())).toList();
        String url = CommercePublicationDrafts.PREFIX + archived.getFirst().storageKey();
        var normalized = new LinkedHashMap<String, Object>(templateOnly ? Map.of() : sourceDetail.normalizedData());
        normalized.remove("images");
        normalized.remove("skus");
        normalized.remove("listingTemplate");
        normalized.put("title", title);
        normalized.put("description", description);
        normalized.put("originalDescription", description);
        normalized.put("priceMin", priceMin);
        normalized.put("priceMax", priceMax);
        normalized.put("imageCompleteness", Map.of("complete", true, "expectedCount", layouts.size(), "capturedCount", layouts.size(),
                "requiredSkuImageCount", layouts.size(), "coveredSkuImageCount", layouts.size(), "issues", List.of()));
        if (templateOnly) normalized.put("skuCompleteness", Map.of("complete", true, "hasVariants", true,
                "expectedCount", skuCount, "capturedCount", skuCount, "variantDimensionCount", hasSizes ? 2 : 1));
        var measurements = layouts.stream().flatMap(layout -> measurementLines(layout.sizesByColor()).stream()
                .map(line -> multi ? layout.style().name() + " · " + line : line)).toList();
        var patterns = layouts.stream().map(layout -> naming.printCompositionCode(org, settings.resultId(), layout.hash())).toList();
        var pattern = patterns.getFirst();
        String skuStyle = style.isEmpty() ? pattern.style() : style;
        var attributes = sourceSkus.stream()
                .map(sku -> json.readValue(sku.getAttributesJson(), new TypeReference<Map<String, Object>>() {}))
                .toList();
        var sourceColors = attributes.stream().map(row -> sourceColor(ProductSkuNaming.dimension(row, true), colors)).toList();
        var colorKeys = new HashSet<String>();
        colors.forEach(color -> colorKeys.add(templateColorKey(color)));
        sourceColors.forEach(color -> colorKeys.add(color.key()));
        var suffixes = new ProductPrintSkuSuffixes(pattern.suffix(), Map.of()).withColors(colorKeys);
        boolean sharedColorImage = !templateOnly && attributes.stream()
                .map(row -> ProductSkuNaming.dimension(row, true)).distinct().count() > 1;
        var raw = new LinkedHashMap<String, Object>(Map.of(TEMPLATE_KEY, templateId, MEASUREMENT_KEY, measurements,
                SKU_SUFFIX_KEY, pattern.suffix(), "printSkuOrder", SKU_ORDER, SHARED_IMAGE_KEY, sharedColorImage,
                "printCaptureId", sourceId, "printResultId", settings.resultId()));
        String blankBack = Objects.requireNonNullElse(first.backBaseImageId(), Objects.toString(first.baseImageId(), ""));
        if (!blankBack.isEmpty()) raw.put(BLANK_STYLE_IMAGE, blankBack);
        if (settings.printSides() != null) {
            var sides = new ArrayList<PrintSideLayout>();
            for (int i = 0; i < layouts.size(); i++) {
                var layout = layouts.get(i);
                String cover = archived.get(i).storageKey();
                boolean paired = layout.backPng() != null;
                sides.add(new PrintSideLayout(layout.style().id(), layout.sides().frontResultId(), layout.sides().backResultId(),
                        paired ? archive.store(org, layout.png()).storageKey() : cover,
                        paired ? archive.store(org, layout.backPng()).storageKey() : null,
                        layout.baseImageId(), layout.backBaseImageId(), paired ? cover : null));
            }
            raw.put(PrintSideLayout.FIELD, sides);
        }
        raw.put(ProductPrintSkuSuffixes.FIELD, suffixes.byColor());
        var compositions = new ArrayList<PrintComposition>();
        if (multi) {
            for (int i = 0; i < layouts.size(); i++)
                compositions.add(new PrintComposition(layouts.get(i).style(), archived.get(i).storageKey(), patterns.get(i).suffix()));
            raw.put(PrintComposition.FIELD, compositions);
        }
        if (templateOnly) {
            if (!"UPLOAD".equals(source.getSourcePlatform()) && source.getTitle() != null && !source.getTitle().isBlank())
                raw.put("printSourceTitle", source.getTitle());
            raw.put(ProductPrintListingProfile.PROFILES, profiles);
            raw.put(ProductPrintListingProfile.STYLE, new ProductCaptureTemplateService.VariantView(variant.id(), variant.name(),
                    null, null, null, colors, style, sizes));
        }
        var draft = new ProductCapture(org, user.userId(), key, hash, source.getSourcePlatform(),
                source.getSourceUrl(), source.getSourceShopId(), source.getSourceProductId(), title, description,
                source.getCategoryName(),
                templateOnly ? primary.brandName() : source.getBrandName(),
                templateOnly ? primary.currency() : source.getCurrency(), priceMin, priceMax,
                json.writeValueAsString(normalized), json.writeValueAsString(raw));
        draft.assignModule(CommerceModule.CAPTURE);
        draft.imagesReady();
        try {
            captureMapper.insert(draft);
        } catch (DuplicateKeyException duplicate) {
            var winner = captureMapper.selectOne(query(org, key).last("FOR UPDATE"));
            if (winner == null) throw duplicate;
            return draftView(winner, url);
        }
        int skuIndex = 0;
        var used = new HashSet<String>();
        var usedOptionSuffixes = new HashSet<String>();
        for (int i = 0; i < layouts.size(); i++) {
            var layout = layouts.get(i);
            var asset = archived.get(i);
            String layoutUrl = CommercePublicationDrafts.PREFIX + asset.storageKey();
            String original = layoutUrl + (multi ? "?original&variant=" + layout.style().id() : "?original");
            var imageData = new LinkedHashMap<String, String>();
            imageData.put("commerceStorageKey", asset.storageKey());
            if (multi) imageData.put("printVariantId", layout.style().id());
            var main = new ProductCaptureImage(org, draft.getId(), original, "MAIN", multi ? layout.style().name() : title,
                    i, asset.mimeType(), json.writeValueAsString(imageData));
            main.processed(layoutUrl);
            imageMapper.insert(main);
            if (templateOnly) {
                var layoutSuffixes = multi ? new ProductPrintSkuSuffixes(patterns.get(i).suffix(), Map.of())
                        .withColors(layout.style().colors().stream().map(ProductPrintProductionService::templateColorKey).toList())
                        .reserveOptions(usedOptionSuffixes) : suffixes;
                skuIndex = insertTemplateSkus(draft, layout, primary, layoutSuffixes, original, used, skuIndex, multi, hasSizes);
            }
        }
        if (templateOnly) return draftView(draft, url);
        String originalUrl = url + "?original";
        for (int i = 0; i < skuCount; i++) {
            var sourceSku = sourceSkus.get(i);
            var color = sourceColors.get(i);
            String sizeName = ProductSkuNaming.dimension(attributes.get(i), false);
            String suffix = suffixes.byColor().get(color.key());
            String sizeCode = sizes.stream().filter(size -> sizeName.equalsIgnoreCase(size.name()))
                    .map(ProductCaptureTemplateService.Size::sizeCode).findFirst().orElseGet(() -> ProductPrintImagePlan.sizeToken(sizeName));
            String sku = String.join("-", skuStyle, color.code(), sizeCode, suffix);
            if (!used.add(sku)) {
                // Other source dimensions can distinguish combinations with the same color and size.
                String variantCode = CommerceImageArchive.sha(sourceSku.getSkuKey().getBytes(StandardCharsets.UTF_8))
                        .substring(0, 8).toUpperCase(Locale.ROOT);
                sku = String.join("-", skuStyle, color.code(), sizeCode.substring(0, Math.min(sizeCode.length(), 8)) + variantCode, suffix);
                if (!used.add(sku)) throw bad("原商品规格编码重复，请重新采集。");
            }
            skuMapper.insert(new ProductCaptureSku(org, draft.getId(), sku, sourceSku.getExternalSkuId(), sku,
                    sourceSku.getVariationName(), sourceSku.getPrice(), sourceSku.getOriginalPrice(),
                    Objects.requireNonNullElse(sourceSku.getStock(), DEFAULT_STOCK), originalUrl, "COMMERCE_GENERATED",
                    sourceSku.getAttributesJson(), sourceSku.getSourceJson(), i));
        }
        return draftView(draft, url);
    }

    private Draft draftView(ProductCapture capture, String url) {
        var skus = skuMapper.selectPrintDraftSkus(capture.getOrganizationId(), capture.getId()).stream()
                .map(sku -> ProductPrintImagePlan.variant(sku, json))
                .map(variant -> new ProductPublishWorkflowService.PrintSkuView(variant.sku(), variant.color(), variant.size()))
                .toList();
        return new Draft(capture.getId(), capture.getTitle(), capture.getStatus(), url, skus.size(), skus);
    }

    private int insertTemplateSkus(ProductCapture draft, PrintLayout layout, ProductPrintListingProfile profile,
                                   ProductPrintSkuSuffixes suffixes, String imageUrl, HashSet<String> used, int index, boolean multi, boolean hasSizes) {
        String style = layout.style().styleCode();
        for (var entry : layout.sizesByColor().entrySet()) {
            var color = entry.getKey();
            String suffix = suffixes.forColor(color.colorCode(), color.name());
            var sizes = entry.getValue();
            var choices = sizes.isEmpty() ? java.util.Collections.<ProductCaptureTemplateService.Size>singletonList(null) : sizes;
            for (var size : choices) {
                var attributes = new LinkedHashMap<String, Object>();
                if (multi) attributes.put("Style", PrintComposition.option(layout.style(), color));
                else attributes.put("Color", color.name());
                String sizeCode = "NOSIZE";
                if (size != null) {
                    String standard = ProductPrintImagePlan.standardSize(size.name());
                    sizeCode = standard.isEmpty() ? size.sizeCode() : standard;
                    attributes.put("Size", standard.isEmpty() ? size.name() : standard);
                } else if (hasSizes) {
                    attributes.put("Size", "One Size");
                }
                String sku = String.join("-", style, color.colorCode(), sizeCode, suffix);
                if (!used.add(sku)) throw bad("采集模板的尺码编码重复，请检查尺码");
                skuMapper.insert(new ProductCaptureSku(draft.getOrganizationId(), draft.getId(), sku, sku, sku,
                        String.join(" · ", attributes.values().stream().map(Object::toString).toList()),
                        profile.price(), profile.price(), profile.stock(), imageUrl, "COMMERCE_GENERATED",
                        json.writeValueAsString(attributes), "{}", index++));
            }
        }
        return index;
    }

    record PrintComposition(ProductCaptureTemplateService.VariantView style, String storageKey, String skuSuffix) {
        static final String FIELD = "printCompositions";

        static String option(ProductCaptureTemplateService.VariantView style, ProductCaptureTemplateService.Color color) {
            return style.name() + " · " + color.name();
        }

        static void validateOptionLength(ProductCapture capture, ObjectMapper json, String platform) {
            int max = "SHOPEE".equals(platform) ? 20 : 50;
            for (var composition : read(capture, json)) {
                for (var color : composition.style().colors()) {
                    String label = option(composition.style(), color);
                    if (label.length() > max)
                        throw bad(platform + " 的规格选项最多 " + max + " 个字符，请缩短版型或颜色名称：" + label);
                }
            }
        }

        static List<PrintComposition> read(ProductCapture capture, ObjectMapper json) {
            if (templateId(capture, json).isEmpty()) return List.of();
            var value = json.readTree(capture.getRawData()).get(FIELD);
            return value == null ? List.of() : json.convertValue(value, new TypeReference<List<PrintComposition>>() {});
        }
    }

    record PrintSideLayout(String variantId, String frontResultId, String backResultId, String frontStorageKey,
                           String backStorageKey, String frontImageId, String backImageId, String pairedStorageKey) {
        static final String FIELD = "printSideLayouts";

        static List<PrintSideLayout> read(ProductCapture capture, ObjectMapper json) {
            if (templateId(capture, json).isEmpty()) return List.of();
            var value = json.readTree(capture.getRawData()).get(FIELD);
            return value == null ? List.of() : json.convertValue(value, new TypeReference<List<PrintSideLayout>>() {});
        }
    }

    private record SideInput(SideSelection selection, MultipartFile back) {
        static Map<String, SideInput> byVariant(Settings settings, List<String> ids, List<MultipartFile> backs, Set<String> available) {
            if (settings.printSides() == null) {
                if (!backs.isEmpty()) throw bad("请先选择背面印花");
                return Map.of();
            }
            var result = new LinkedHashMap<String, SideInput>();
            if (settings.printSides().size() != ids.size()) throw bad("请为每个选中的版型确认印花面");
            int backIndex = 0;
            boolean primarySelected = false;
            for (var item : settings.printSides()) {
                if (item == null || !ids.contains(item.variantId()) || result.containsKey(item.variantId())) throw bad("印花面的版型选择无效");
                String front = item.frontResultId(), back = item.backResultId();
                if (front == null && back == null) throw bad("请至少选择一面的印花");
                if ((front != null && !available.contains(front)) || (back != null && !available.contains(back)))
                    throw bad("所选正面或背面印花不属于当前商品的可用提取结果");
                if (back != null && backIndex >= backs.size()) throw bad("请提交对应的背面套版图");
                result.put(item.variantId(), new SideInput(item, back == null ? null : backs.get(backIndex++)));
                primarySelected |= settings.resultId().equals(front) || settings.resultId().equals(back);
            }
            if (backIndex != backs.size()) throw bad("背面套版图与印花配置数量不一致");
            if (!primarySelected) throw bad("主印花必须属于已选版型的正面或背面");
            return result;
        }
    }

    private record PrintLayout(ProductCaptureTemplateService.VariantView style, String baseImageId, String backBaseImageId,
                               SideSelection sides, byte[] png, byte[] backPng, byte[] cover, String hash,
                               Map<ProductCaptureTemplateService.Color, List<ProductCaptureTemplateService.Size>> sizesByColor) {
        static List<PrintLayout> select(List<ProductCaptureTemplateService.VariantView> variants, Settings settings,
                                        List<MultipartFile> images, List<MultipartFile> backs, Set<String> available) {
            if (variants.isEmpty()) throw bad("请先在模板中保存版型");
            var ids = settings.variantIds();
            if (ids == null && variants.size() == 1) ids = List.of(variants.getFirst().id());
            if (ids == null || ids.isEmpty() || images == null || ids.size() != images.size()
                    || ids.size() > variants.size() || new HashSet<>(ids).size() != ids.size())
                throw bad("请为每个选中的版型提交一张对应的套版图");
            var sides = SideInput.byVariant(settings, ids, backs, available);
            var files = new LinkedHashMap<String, MultipartFile>();
            for (int i = 0; i < ids.size(); i++) files.put(ids.get(i), images.get(i));
            var selected = new ArrayList<PrintLayout>();
            for (var variant : variants) {
                if (!files.containsKey(variant.id())) continue;
                byte[] png = imageBytes(files.remove(variant.id()));
                var input = sides.get(variant.id());
                byte[] back = null;
                if (input != null && input.selection().backResultId() != null) {
                    if (variant.backImageId() == null) throw bad("请先为“" + variant.name() + "”上传背面底图");
                    back = imageBytes(input.back());
                }
                byte[] cover = back == null ? png : ProductPrintFaceSheet.compose(png, back);
                var sizes = ProductCaptureTemplateService.normalizeSizes(variant.sizes(), true);
                var choices = new LinkedHashMap<ProductCaptureTemplateService.Color, List<ProductCaptureTemplateService.Size>>();
                for (var color : variant.colors()) choices.put(color, color.sizes() == null ? sizes
                        : ProductCaptureTemplateService.normalizeSizes(color.sizes(), true));
                var snapshot = new ProductCaptureTemplateService.VariantView(variant.id(), variant.name(), null, null, null,
                        variant.colors(), ProductPublicationSkuNaming.style(variant.styleCode()), sizes);
                selected.add(new PrintLayout(snapshot, variant.imageId(), variant.backImageId(), input == null ? null : input.selection(),
                        png, back, cover, CommerceImageArchive.sha(cover), choices));
            }
            if (!files.isEmpty()) throw bad("选中的版型已更改，请刷新模板后重试");
            return List.copyOf(selected);
        }
    }

    static String templateColorCode(ProductCaptureTemplateService.Color color) {
        String code = color.colorCode();
        return code == null || code.isBlank() ? ProductSkuNaming.color(color.name()) : code;
    }

    static String templateColorKey(ProductCaptureTemplateService.Color color) {
        String code = templateColorCode(color);
        return (color.colorCode() == null || color.colorCode().isBlank()) && !ProductSkuNaming.knownColor(color.name())
                ? ProductPrintSkuSuffixes.labelKey(code, color.name()) : code;
    }

    private record SourceColor(String code, String key) {}

    private static SourceColor sourceColor(String label, List<ProductCaptureTemplateService.Color> colors) {
        for (var color : colors) {
            if (label.equalsIgnoreCase(color.name()) && color.colorCode() != null
                    && color.colorCode().matches("[A-Z0-9]{1,16}"))
                return new SourceColor(color.colorCode(), color.colorCode());
        }
        String code = ProductSkuNaming.color(label);
        // Unknown source colors can share "UNK". A template can also use a known code
        // for a different fabric. Keep the existing code segment and distinguish the tails.
        boolean reserved = colors.stream().anyMatch(color -> code.equals(color.colorCode())
                && !code.equals(ProductSkuNaming.color(color.name())));
        String key = !reserved && (label.isBlank() || ProductSkuNaming.knownColor(label))
                ? code : ProductPrintSkuSuffixes.labelKey(code, label);
        return new SourceColor(code, key);
    }

    private static List<String> measurementLines(
            Map<ProductCaptureTemplateService.Color, List<ProductCaptureTemplateService.Size>> sizesByColor) {
        var linesByColor = new LinkedHashMap<String, List<String>>();
        sizesByColor.forEach((color, sizes) -> linesByColor.put(color.name(), sizes.stream()
                .map(ProductPrintProductionService::measurementLine).filter(line -> !line.isEmpty()).toList()));
        if (linesByColor.isEmpty()) return List.of();
        if (linesByColor.values().stream().distinct().count() == 1) return linesByColor.firstEntry().getValue();
        return linesByColor.entrySet().stream().flatMap(entry -> entry.getValue().stream()
                .map(line -> entry.getKey() + " · " + line)).toList();
    }

    private static String measurementLine(ProductCaptureTemplateService.Size size) {
        var values = new LinkedHashMap<String, BigDecimal>();
        values.put("Chest", size.chestCm());
        values.put("Length", size.lengthCm());
        values.put("Shoulder", size.shoulderCm());
        values.put("Sleeve", size.sleeveCm());
        var parts = values.entrySet().stream().filter(entry -> entry.getValue() != null)
                .map(entry -> entry.getKey() + " " + entry.getValue().toPlainString() + " cm").toList();
        return parts.isEmpty() ? "" : size.name() + "  " + String.join(" / ", parts);
    }

    public static boolean directListing(Map<String, Object> request) {
        return Boolean.TRUE.equals(request.get(DIRECT_LISTING));
    }

    static String templateId(ProductCapture capture, ObjectMapper json) {
        if (capture.getIdempotencyKey() == null || !capture.getIdempotencyKey().startsWith(KEY_PREFIX)) return "";
        var raw = json.readTree(Objects.toString(capture.getRawData(), "{}"));
        return raw.path(TEMPLATE_KEY).asText("");
    }

    public static String skuSuffix(ProductCapture capture, ObjectMapper json) {
        return templateId(capture, json).isEmpty() ? "" : json.readTree(capture.getRawData()).path(SKU_SUFFIX_KEY).asText("");
    }

    static boolean styleFirstSku(ProductCapture capture, ObjectMapper json) {
        return SKU_ORDER.equals(json.readTree(capture.getRawData()).path("printSkuOrder").asText(""));
    }

    public static boolean sharedColorImage(ProductCapture capture, ObjectMapper json) {
        return !templateId(capture, json).isEmpty() && json.readTree(capture.getRawData()).path(SHARED_IMAGE_KEY).asBoolean(false);
    }

    public static List<String> sizeMeasurements(ProductCapture capture, ObjectMapper json) {
        if (templateId(capture, json).isEmpty()) return List.of();
        var lines = json.readTree(capture.getRawData()).path(MEASUREMENT_KEY);
        if (!lines.isArray()) return List.of();
        var result = new ArrayList<String>();
        lines.forEach(line -> { if (line.isString()) result.add(line.asText()); });
        return List.copyOf(result);
    }

    private static LambdaQueryWrapper<ProductCapture> query(String organization, String key) {
        return new LambdaQueryWrapper<ProductCapture>()
                .eq(ProductCapture::getOrganizationId, organization)
                .eq(ProductCapture::getIdempotencyKey, key);
    }

    private static byte[] imageBytes(MultipartFile image) {
        if (image == null || image.getSize() > 8 * 1024 * 1024) throw bad("套版图片最大为 8 MiB");
        try {
            byte[] bytes = image.getBytes();
            if (bytes.length < 12 || bytes[0] != (byte) 0x89 || bytes[1] != 'P' || bytes[2] != 'N' || bytes[3] != 'G') {
                throw bad("套版图片须为 PNG");
            }
            int[] size = ProductCaptureTemplateService.dimensions(bytes);
            if (Math.max(size[0], size[1]) > 2048) throw bad("套版图片最长边须在 2048 像素以内");
            return bytes;
        } catch (IOException invalid) {
            throw bad("套版图片读取失败，请重新导出");
        }
    }

    private static BusinessException bad(String message) {
        return new BusinessException(HttpStatus.BAD_REQUEST, message);
    }
}
