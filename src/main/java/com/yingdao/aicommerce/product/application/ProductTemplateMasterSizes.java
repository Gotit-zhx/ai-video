package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.product.application.ProductCaptureTemplateService.Size;
import com.yingdao.aicommerce.product.application.ProductCaptureTemplateService.Variant;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/** Resolve a template's old shared and per-color charts only until its master chart has been saved. */
final class ProductTemplateMasterSizes {
    private ProductTemplateMasterSizes() {}

    static List<Size> resolve(List<Variant> styles) {
        if (styles.isEmpty()) return List.of();
        var stored = styles.getFirst().masterSizes();
        if (stored != null) return stored;

        Map<String, List<Size>> shared = new LinkedHashMap<>();
        Map<String, List<Size>> byColor = new LinkedHashMap<>();
        for (var style : styles) {
            collect(shared, style.sizes());
            if (style.colors() != null) {
                for (var color : style.colors()) collect(byColor, color.sizes());
            }
        }
        var groups = new LinkedHashMap<>(shared);
        byColor.forEach(groups::putIfAbsent);
        Map<String, Integer> nameCounts = new HashMap<>();
        groups.values().forEach(rows -> nameCounts.merge(rows.getFirst().name().trim().toUpperCase(Locale.ROOT), 1, Integer::sum));
        List<Size> result = new ArrayList<>();
        groups.forEach((code, rows) -> {
            String name = rows.getFirst().name().trim();
            String key = name.toUpperCase(Locale.ROOT);
            if (nameCounts.get(key) > 1 || (groups.containsKey(key) && !code.equals(key))) name = code;
            var preferred = shared.getOrDefault(code, List.of());
            var colors = byColor.getOrDefault(code, List.of());
            String id = UUID.nameUUIDFromBytes((styles.getFirst().id() + ":master:" + code)
                    .getBytes(StandardCharsets.UTF_8)).toString();
            result.add(new Size(id, name, code, measurement(preferred, colors, Size::chestCm),
                    measurement(preferred, colors, Size::lengthCm), measurement(preferred, colors, Size::shoulderCm),
                    measurement(preferred, colors, Size::sleeveCm)));
        });
        return List.copyOf(result);
    }

    private static void collect(Map<String, List<Size>> groups, List<Size> chart) {
        if (chart == null) return;
        for (Size row : chart) {
            if (row == null || row.name() == null || row.name().isBlank()) continue;
            String code = Objects.toString(row.sizeCode(), "").trim();
            if (code.isEmpty()) code = row.name().trim();
            code = code.toUpperCase(Locale.ROOT);
            if (code.matches("[A-Z0-9]{1,16}")) groups.computeIfAbsent(code, ignored -> new ArrayList<>()).add(row);
        }
    }

    private static BigDecimal measurement(List<Size> shared, List<Size> colors, Function<Size, BigDecimal> field) {
        var source = shared.stream().map(field).anyMatch(Objects::nonNull) ? shared : colors;
        BigDecimal value = null;
        for (Size row : source) {
            var next = field.apply(row);
            if (next == null) continue;
            if (value != null && value.compareTo(next) != 0) return null;
            value = next;
        }
        return value;
    }
}
