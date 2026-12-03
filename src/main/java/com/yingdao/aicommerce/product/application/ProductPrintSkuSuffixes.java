package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import org.springframework.http.HttpStatus;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/** The composition allocation pins the image. Its per-color suffixes pin the seller SKUs. */
record ProductPrintSkuSuffixes(String anchor, Map<String, String> byColor) {
    static final String FIELD = "printColorSkuSuffixes";

    static ProductPrintSkuSuffixes read(ProductCapture capture, ObjectMapper json, String anchor) {
        var saved = json.readTree(Objects.toString(capture.getRawData(), "{}")).get(FIELD);
        Map<String, String> colors = saved == null ? null : json.convertValue(saved, new TypeReference<>() {});
        return new ProductPrintSkuSuffixes(anchor, colors);
    }

    ProductPrintSkuSuffixes withColors(Collection<String> keys) {
        // Drafts created before the color policy keep their one shared suffix.
        if (byColor == null || byColor.keySet().containsAll(keys)) return this;
        var result = new LinkedHashMap<>(byColor);
        var usedMasks = new HashSet<Integer>();
        int base = HexFormat.fromHexDigits(anchor);
        usedMasks.add(0);
        byColor.values().forEach(suffix -> usedMasks.add(HexFormat.fromHexDigits(suffix) ^ base));
        for (String key : new TreeSet<>(keys)) {
            if (result.containsKey(key)) continue;
            String digest = CommerceImageArchive.sha(("print-color\n" + key).getBytes(StandardCharsets.UTF_8));
            int mask = HexFormat.fromHexDigits(digest, 0, 8);
            while (!usedMasks.add(mask)) mask++;
            // XOR is one-to-one across composition allocations for a given color mask.
            result.put(key, HexFormat.of().withUpperCase().toHexDigits(base ^ mask));
        }
        return new ProductPrintSkuSuffixes(anchor, Collections.unmodifiableMap(result));
    }

    /** Identical composition bytes can be reused for two cuts of the same garment. */
    ProductPrintSkuSuffixes reserveOptions(Set<String> used) {
        var unique = new LinkedHashMap<String, String>();
        for (var entry : byColor.entrySet()) {
            String suffix = entry.getValue();
            int candidate = HexFormat.fromHexDigits(suffix);
            while (!used.add(suffix)) suffix = HexFormat.of().withUpperCase().toHexDigits(++candidate);
            unique.put(entry.getKey(), suffix);
        }
        return new ProductPrintSkuSuffixes(anchor, Collections.unmodifiableMap(unique));
    }

    static String labelKey(String code, String label) {
        return code + ":" + Normalizer.normalize(label.strip(), Normalizer.Form.NFKC).toUpperCase(Locale.ROOT);
    }

    String forColor(String code, String label) {
        if (byColor == null) return anchor;
        String suffix = byColor.getOrDefault(labelKey(code, label), byColor.get(code));
        if (suffix == null || !suffix.matches("[A-F0-9]{8}"))
            throw new BusinessException(HttpStatus.BAD_REQUEST, "套版 SKU 缺少颜色尾号，请重新制作");
        return suffix;
    }

    String replaceStyle(String sku, String style, boolean styleFirst, String label) {
        String[] parts = Objects.toString(sku, "").split("-", -1);
        int colorIndex = styleFirst ? 1 : 0;
        if (parts.length != 4 || !parts[colorIndex].matches("[A-Z0-9]{1,16}") || !parts[2].matches("[A-Z0-9]{1,16}")
                || !parts[3].equals(forColor(parts[colorIndex], label)))
            throw new BusinessException(HttpStatus.BAD_REQUEST, "套版 SKU 编码格式无效，请重新制作");
        parts[styleFirst ? 0 : 1] = style;
        return String.join("-", parts);
    }
}
