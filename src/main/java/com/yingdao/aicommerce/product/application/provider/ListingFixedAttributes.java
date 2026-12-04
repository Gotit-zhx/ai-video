package com.yingdao.aicommerce.product.application.provider;

import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.application.ProductFixedAttributeNames;
import org.springframework.http.HttpStatus;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.Function;

final class ListingFixedAttributes {
    private ListingFixedAttributes() {}

    // Marketplace category IDs and their options are resolved for the actual destination.
    private static final Map<String,List<String>> NAMES = Map.ofEntries(
            Map.entry("material", List.of("Material", "Fabric", "Bahan", "面料", "材料")),
            Map.entry("fit", List.of("Fit", "Fit type", "Clothing fit", "Apparel fit", "版型")),
            Map.entry("pattern", List.of("Pattern", "Pattern type", "Clothing pattern", "图案", "花纹")),
            Map.entry("sleeveType", List.of("Sleeve type", "Sleeve style", "Sleeve shape", "袖子类型")),
            Map.entry("style", List.of("Style", "Fashion style", "Clothing style", "服装风格")),
            Map.entry("neckline", List.of("Neckline", "Neck type", "Collar", "Collar type", "领口")),
            Map.entry("sizeType", List.of("Size type", "Apparel size type", "Clothing size type")),
            Map.entry("careInstructions", List.of("Washing instructions", "Wash care", "Washing care", "Care instructions", "Garment care", "洗护说明")),
            Map.entry("season", List.of("Season", "Applicable season", "适用季节")),
            Map.entry("quantityPerPack", List.of("Quantity per pack", "Quantity in pack", "Number of pieces", "Pack quantity", "Pack size", "每包件数")),
            Map.entry("garmentLength", List.of("Clothing length", "Clothes length", "Top length", "Garment length", "Shirt length")),
            Map.entry("occasion", List.of("Occasion", "Applicable occasion", "适用场合")),
            Map.entry("sleeveLength", List.of("Sleeve length", "Sleeves length", "袖子长度")),
            Map.entry("design", List.of("Design", "Clothing design", "设计", "款式设计")),
            Map.entry("design2", List.of("Embellishment", "Embellishments", "Decoration", "设计", "装饰")));

    private static String folded(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\p{Z}\\p{Pd}_]+", "");
    }

    static String label(String key) {
        return ProductFixedAttributeNames.labels().getOrDefault(key, key);
    }

    static boolean matchesName(String key, String officialName) {
        if (officialName == null || officialName.isBlank() || !NAMES.containsKey(key)) return false;
        String name = folded(officialName);
        return folded(label(key)).equals(name) || NAMES.get(key).stream().anyMatch(alias -> folded(alias).equals(name));
    }

    static boolean isManaged(String officialName) {
        return NAMES.keySet().stream().anyMatch(key -> matchesName(key, officialName));
    }

    static String displayName(String officialName) {
        var labels = NAMES.keySet().stream().filter(key -> matchesName(key, officialName))
                .map(ListingFixedAttributes::label).toList();
        return labels.size() == 1 && !labels.getFirst().equals(officialName)
                ? labels.getFirst() + "（" + officialName + "）" : officialName;
    }

    /** Assign distinct official fields. An option can disambiguate duplicate display names. */
    static <T> Map<String,T> match(String platform, Map<String,String> configured, Collection<T> properties,
                                   Function<T,String> name, BiPredicate<T,String> optionMatches) {
        Map<String,List<T>> candidates = new LinkedHashMap<>();
        configured.forEach((key, value) -> {
            if (value == null || value.isBlank()) return;
            var found = properties.stream().filter(property -> matchesName(key, name.apply(property))).toList();
            if (found.isEmpty()) throw new MissingField(platform, key);
            if (found.size() > 1) {
                var byOption = found.stream().filter(property -> optionMatches.test(property, key)).toList();
                if (!byOption.isEmpty()) found = byOption;
            }
            candidates.put(key, new ArrayList<>(found));
        });
        Map<String,T> result = new LinkedHashMap<>();
        while (!candidates.isEmpty()) {
            var next = candidates.entrySet().stream().filter(e -> e.getValue().size() == 1).findFirst()
                    .orElseThrow(() -> invalid(platform, candidates.keySet().iterator().next(), "无法唯一确定官方字段"));
            T property = next.getValue().getFirst();
            result.put(next.getKey(), property);
            candidates.remove(next.getKey());
            candidates.forEach((key, remaining) -> {
                remaining.remove(property);
                if (remaining.isEmpty()) throw invalid(platform, key, "与另一项匹配到了同一官方字段");
            });
        }
        return result;
    }

    static final class MissingField extends BusinessException {
        MissingField(String platform, String key) {
            super(HttpStatus.CONFLICT, platform + " 类目不支持该字段，请核对模板属性「" + label(key) + "」");
        }
    }

    private static BusinessException invalid(String platform, String key, String message) {
        return new BusinessException(HttpStatus.CONFLICT, platform + " 类目" + message + "，请核对模板属性「" + label(key) + "」");
    }

    static List<String> valueNames(String key, String entered) {
        String value = entered.strip();
        String english = switch (key + "/" + value) {
            case "fit/宽松" -> "Loose-fitting";
            case "fit/修身" -> "Slim-fitting";
            case "pattern/花朵", "pattern/花卉" -> "Floral";
            case "pattern/条纹" -> "Striped";
            case "sleeveType/蝙蝠袖" -> "Batwing sleeve";
            case "style/波西米亚风" -> "Boho";
            case "neckline/小圆领", "neckline/圆领" -> "Crew neck";
            case "neckline/V领" -> "V-neck";
            case "sizeType/小个子版型" -> "Petite";
            case "sizeType/大码" -> "Plus size";
            case "careInstructions/仅限手洗" -> "Hand wash only";
            case "season/夏", "season/夏季" -> "Summer";
            case "season/秋", "season/秋季" -> "Autumn";
            case "season/冬", "season/冬季" -> "Winter";
            case "season/春", "season/春季" -> "Spring";
            case "garmentLength/短款" -> "Short";
            case "occasion/休闲", "style/休闲" -> "Casual";
            case "sleeveLength/短袖" -> "Short sleeve";
            case "sleeveLength/长袖" -> "Long sleeve";
            case "design/荷叶边" -> "Ruffle";
            case "design/非对称" -> "Asymmetrical";
            case "design2/水钻" -> "Rhinestones";
            case "design2/珠子" -> "Beads";
            default -> "material".equals(key) ? ListingMaterialNames.english(value) : value;
        };
        return value.equalsIgnoreCase(english) ? List.of(value) : List.of(value, english);
    }
}
