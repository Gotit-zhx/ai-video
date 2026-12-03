package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import com.yingdao.aicommerce.product.domain.ProductCaptureSku;
import tools.jackson.core.type.TypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import java.util.*;

@Service
public class ProductMainImageAssets {
    public static final String TEMPLATE_COLOR_IMAGE = "PRINT_TEMPLATE";
    private final JdbcTemplate db;
    private final CommerceImageArchive archive;
    private final ObjectMapper json;
    private final ProductMainImageTemplateService templates;
    public ProductMainImageAssets(JdbcTemplate db, CommerceImageArchive archive, ObjectMapper json, ProductMainImageTemplateService templates) {
        this.db = db; this.archive = archive; this.json = json; this.templates = templates;
    }

    /** Null means opt-out; a selected but incomplete style must never fall back to original images. */
    public List<ProductCaptureImage> gallery(ProductCapture capture, Map<String, Object> request) {
        if (ProductPrintProductionService.directListing(request)) return printGallery(capture, request);
        String template = ProductMainImageStylePolicy.templateId(request);
        if (template == null) return null;
        String key = Objects.toString(request.get("idempotencyKey"), "");
        if (!key.matches("wf-[a-f0-9-]{36}-publish")) throw conflict("风格主图必须通过已保存的一键上传任务发布");
        String workflowId = key.substring(3, key.length() - 8);
        var workflows = db.queryForList("SELECT request_json FROM product_publish_workflows WHERE id=? AND organization_id=? AND capture_id=?",
                workflowId, capture.getOrganizationId(), capture.getId());
        if (workflows.size() != 1) throw conflict("风格主图工作流不属于当前商品");
        var saved = json.readTree((String) workflows.getFirst().get("request_json"));
        if (!template.equals(saved.path(ProductMainImageStylePolicy.TEMPLATE).asText())) throw conflict("风格主图模板与上传任务不一致");
        var slots = json.convertValue(templates.current(template, capture.getOrganizationId()).get("images"),
                new tools.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});
        var jobs = db.queryForList("SELECT * FROM product_main_image_jobs WHERE workflow_id=? AND organization_id=? AND capture_id=? ORDER BY sort_order",
                workflowId, capture.getOrganizationId(), capture.getId());
        var rows = jobsInCurrentOrder(slots, jobs, json);
        if (rows.size() != slots.size() || rows.stream().anyMatch(row -> !"READY".equals(row.get("status"))))
            throw new TemplateChanged();
        var ordered = rows.stream().sorted(Comparator.<Map<String, Object>, Boolean>comparing(row -> {
            var slot = slots.get(((Number) row.get("sort_order")).intValue());
            var analysis = json.convertValue(slot.get("analysis"), new tools.jackson.core.type.TypeReference<Map<String, Object>>() {});
            return ProductMainImageStylePolicy.preservesOriginal(analysis);
        }).thenComparingInt(row -> ((Number) row.get("sort_order")).intValue())).toList();
        return java.util.stream.IntStream.range(0, ordered.size()).mapToObj(position -> {
            var row = ordered.get(position);
            var slot = slots.get(((Number) row.get("sort_order")).intValue());
            var analysis = json.convertValue(slot.get("analysis"), new tools.jackson.core.type.TypeReference<Map<String, Object>>() {});
            if (ProductMainImageStylePolicy.preservesOriginal(analysis)) {
                var review = json.readTree(Objects.toString(row.get("review_json"), "{}"));
                String original = (String) slot.get("storageKey");
                if (!ProductMainImageStylePolicy.PRESERVE_ORIGINAL.equals(review.path("mode").asText())
                        || !original.equals(row.get("storage_key")) || !original.equals(row.get("reference_key"))
                        || !original.equals(row.get("source_key")))
                    throw conflict("原样保留图片与当前模板原图不一致");
            }
            var reference = archive.read(capture.getOrganizationId(), (String) row.get("storage_key"));
            String url = ProductMainImageStylePolicy.PREFIX + row.get("id");
            var image = new ProductCaptureImage(capture.getOrganizationId(), capture.getId(), url + "?original", "MAIN",
                    "风格主图", position, reference.mimeType(), "{}");
            image.processed(url);
            return image;
        }).toList();
    }

    /** A slot fingerprint includes its template image ID, reference and prompt. Its visible position may change after deletion. */
    static List<Map<String, Object>> jobsInCurrentOrder(List<Map<String, Object>> slots, List<Map<String, Object>> jobs, ObjectMapper json) {
        var byFingerprint = new HashMap<Object, Map<String, Object>>();
        for (var job : jobs) byFingerprint.putIfAbsent(job.get("template_fingerprint"), job);
        var ordered = new ArrayList<Map<String, Object>>();
        for (int position = 0; position < slots.size(); position++) {
            var job = byFingerprint.get(ProductMainImageStylePolicy.fingerprint(slots.get(position), json));
            if (job != null) {
                var current = new LinkedHashMap<>(job);
                current.put("sort_order", position);
                ordered.add(current);
            }
        }
        return ordered;
    }

    private List<ProductCaptureImage> printGallery(ProductCapture capture, Map<String, Object> request) {
        String key = Objects.toString(request.get("idempotencyKey"), "");
        if (!key.matches("wf-[a-f0-9-]{36}-publish") || ProductPrintProductionService.templateId(capture, json).isEmpty())
            throw conflict("请通过套版上架任务提交商品");
        String workflowId = key.substring(3, key.length() - 8);
        var workflows = db.queryForList("""
                SELECT request_json FROM product_publish_workflows WHERE id=? AND organization_id=? AND capture_id=?
                AND shop_id=? AND destination_platform=?
                """, workflowId, capture.getOrganizationId(), capture.getId(), request.get("shopId"), request.get("destinationPlatform"));
        if (workflows.size() != 1) throw conflict("套版上架任务与目标店铺不一致");
        var saved = json.readTree((String) workflows.getFirst().get("request_json"));
        if (!saved.path(ProductPrintProductionService.DIRECT_LISTING).asBoolean(false))
            throw conflict("套版上架任务未确认");
        if (saved.hasNonNull(ProductPrintImagePlan.SNAPSHOT)) {
            var plan = json.treeToValue(saved.get(ProductPrintImagePlan.SNAPSHOT), ProductPrintImagePlan.class);
            return java.util.stream.IntStream.range(0, plan.slots().size()).mapToObj(index -> {
                var slot = plan.slots().get(index);
                return printImage(capture, plan.jobId(capture, index, json), index, slot.label(), slot.variants());
            }).toList();
        }
        String id = ProductMainImageStyleService.printCompositionId(capture.getOrganizationId(), capture.getId());
        return List.of(printImage(capture, id, 0, "印花套版成品", List.of()));
    }

    private ProductCaptureImage printImage(ProductCapture capture, String id, int index, String label, List<ProductPrintImagePlan.Variant> variants) {
        var reference = read(capture.getOrganizationId(), capture.getId(), id);
        String url = ProductMainImageStylePolicy.PREFIX + id;
        var image = new ProductCaptureImage(capture.getOrganizationId(), capture.getId(), url + "?original",
                variants.isEmpty() ? "MAIN" : "VARIANT", label, index, reference.mimeType(),
                variants.isEmpty() ? "{}" : json.writeValueAsString(Map.of("printVariants", variants)));
        image.processed(url);
        return image;
    }

    public List<ProductCaptureSku> assignPrintColorImages(List<ProductCaptureSku> skus, List<ProductCaptureImage> images) {
        var byKey = new HashMap<String, ProductCaptureSku>();
        skus.forEach(sku -> byKey.put(sku.getSkuKey(), sku));
        var output = new ArrayList<ProductCaptureSku>();
        for (var image : images) {
            if (!"VARIANT".equals(image.getRoleName())) continue;
            var variants = json.convertValue(json.readTree(image.getSourceJson()).get("printVariants"),
                    new TypeReference<List<ProductPrintImagePlan.Variant>>() {});
            for (var variant : variants) {
                var sku = byKey.get(variant.offerKey());
                if (sku == null) throw conflict("销售规格已修改，请重新准备上架任务");
                boolean configured = variant.attributes() != null;
                output.add(sku.forPublication(variant.key(), configured ? variant.sku() : sku.getSellerSku(), image.getProcessedUrl(),
                        configured ? TEMPLATE_COLOR_IMAGE : sku.getImageSource(),
                        configured ? json.writeValueAsString(variant.attributes()) : sku.getAttributesJson()));
            }
        }
        return output.isEmpty() ? skus : List.copyOf(output);
    }

    /** Check again after media staging, outside the publishing transaction's earlier read view. */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, readOnly = true)
    public void verifyCurrentGallery(ProductCapture capture, Map<String, Object> request, List<ProductCaptureImage> staged) {
        if (!ProductPrintProductionService.directListing(request) && ProductMainImageStylePolicy.templateId(request) == null) return;
        var current = gallery(capture, request);
        if (staged == null || !current.stream().map(ProductCaptureImage::getProcessedUrl).toList()
                .equals(staged.stream().map(ProductCaptureImage::getProcessedUrl).toList())) throw new TemplateChanged();
    }

    public CommerceDesignImageGateway.Reference read(String org, String capture, String id) {
        var rows = db.queryForList("SELECT storage_key FROM product_main_image_jobs WHERE id=? AND organization_id=? AND capture_id=? AND status='READY'", id, org, capture);
        if (rows.size() != 1) throw new BusinessException(HttpStatus.NOT_FOUND, "风格主图不存在或尚未就绪");
        return archive.read(org, (String) rows.getFirst().get("storage_key"));
    }
    public CommerceDesignImageGateway.Reference preview(String org, String id) {
        var rows = db.queryForList("SELECT capture_id FROM product_main_image_jobs WHERE id=? AND organization_id=? AND status='READY'", id, org);
        if (rows.size() != 1) throw new BusinessException(HttpStatus.NOT_FOUND, "风格主图不存在或尚未就绪");
        return read(org, (String) rows.getFirst().get("capture_id"), id);
    }
    private static BusinessException conflict(String message) { return new BusinessException(HttpStatus.CONFLICT, message); }
    public static final class TemplateChanged extends BusinessException {
        public TemplateChanged() { super(HttpStatus.SERVICE_UNAVAILABLE, "风格模板已修改，正在按当前模板补齐主图"); }
    }
}
