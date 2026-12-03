package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Buyer-facing labels for Philippine TikTok print listings, from the frozen garment/colour definitions. */
public final class ProductPrintPhSalesLabels {
    private static final Map<String, String> COLORS = Map.ofEntries(
            Map.entry("BK", "Black"), Map.entry("WH", "White"), Map.entry("PWH", "Pure White"),
            Map.entry("GY", "Gray"), Map.entry("LGY", "Light Gray"), Map.entry("DGY", "Dark Gray"),
            Map.entry("RD", "Red"), Map.entry("BL", "Blue"), Map.entry("NV", "Navy"),
            Map.entry("LBL", "Light Blue"), Map.entry("SBL", "Sky Blue"), Map.entry("GN", "Green"),
            Map.entry("DGN", "Dark Green"), Map.entry("YL", "Yellow"), Map.entry("PK", "Pink"),
            Map.entry("PU", "Purple"), Map.entry("OR", "Orange"), Map.entry("BR", "Brown"),
            Map.entry("BG", "Beige"), Map.entry("KH", "Khaki"), Map.entry("CR", "Cream"),
            Map.entry("IV", "Ivory"), Map.entry("BD", "Burgundy"), Map.entry("SV", "Silver"),
            Map.entry("GD", "Gold"), Map.entry("MC", "Multicolor"));

    private static final Pattern MEASUREMENT_START = Pattern.compile("  (?=(?:Chest|Length|Shoulder|Sleeve) )");
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private final Map<String, String> measurementLabels = new HashMap<>();
    private record Label(String text, String code) {}
    private final Map<String, Label> options = new LinkedHashMap<>();
    private final Map<String, Map<String, Label>> sizes = new HashMap<>();

    public ProductPrintPhSalesLabels(ProductCapture capture, ObjectMapper json) {
        var raw = json.readTree(Objects.toString(capture.getRawData(), "{}"));
        var compositions = raw.path(ProductPrintProductionService.PrintComposition.FIELD);
        if (compositions.isArray() && !compositions.isEmpty()) {
            for (var entry : compositions)
                addStyle(json.treeToValue(entry.path("style"), ProductCaptureTemplateService.VariantView.class), true);
        } else if (raw.path(ProductPrintListingProfile.STYLE).isObject()) {
            addStyle(json.treeToValue(raw.path(ProductPrintListingProfile.STYLE), ProductCaptureTemplateService.VariantView.class), false);
        }
        distinguish(options);
    }

    private void addStyle(ProductCaptureTemplateService.VariantView style, boolean combined) {
        if (style == null || style.colors() == null) return;
        for (var color : style.colors()) {
            String key = combined ? ProductPrintProductionService.PrintComposition.option(style, color) : color.name();
            String colorText = colorName(color.name(), color.colorCode());
            String styleText = styleName(style.name(), style.styleCode());
            String display = combined ? join(styleText, colorText) : colorText;
            String fallback = combined ? join(safe(style.styleCode()), safe(color.colorCode())) : safe(color.colorCode());
            options.put(key, new Label(!safe(key).isEmpty() ? key : display, fallback));
            var sizeLabels = new LinkedHashMap<String, Label>();
            var defined = color.sizes() == null ? style.sizes() : color.sizes();
            if (defined != null) for (var size : defined) {
                if (size == null || size.name() == null || size.name().isBlank()) continue;
                String sizeText = sizeName(size.name(), size.sizeCode());
                String group = combined ? style.name() + " · " : "";
                String groupText = combined ? styleText + " · " : "";
                boolean validGroup = !combined || !styleText.isEmpty();
                addMeasurementLabel(group + size.name(), validGroup && !sizeText.isEmpty() ? groupText + sizeText : "");
                addMeasurementLabel(group + color.name() + " · " + size.name(),
                        validGroup && !colorText.isEmpty() && !sizeText.isEmpty() ? groupText + colorText + " · " + sizeText : "");
                String original = ProductPrintImagePlan.standardSize(size.name());
                if (original.isEmpty()) original = size.name();
                sizeLabels.put(original, new Label(sizeName(original, size.sizeCode()), safe(size.sizeCode())));
            }
            distinguish(sizeLabels);
            sizes.put(key, sizeLabels);
        }
    }

    private void addMeasurementLabel(String original, String display) {
        measurementLabels.merge(original, display, (first, next) -> first.equals(next) ? first : "");
    }

    /** Only the exact size table appended by the system can be rewritten. */
    public String localizeDescription(String description, List<String> savedRows) {
        if (description == null || !HAN.matcher(description).find()) return description;
        String suffix = ProductListingTemplateService.MEASUREMENT_HEADING + String.join("\n", savedRows);
        if (savedRows.isEmpty() || !description.endsWith(suffix))
            throw conflict("请在采集模板中将商品详情正文填写为英文");
        String body = description.substring(0, description.length() - suffix.length());
        if (HAN.matcher(body).find()) throw conflict("请在采集模板中将商品详情正文填写为英文");
        return body + ProductListingTemplateService.MEASUREMENT_HEADING
                + String.join("\n", savedRows.stream().map(this::localizeMeasurement).toList());
    }

    private String localizeMeasurement(String row) {
        if (!HAN.matcher(row).find()) return row;
        var start = MEASUREMENT_START.matcher(row);
        if (start.find()) {
            String display = measurementLabels.get(row.substring(0, start.start()));
            if (display != null && !display.isEmpty()) return display + row.substring(start.start());
        }
        throw conflict("请为尺码表中的版型、颜色和尺码填写可识别的英文名称或编码");
    }

    private static void distinguish(Map<String, Label> labels) {
        var byDisplay = new HashMap<String, Integer>();
        labels.values().forEach(label -> byDisplay.merge(label.text().toLowerCase(Locale.ROOT), 1, Integer::sum));
        // Two different template options can translate to the same words. Use their actual option codes.
        labels.replaceAll((key, label) -> byDisplay.get(label.text().toLowerCase(Locale.ROOT)) > 1
                || label.text().length() > 50 ? new Label(label.code(), label.code()) : label);
    }

    public void localize(List<List<Map<String, Object>>> matrix) {
        var originalsByDisplay = new HashMap<String, String>();
        for (var row : matrix) {
            String option = row.stream().filter(a -> "Color".equals(a.get("name")) || "Style".equals(a.get("name")))
                    .map(a -> Objects.toString(a.get("value_name"), "")).findFirst().orElse("");
            for (int i = 0; i < row.size(); i++) {
                var attribute = row.get(i);
                if (!(attribute.get("name") instanceof String dimension)
                        || !(attribute.get("value_name") instanceof String source)) continue;
                Label label = switch (dimension) {
                    case "Color", "Style" -> options.get(source);
                    case "Size" -> sizes.getOrDefault(option, Map.of()).get(source);
                    default -> null;
                };
                String text = label == null ? safe(source) : label.text();
                if (text.isEmpty() || text.length() > 50)
                    throw conflict("请在采集模板为销售规格“" + source + "”填写有效的英文名称或编码");
                String scope = "Size".equals(dimension) ? option + "/" + dimension : dimension;
                String previous = originalsByDisplay.putIfAbsent(scope + "/" + text.toLowerCase(Locale.ROOT), source);
                if (previous != null && !previous.equals(source))
                    throw conflict("销售规格“" + previous + "”与“" + source + "”英文显示重复，请核对模板编码");
                if (!source.equals(text)) {
                    var updated = new LinkedHashMap<>(attribute);
                    updated.put("value_name", text);
                    row.set(i, updated);
                }
            }
        }
    }

    public static String styleName(String name, String styleCode) {
        return switch (Objects.toString(name, "").strip().toLowerCase(Locale.ROOT)) {
            case "弹力短袖", "彈力短袖" -> "Stretch Tee";
            case "圆领t恤", "圓領t恤" -> "Crew Neck Tee";
            default -> nameOrCode(name, styleCode);
        };
    }

    public static String colorName(String name, String colorCode) {
        if ("杏".equals(name) || "杏色".equals(name)) return "Apricot";
        if (!safe(name).isEmpty()) return safe(name);
        if (ProductSkuNaming.knownColor(name)) return COLORS.getOrDefault(ProductSkuNaming.color(name), safe(colorCode));
        return safe(colorCode);
    }

    public static String sizeName(String name, String sizeCode) {
        return nameOrCode(name, sizeCode);
    }

    private static String nameOrCode(String name, String code) {
        String display = safe(name);
        return display.isEmpty() ? safe(code) : display;
    }

    private static String join(String first, String second) {
        return first.isEmpty() || second.isEmpty() ? "" : first + " - " + second;
    }

    private static String safe(String value) {
        String text = Objects.toString(value, "").strip();
        return text.codePoints().anyMatch(Character::isLetterOrDigit) && text.codePoints().allMatch(c ->
                !Character.isISOControl(c) && (!Character.isLetter(c)
                        || Character.UnicodeScript.of(c) == Character.UnicodeScript.LATIN)) ? text : "";
    }

    private static BusinessException conflict(String message) {
        return new BusinessException(HttpStatus.CONFLICT, "TikTok 菲律宾站：" + message);
    }
}
