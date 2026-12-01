package com.yingdao.aicommerce.product.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yingdao.aicommerce.product.domain.ProductCaptureSku;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface ProductCaptureSkuMapper extends BaseMapper<ProductCaptureSku> {
    // A concurrent duplicate insert can commit after the preparation transaction's first consistent read.
    @Select("""
            SELECT sku_key, seller_sku, attributes_json FROM product_capture_skus
            WHERE organization_id = #{organizationId} AND capture_id = #{captureId}
            ORDER BY sort_order, id FOR SHARE
            """)
    List<ProductCaptureSku> selectPrintDraftSkus(@Param("organizationId") String organizationId,
                                                @Param("captureId") String captureId);
}
