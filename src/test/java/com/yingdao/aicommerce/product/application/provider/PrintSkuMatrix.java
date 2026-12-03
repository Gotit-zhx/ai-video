package com.yingdao.aicommerce.product.application.provider;

import com.yingdao.aicommerce.product.application.CommerceImageArchive;
import com.yingdao.aicommerce.product.application.ProductMainImageAssets;
import com.yingdao.aicommerce.product.application.ProductMainImageTemplateService;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import com.yingdao.aicommerce.product.domain.ProductCaptureSku;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

record PrintSkuMatrix(List<ProductCaptureSku> skus, List<ProductCaptureImage> gallery, int sizesPerColor) {
    private record Color(String styleCode, String name, String code, String suffix) {}

    static PrintSkuMatrix create(ProductCapture capture, int skuCount) {
        boolean fullMatrix = skuCount >= 30;
        boolean multiStyle = skuCount == 60;
        var colors = new ArrayList<>(List.of(new Color("A01", "Red", "RD", "8F3A6C2D"), new Color("A01", "Black", "BK", "61E2F4A0")));
        if (fullMatrix) colors.addAll(List.of(new Color("A01", "White", "WH", "D793B20C"),
                new Color("A01", "Gray", "GY", "F7719C01"), new Color("A01", "Brown", "BR", "520AEE99")));
        if (multiStyle) {
            for (var color : List.copyOf(colors)) colors.add(new Color("A12", color.name(), color.code(),
                    java.util.HexFormat.of().withUpperCase().toHexDigits(~java.util.HexFormat.fromHexDigits(color.suffix()))));
        }
        var sizes = fullMatrix ? List.of("S", "M", "L", "XL", "2XL", "3XL") : List.of("S", "M", "L");
        ObjectMapper json = new ObjectMapper();
        var skus = new ArrayList<ProductCaptureSku>();
        var images = new ArrayList<ProductCaptureImage>();
        images.add(image(capture, "main", "MAIN", 0, "{}"));
        for (Color color : colors) {
            var variants = new ArrayList<Map<String, Object>>();
            String option = multiStyle ? (color.styleCode().equals("A01") ? "Crew" : "Slant") + " · " + color.name() : color.name();
            for (String size : sizes) {
                String code = String.join("-", color.styleCode(), color.code(), size, color.suffix());
                var attributes = new LinkedHashMap<String, String>();
                // MySQL can return Size before Style. The variant photo must still belong to Style.
                attributes.put("Size", size);
                attributes.put(multiStyle ? "Style" : "Color", option);
                skus.add(new ProductCaptureSku(capture.getOrganizationId(), capture.getId(), code, code, code,
                        option + " / " + size, new BigDecimal("20"), new BigDecimal("20"), 8,
                        "https://source.invalid/composite.png", "COMMERCE_GENERATED", json.writeValueAsString(attributes),
                        "{}", skus.size()));
                variants.add(Map.of("key", code, "sku", code, "color", option, "size", size, "attributes", attributes));
            }
            images.add(image(capture, color.styleCode() + "-" + color.code(), "VARIANT", images.size(), json.writeValueAsString(Map.of("printVariants", variants))));
        }
        return new PrintSkuMatrix(List.copyOf(skus), List.copyOf(images), sizes.size());
    }

    ProductMainImageAssets imageAssets(ProductCapture capture) {
        var assets = spy(new ProductMainImageAssets(mock(JdbcTemplate.class), mock(CommerceImageArchive.class),
                new ObjectMapper(), mock(ProductMainImageTemplateService.class)));
        doReturn(gallery).when(assets).gallery(eq(capture), anyMap());
        return assets;
    }

    Map<String, Integer> stocks(int amount) {
        var stocks = new LinkedHashMap<String, Integer>();
        skus.forEach(sku -> stocks.put(sku.getSkuKey(), amount));
        return stocks;
    }

    List<String> sellerSkus() {
        return skus.stream().map(ProductCaptureSku::getSellerSku).toList();
    }

    private static ProductCaptureImage image(ProductCapture capture, String name, String role, int order, String source) {
        var image = new ProductCaptureImage(capture.getOrganizationId(), capture.getId(), "https://source.invalid/" + name + ".png",
                role, name, order, "image/png", source);
        image.processed("https://processed.invalid/" + name + ".png");
        return image;
    }
}
