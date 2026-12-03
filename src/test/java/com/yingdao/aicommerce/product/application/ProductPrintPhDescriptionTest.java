package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProductPrintPhDescriptionTest {
    private final String heading = ProductListingTemplateService.MEASUREMENT_HEADING;
    private final ProductPrintPhSalesLabels labels = labels();

    @Test void perColorSizeMeasurementsRetainExactValuesAndSourceBody() {
        String body = "Original fit & care.\n\nSize measurements\nConsult the label.";
        String row = "杏色 · 小码  Shoulder 28.50 cm / Sleeve 28 cm";
        assertThat(labels.localizeDescription(body + heading + row, List.of(row)))
                .isEqualTo(body + heading + "Apricot · S  Shoulder 28.50 cm / Sleeve 28 cm");
        assertThat(labels.localizeDescription(body, List.of())).isEqualTo(body);
    }

    @Test void customDescriptionAndUnmatchedFrozenSizeLabelsAreNeverSilentlyRewritten() {
        String row = "杏色 · 小码  Chest 66 cm";
        assertThatThrownBy(() -> labels.localizeDescription("杏色 · 小码\nOriginal instructions." + heading + row, List.of(row)))
                .isInstanceOf(BusinessException.class).hasMessageContaining("详情正文");
        assertThatThrownBy(() -> labels.localizeDescription("Original instructions." + heading + row, List.of()))
                .isInstanceOf(BusinessException.class).hasMessageContaining("详情正文");
        String unknown = "已移除的版型 · 小码  Chest 66 cm";
        assertThatThrownBy(() -> labels.localizeDescription("Original instructions." + heading + unknown, List.of(unknown)))
                .isInstanceOf(BusinessException.class).hasMessageContaining("尺码表");
    }

    private ProductPrintPhSalesLabels labels() {
        var json = new ObjectMapper();
        var capture = mock(ProductCapture.class);
        var color = Map.of("name", "杏色", "colorCode", "APR", "sizes", List.of(Map.of("name", "小码", "sizeCode", "S")));
        when(capture.getRawData()).thenReturn(json.writeValueAsString(Map.of("printListingStyle",
                Map.of("name", "弹力短袖", "styleCode", "A10", "colors", List.of(color)))));
        return new ProductPrintPhSalesLabels(capture, json);
    }
}
