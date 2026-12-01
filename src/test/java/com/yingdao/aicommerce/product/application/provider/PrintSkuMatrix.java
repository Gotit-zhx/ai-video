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

record PrintSkuMatrix(List<ProductCaptureSku> skus, List<ProductCaptureImage> gallery) {
    static PrintSkuMatrix create(ProductCapture capture) {
        ObjectMapper json = new ObjectMapper();
        var skus = new ArrayList<ProductCaptureSku>();
        var images = new ArrayList<ProductCaptureImage>();
        images.add(image(capture, "main", "MAIN", 0, "{}"));
        for (String color : List.of("Red", "Black")) {
            var variants = new ArrayList<Map<String, Object>>();
            for (String size : List.of("S", "M", "L")) {
                String code = "A01-" + ("Red".equals(color) ? "RD" : "BK") + "-" + size + "-8F3A6C2D";
                var attributes = new LinkedHashMap<String, String>();
                attributes.put("Color", color);
                attributes.put("Size", size);
                skus.add(new ProductCaptureSku(capture.getOrganizationId(), capture.getId(), code, code, code,
                        color + " / " + size, new BigDecimal("20"), new BigDecimal("20"), 8,
                        "https://source.invalid/composite.png", "COMMERCE_GENERATED", json.writeValueAsString(attributes),
                        "{}", skus.size()));
                variants.add(Map.of("key", code, "sku", code, "color", color, "size", size, "attributes", attributes));
            }
            images.add(image(capture, color, "VARIANT", images.size(), json.writeValueAsString(Map.of("printVariants", variants))));
        }
        return new PrintSkuMatrix(List.copyOf(skus), List.copyOf(images));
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
