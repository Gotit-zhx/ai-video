package com.yingdao.aicommerce.product.application;

import java.util.Map;

/** Stable keys for the product properties shared by every cut in a print template. */
public final class ProductFixedAttributeNames {
    private static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry("material", "材质"), Map.entry("fit", "包容度"), Map.entry("pattern", "图案花纹"),
            Map.entry("sleeveType", "袖型"), Map.entry("style", "风格"), Map.entry("neckline", "领型"),
            Map.entry("sizeType", "尺码类型"), Map.entry("careInstructions", "洗涤说明"), Map.entry("season", "季节"),
            Map.entry("quantityPerPack", "每包数量"), Map.entry("garmentLength", "衣长"), Map.entry("occasion", "场合"),
            Map.entry("sleeveLength", "袖长"), Map.entry("design", "设计（款式）"), Map.entry("design2", "设计（装饰）"));

    private ProductFixedAttributeNames() {}

    public static Map<String, String> labels() {
        return LABELS;
    }
}
