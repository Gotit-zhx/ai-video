package com.yingdao.aicommerce.product.application.provider;

import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.application.ProductPrintListingProfile;
import org.springframework.http.HttpStatus;

import java.text.Normalizer;
import java.util.*;
import java.util.function.BiFunction;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class ShopeeFixedAttributes {
    private static final Pattern QUANTITY_WITH_UNIT = Pattern.compile("([+-]?(?:[0-9]+(?:[.][0-9]+)?|[.][0-9]+))\\s*(.+)");

    private ShopeeFixedAttributes() {}

    static List<?> resolve(List<?> roots, List<?> supplied, Map<String,Object> request,
                           BiFunction<List<?>,List<Map<?,?>>,List<?>> inferMissing) {
        var configured = new LinkedHashMap<>(ProductPrintListingProfile.fixedAttributes(request));
        String material = ProductPrintListingProfile.material(request);
        if (!material.isBlank()) configured.put("material", material);
        Set<String> usedKeys = new HashSet<>();
        Map<String,Map<?,?>> visited = new HashMap<>();
        List<Object> result = new ArrayList<>();
        List<?> level = roots;
        while (!level.isEmpty()) {
            List<Map<?,?>> properties = nextProperties(level, visited);
            var local = new LinkedHashMap<String,String>();
            configured.forEach((key, value) -> {
                if (properties.stream().anyMatch(p -> ListingFixedAttributes.matchesName(key, name(p))))
                    local.put(key, value);
            });
            var matched = ListingFixedAttributes.match("Shopee", local, properties, ShopeeFixedAttributes::name,
                    (property,key) -> enumOptions(property, key, local.get(key)).size() == 1);
            for (var entry : matched.entrySet()) {
                String key = entry.getKey();
                if (!usedKeys.add(key)) throw bad("Shopee 当前类目无法唯一匹配模板属性「" + ListingFixedAttributes.label(key) + "」");
                var property = entry.getValue();
                result.add(Map.of("attribute_id", property.get("attribute_id"),
                        "attribute_value_list", List.of(value(property, key, local.get(key)))));
            }

            var missing = new ArrayList<Map<?,?>>();
            for (var property : properties) {
                Object id = property.get("attribute_id");
                if (!ListingFixedAttributes.isManaged(name(property))) {
                    supplied.stream().filter(row -> row instanceof Map<?,?> m && sameId(m.get("attribute_id"), id)
                            && !rows(m.get("attribute_value_list")).isEmpty()).findFirst().ifPresent(result::add);
                }
                if (!Boolean.TRUE.equals(property.get("mandatory")) || ShopeeAttributeResolver.has(result, id)) continue;
                if (ListingFixedAttributes.isManaged(name(property))) {
                    throw bad("Shopee 要求填写「" + ListingFixedAttributes.displayName(name(property)) + "」，请在模板中填写");
                }
                missing.add(property);
            }
            if (!missing.isEmpty()) {
                result = new ArrayList<>(inferMissing.apply(result, missing));
                for (var property : missing) if (!ShopeeAttributeResolver.has(result, property.get("attribute_id")))
                    throw bad("Shopee 必填属性缺少有效选项：" + name(property));
            }
            level = selectedChildren(properties, result);
        }
        for (String key : configured.keySet()) if (!usedKeys.contains(key))
            throw bad("Shopee 当前类目及所选选项不支持模板属性「" + ListingFixedAttributes.label(key) + "」");
        return result;
    }

    private static List<Map<?,?>> nextProperties(List<?> level, Map<String,Map<?,?>> visited) {
        List<Map<?,?>> properties = new ArrayList<>();
        for (Object row : level) {
            if (!(row instanceof Map<?,?> property) || !(property.get("attribute_id") instanceof Number id)
                    || id.longValue() <= 0 || !(property.get("name") instanceof String name) || name.isBlank())
                throw bad("Shopee 官方类目属性定义不完整");
            var previous = visited.putIfAbsent(id.toString(), property);
            if (previous == null) properties.add(property);
            else if (!previous.equals(property)) throw bad("Shopee 类目包含冲突的属性定义：" + name);
        }
        return properties;
    }

    private static List<Object> selectedChildren(List<Map<?,?>> properties, List<?> result) {
        var children = new ArrayList<>();
        for (var property : properties) {
            var selected = result.stream().filter(Map.class::isInstance).map(row -> (Map<?,?>)row)
                    .filter(row -> sameId(row.get("attribute_id"), property.get("attribute_id")))
                    .flatMap(row -> rows(row.get("attribute_value_list")).stream())
                    .map(row -> String.valueOf(row.get("value_id"))).collect(Collectors.toSet());
            for (var option : rows(property.get("attribute_value_list"))) {
                if (selected.contains(String.valueOf(option.get("value_id"))) && option.get("child_attribute_list") instanceof List<?> nested)
                    children.addAll(nested);
            }
        }
        return children;
    }

    private static Map<String,Object> value(Map<?,?> property, String key, String entered) {
        var options = enumOptions(property, key, entered);
        if (options.size() == 1) {
            var option = options.getFirst();
            var value = new LinkedHashMap<String,Object>();
            value.put("value_id", option.get("value_id"));
            value.put("original_value_name", option.get("name"));
            if (option.get("value_unit") instanceof String unit && !unit.isBlank()) value.put("value_unit", unit);
            return value;
        }
        if (options.isEmpty() && property.get("attribute_info") instanceof Map<?,?> info) {
            var value = customValue(info, entered);
            if (value != null) return value;
        }
        throw bad("Shopee 模板属性「" + ListingFixedAttributes.label(key) + "」的值「" + entered + "」无法唯一匹配，请核对官方选项或填写格式");
    }

    private static List<? extends Map<?,?>> enumOptions(Map<?,?> property, String key, String entered) {
        var direct = new ArrayList<Map<?,?>>();
        var translated = new ArrayList<Map<?,?>>();
        var aliases = ListingFixedAttributes.valueNames(key, entered);
        for (var option : rows(property.get("attribute_value_list"))) {
            if (!(option.get("name") instanceof String name) || name.isBlank()) continue;
            String unit = option.get("value_unit") instanceof String u && !u.isBlank() ? " " + u : "";
            var localized = rows(option.get("multi_lang")).stream().map(t -> t.get("value"))
                    .filter(String.class::isInstance).map(String.class::cast);
            var names = Stream.concat(Stream.of(name), localized).map(text -> text + unit).toList();
            if (names.stream().anyMatch(candidate -> folded(entered).equals(folded(candidate)))) {
                direct.add(option);
            } else if (names.stream().anyMatch(candidate ->
                    ("material".equals(key) && ListingMaterialNames.canonical(entered).equals(ListingMaterialNames.canonical(candidate))) ||
                            aliases.stream().anyMatch(alias -> folded(alias).equals(folded(candidate))))) {
                translated.add(option);
            }
        }
        var matched = direct.isEmpty() ? translated : direct;
        for (var option : matched) {
            if (!(option.get("value_id") instanceof Number id) || id.longValue() <= 0)
                throw bad("Shopee 模板属性「" + ListingFixedAttributes.label(key) + "」匹配的官方选项编号无效");
        }
        return matched;
    }

    private static Map<String,Object> customValue(Map<?,?> info, String entered) {
        // Shopee accepts value_id=0 only for a combo box or free-text input.
        if (!(info.get("input_type") instanceof Number type) || !Set.of(2, 3, 5).contains(type.intValue())) return null;
        int format = info.get("format_type") instanceof Number n ? n.intValue() : 1;
        String unit = "";
        String text = entered.strip();
        if (format == 2) {
            if (!(info.get("attribute_unit_list") instanceof List<?> units)) return null;
            var pieces = QUANTITY_WITH_UNIT.matcher(text);
            if (!pieces.matches()) return null;
            String inputUnit = pieces.group(2).strip();
            var matches = units.stream().filter(String.class::isInstance).map(String.class::cast)
                    .filter(u -> u.equals(inputUnit)).distinct().toList();
            if (matches.size() != 1) return null;
            unit = matches.getFirst();
            text = pieces.group(1);
        } else if (format != 1) return null;
        int validator = info.get("input_validation_type") instanceof Number n ? n.intValue() : 0;
        boolean valid = switch (validator) {
            case 0, 2 -> !text.isBlank();
            case 1 -> text.matches("[+-]?[0-9]+");
            case 3 -> text.matches("[+-]?(?:[0-9]+(?:[.][0-9]+)?|[.][0-9]+)");
            default -> false;
        };
        if (!valid) return null;
        return unit.isEmpty() ? Map.of("value_id",0, "original_value_name",text)
                : Map.of("value_id",0, "original_value_name",text, "value_unit",unit);
    }

    private static String folded(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String name(Map<?,?> property) {
        return String.valueOf(property.get("name"));
    }

    private static List<? extends Map<?,?>> rows(Object raw) {
        if (!(raw instanceof List<?> list)) return List.of();
        return list.stream().filter(Map.class::isInstance).map(row -> (Map<?,?>)row).toList();
    }

    private static boolean sameId(Object first, Object second) {
        return first != null && second != null && first.toString().equals(second.toString());
    }

    private static BusinessException bad(String text) {
        return new BusinessException(HttpStatus.CONFLICT, text);
    }
}
