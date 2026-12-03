package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProductPrintPhSalesLabelsTest {
    private static ProductPrintPhSalesLabels labels(String firstCode, String secondCode) {
        var capture = mock(ProductCapture.class);
        var json = new ObjectMapper();
        var sizes = List.of(Map.of("name", "加大号", "sizeCode", "XL"));
        var colors = List.of(Map.of("name", "灰色", "colorCode", firstCode, "sizes", sizes),
                Map.of("name", "Gray", "colorCode", secondCode, "sizes", sizes));
        var style = Map.of("name", "风铃衫", "styleCode", "A15", "colors", colors);
        when(capture.getRawData()).thenReturn(json.writeValueAsString(Map.of("printListingStyle", style)));
        return new ProductPrintPhSalesLabels(capture, json);
    }

    private static List<Map<String,Object>> row(String color, String size) {
        return new ArrayList<>(List.of(Map.of("name", "Color", "value_name", color),
                Map.of("name", "Size", "value_name", size)));
    }

    @Test void distinctFrozenColorCodesAndPerColorSizesRemainStableAfterEnglishRecovery() {
        var labels = labels("GY-A", "GY-B");
        var matrix = List.of(row("灰色", "加大号"), row("Gray", "加大号"));
        var expected = List.of(row("GY-A", "XL"), row("GY-B", "XL"));
        labels.localize(matrix);
        assertThat(matrix).isEqualTo(expected);
        labels.localize(matrix);
        assertThat(matrix).isEqualTo(expected);
        assertThat(ProductPrintPhSalesLabels.styleName("风铃衫", "A15")).isEqualTo("A15");
        assertThat(ProductPrintPhSalesLabels.colorName("烟水绿", "TEAL-06")).isEqualTo("TEAL-06");
    }

    @Test void rejectsTwoSelectedColorsThatEvenTheirFallbackCodesCannotDistinguish() {
        var labels = labels("GY", "GY");
        assertThatThrownBy(() -> labels.localize(List.of(row("灰色", "加大号"), row("Gray", "加大号"))))
                .isInstanceOf(BusinessException.class).hasMessageContaining("英文显示重复");
    }
}
