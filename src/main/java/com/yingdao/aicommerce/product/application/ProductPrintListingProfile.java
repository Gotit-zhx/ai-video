package com.yingdao.aicommerce.product.application;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.product.domain.ProductCaptureSku;
import org.springframework.http.HttpStatus;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/** Listing facts entered on a V2 style template and frozen for each target shop. */
public record ProductPrintListingProfile(String platform, String region, String title, BigDecimal price,
                                         Integer stock, String categoryId, String brandId, String brandName,
                                         List<Attribute> attributes,
                                         @JsonInclude(JsonInclude.Include.NON_EMPTY)
                                         String material,
                                         @JsonInclude(JsonInclude.Include.NON_NULL)
                                         Map<String, String> fixedAttributes) {
    public ProductPrintListingProfile(String platform, String region, String title, BigDecimal price,
                                      Integer stock, String categoryId, String brandId, String brandName,
                                      List<Attribute> attributes, String material) {
        this(platform, region, title, price, stock, categoryId, brandId, brandName, attributes, material, null);
    }

    public ProductPrintListingProfile(String platform, String region, String title, BigDecimal price,
                                      Integer stock, String categoryId, String brandId, String brandName,
                                      List<Attribute> attributes) {
        this(platform, region, title, price, stock, categoryId, brandId, brandName, attributes, null);
    }

    ProductPrintListingProfile withMaterial(String value) {
        return new ProductPrintListingProfile(platform, region, title, price, stock, categoryId, brandId, brandName, attributes, value);
    }

    static Map<String, String> normalizeFixedAttributes(Map<String, String> input) {
        if (input == null || input.isEmpty()) return Map.of();
        var values = new TreeMap<String, String>();
        for (var entry : input.entrySet()) {
            String key = entry.getKey();
            if (key == null || !ProductFixedAttributeNames.labels().containsKey(key)) throw bad("模板商品属性名称无效");
            String value = text(entry.getValue(), 128, "商品属性");
            // An explicit empty material clears the legacy per-site material on subsequent saves, too.
            if (!value.isEmpty() || "material".equals(key)) values.put(key, value);
        }
        return Collections.unmodifiableMap(values);
    }

    ProductPrintListingProfile withTemplateAttributes(Map<String, String> fixed) {
        if (fixed == null) fixed = Map.of();
        return new ProductPrintListingProfile(platform, region, title, price, stock, categoryId, brandId, brandName,
                attributes, fixed.getOrDefault("material", material), fixed);
    }

    /** New print drafts freeze even an empty selection. Older jobs retain their existing resolution rules. */
    public static boolean hasFixedAttributes(Map<String, Object> request) {
        return request.get(SNAPSHOT) instanceof Map<?, ?> profile && profile.get("fixedAttributes") instanceof Map<?, ?>;
    }

    public static Map<String, String> fixedAttributes(Map<String, Object> request) {
        if (!(request.get(SNAPSHOT) instanceof Map<?, ?> profile)
                || !(profile.get("fixedAttributes") instanceof Map<?, ?> fixed)) return Map.of();
        var values = new LinkedHashMap<String, String>();
        fixed.forEach((key, value) -> {
            if (key instanceof String name && ProductFixedAttributeNames.labels().containsKey(name) && value instanceof String text && !text.isBlank())
                values.put(name, text);
        });
        return Collections.unmodifiableMap(values);
    }

    static final String PROFILES = "printListingProfiles";
    static final String STYLE = "printListingStyle";
    static final String SNAPSHOT = "printListingProfile";

    public record Attribute(String id, List<Value> values) {}
    public record Value(String id, String name) {}

    String currency() { return PublishExchangeRates.currency(region); }

    static List<ProductPrintListingProfile> normalize(List<ProductPrintListingProfile> profiles) {
        if (profiles == null || profiles.isEmpty()) return List.of();
        if (profiles.size() > 32) throw bad("最多可配置 32 个平台站点");
        var seen = new HashSet<String>();
        var result = new ArrayList<ProductPrintListingProfile>();
        for (var profile : profiles) {
            if (profile == null) throw bad("上架资料无效");
            String platform = text(profile.platform(), 16, "平台").toUpperCase(Locale.ROOT);
            if (!List.of("SHOPEE", "TIKTOK_SHOP").contains(platform)) throw bad("请选择上架平台");
            String region = text(profile.region(), 2, "站点").toUpperCase(Locale.ROOT);
            PublishExchangeRates.currency(region);
            if (!seen.add(platform + ":" + region)) throw bad("同一平台站点只能配置一份上架资料");
            String title = text(profile.title(), 255, "商品标题");
            String category = optionalId(profile.categoryId(), "类目编号");
            String brand = optionalId(profile.brandId(), "品牌编号");
            String brandName = text(profile.brandName(), 128, "品牌名称");
            BigDecimal price = profile.price();
            if (price != null && (price.signum() <= 0 || price.stripTrailingZeros().scale() > 2
                    || price.compareTo(new BigDecimal("9999999999.99")) > 0)) throw bad("售价须为有效正数，最多 2 位小数");
            Integer stock = profile.stock();
            if (stock != null && (stock < 0 || stock > 99999)) throw bad("库存须为 0 至 99999 的整数");
            result.add(new ProductPrintListingProfile(platform, region, title, price, stock, category, brand,
                    brandName, normalizeAttributes(profile.attributes()), text(profile.material(), 128, "材质")));
        }
        return List.copyOf(result);
    }

    private static List<Attribute> normalizeAttributes(List<Attribute> attributes) {
        if (attributes == null) return List.of();
        if (attributes.size() > 40) throw bad("最多可配置 40 个商品属性");
        var ids = new HashSet<String>();
        var result = new ArrayList<Attribute>();
        for (var attr : attributes) {
            if (attr == null) throw bad("商品属性无效");
            String id = optionalId(attr.id(), "属性编号");
            if (id.isBlank() || !ids.add(id) || attr.values() == null || attr.values().isEmpty() || attr.values().size() > 20)
                throw bad("请填写唯一的属性编号和属性值");
            var values = new ArrayList<Value>();
            for (var value : attr.values()) {
                if (value == null) throw bad("商品属性值无效");
                String valueId = optionalId(value.id(), "属性值编号");
                String name = text(value.name(), 128, "属性值");
                if (valueId.isBlank() && name.isBlank()) throw bad("请输入属性值编号或文本");
                values.add(new Value(valueId, name));
            }
            result.add(new Attribute(id, List.copyOf(values)));
        }
        return List.copyOf(result);
    }

    List<String> missing() {
        var missing = new ArrayList<String>();
        if (price == null) missing.add("售价");
        if (stock == null) missing.add("库存");
        if (categoryId.isBlank()) missing.add("官方类目");
        if (!brandName.isBlank() && (brandId.isBlank() || "0".equals(brandId))) missing.add("品牌编号");
        if (!brandId.isBlank() && !"0".equals(brandId) && "SHOPEE".equals(platform) && brandName.isBlank())
            missing.add("品牌名称");
        return missing;
    }

    void requireComplete() {
        var missing = missing();
        if (!missing.isEmpty()) throw bad("请在采集模板补齐 " + platform + " · " + region + " 的" + String.join("、", missing));
    }

    static List<ProductPrintListingProfile> profiles(ProductCapture capture, ObjectMapper json) {
        if (ProductPrintProductionService.templateId(capture, json).isEmpty()) return List.of();
        var profiles = json.readTree(capture.getRawData()).path(PROFILES);
        return profiles.isArray() ? json.convertValue(profiles, new TypeReference<List<ProductPrintListingProfile>>() {}) : List.of();
    }

    static ProductPrintListingProfile selected(Map<String, Object> request, ObjectMapper json) {
        return request.containsKey(SNAPSHOT) ? json.convertValue(request.get(SNAPSHOT), ProductPrintListingProfile.class) : null;
    }

    void apply(Map<String, Object> request, ObjectMapper json) {
        requireComplete();
        request.put(SNAPSHOT, json.convertValue(this, new TypeReference<Map<String, Object>>() {}));
        request.put("categoryId", categoryId);
        request.remove("autoConvertPrice");
        request.remove("exchangeRateSnapshot");
        request.remove("publishPrice");
        request.remove("merchantStyleCode");
        request.remove("shopeePayload");
        request.remove("brandId");
        request.remove("warehouseId");
        request.remove("logisticInfo");
        request.remove("sizeChartImageKey");
        if ("SHOPEE".equals(platform)) {
            request.put("shopeePayload", Map.of("brand", brandId.isBlank() || "0".equals(brandId)
                    ? Map.of("brand_id", 0, "original_brand_name", "NoBrand")
                    : Map.of("brand_id", Long.parseLong(brandId), "original_brand_name", brandName)));
            request.put("productAttributes", attributes.stream().map(attribute -> Map.of("attribute_id", Long.parseLong(attribute.id()),
                    "attribute_value_list", attribute.values().stream().map(value -> Map.of(
                            "value_id", value.id().isBlank() ? 0L : Long.parseLong(value.id()),
                            "original_value_name", value.name())).toList())).toList());
        } else {
            if (!brandId.isBlank() && !"0".equals(brandId)) request.put("brandId", brandId);
            request.put("productAttributes", attributes.stream().map(attribute -> Map.of("id", attribute.id(),
                    "values", attribute.values().stream().map(value -> value.id().isBlank()
                            ? Map.of("name", value.name()) : Map.of("id", value.id())).toList())).toList());
        }
    }

    public static List<ProductCaptureSku> applyOffer(List<ProductCaptureSku> skus, Map<String, Object> request, ObjectMapper json) {
        var selected = selected(request, json);
        return selected == null ? skus : skus.stream().map(sku -> sku.withListingOffer(selected.price(), selected.stock())).toList();
    }

    public static String material(Map<String, Object> request) {
        if (request.get(SNAPSHOT) instanceof Map<?, ?> profile) {
            if (profile.get("fixedAttributes") instanceof Map<?, ?> fixed && fixed.get("material") instanceof String value)
                return text(value, 128, "材质");
            if (profile.get("material") instanceof String value) return text(value, 128, "材质");
        }
        return "";
    }

    public static boolean templateOffer(Map<String, Object> request) {
        return request.containsKey(SNAPSHOT);
    }

    private static String optionalId(String value, String label) {
        String id = text(value, 19, label);
        if (id.isBlank()) return id;
        try {
            if (!id.matches("[0-9]+") || Long.parseLong(id) < 0) throw new NumberFormatException();
        } catch (NumberFormatException invalid) { throw bad(label + "必须是平台提供的数字编号"); }
        return id;
    }

    private static String text(String value, int max, String label) {
        String trimmed = Objects.toString(value, "").strip();
        if (trimmed.length() > max || trimmed.chars().anyMatch(Character::isISOControl))
            throw bad(label + "须在一行内填写，最多 " + max + " 个字符");
        return trimmed;
    }

    static BusinessException bad(String message) {
        return new BusinessException(HttpStatus.BAD_REQUEST, message);
    }
}
