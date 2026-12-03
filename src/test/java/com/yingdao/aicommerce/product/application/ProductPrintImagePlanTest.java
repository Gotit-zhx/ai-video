package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import com.yingdao.aicommerce.product.domain.ProductCaptureSku;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProductPrintImagePlanTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ProductCapture capture = mock(ProductCapture.class);

    @Test void scopedPostersAndTemplateColorsReachUploadWithOnlyMatchedSourceVariants() {
        var black = sku("black-m", "BLACK/1", "Medium", "319", 0);
        var sameBlack = sku("second-print-m", "BLACK/2", "Medium", "319", 0);
        var red = sku("red-l", "RED", "Large", "269", 8);
        var blue = sku("blue-s", "Blue", "Small", "499", 3);
        var detail = detail(List.of(black, sameBlack, red, blue));
        var plan = ProductPrintImagePlan.create(detail, Map.of("name", "风格模板", "images", List.of(
                Map.of("storageKey", "pose", "width", 1536, "height", 1024, "analysis", ProductMainImageStylePolicyTest.analysis()),
                Map.of("storageKey", "size-sheet", "width", 1024, "height", 1024, "analysis", ProductMainImageStylePolicyTest.originalAnalysis()),
                Map.of("storageKey", "detail", "width", 1024, "height", 1536, "analysis", ProductMainImageStylePolicyTest.analysis())
        )), style(), "", json);
        assertEquals(List.of("pose", "detail", "size-sheet"), plan.slots().subList(0, 3).stream()
                .map(ProductPrintImagePlan.Slot::referenceKey).toList());
        assertEquals("PRINT_1536x1024", plan.slots().getFirst().size());
        assertTrue(plan.slots().get(2).original());
        assertEquals(List.of("颜色 · 黑", "颜色 · 红"), plan.slots().subList(3, 5).stream().map(ProductPrintImagePlan.Slot::label).toList());
        assertTrue(plan.slots().get(4).prompt().contains("#81151B"));

        var upload = upload(plan, detail.skus());
        assertEquals(List.of("template:A01-BK-M-AB12CD34", "template:A01-RED-L-AB12CD34"),
                upload.stream().map(ProductCaptureSku::getSkuKey).toList());
        assertEquals(List.of("A01-BK-M-AB12CD34", "A01-RED-L-AB12CD34"),
                upload.stream().map(ProductCaptureSku::getSellerSku).toList());
        assertEquals(List.of(0, 8), upload.stream().map(ProductCaptureSku::getStock).toList());
        assertEquals(black.getPrice(), upload.getFirst().getPrice());
        assertEquals(red.getPrice(), upload.getLast().getPrice());
        assertEquals("黑", json.readTree(upload.getFirst().getAttributesJson()).get("Color").asText());
        assertEquals("Large", json.readTree(upload.getLast().getAttributesJson()).get("Size").asText());
    }

    @Test void plainBackUsesTheBlankStyleImageWhileFrontAndMixedPostersKeepTheirOwnReferences() {
        var front = ProductMainImageStylePolicyTest.analysis();
        var back = new java.util.LinkedHashMap<>(front);
        back.put("blankBackRegions", List.of(0));
        var mixed = ProductMainImageStylePolicyTest.colorAnalysis();
        mixed.put("blankBackRegions", List.of(1));
        var photos = List.of(front, back, mixed, ProductMainImageStylePolicyTest.originalAnalysis());
        var templates = new java.util.ArrayList<Map<String, Object>>();
        for (int i = 0; i < photos.size(); i++)
            templates.add(Map.of("storageKey", "photo-" + i, "width", 1024, "height", 1024, "analysis", photos.get(i)));
        var plan = ProductPrintImagePlan.create(detail(List.of(sku("red-l", "RED", "Large", "269", 8))),
                Map.of("name", "SWEET A10", "images", templates), style(), "", json, () -> "clean-red-A10");
        var gallery = plan.slots().subList(0, 4);
        assertEquals(List.of("photo-0", "photo-1", "photo-2", "photo-3"), gallery.stream()
                .map(ProductPrintImagePlan.Slot::referenceKey).toList());
        assertEquals(List.of(false, false, false, true), gallery.stream().map(ProductPrintImagePlan.Slot::original).toList());
        assertTrue(gallery.get(1).blankBack());
        assertEquals("clean-red-A10", gallery.get(1).sourceKey());
        assertTrue(gallery.get(1).prompt().contains("图片1是所选版型的商品底图"));
        assertFalse(gallery.get(1).prompt().contains("Target garment"));
        assertNull(gallery.get(0).sourceKey());
        assertTrue(gallery.get(2).prompt().contains("blankBackRegions=[1]"));
        assertTrue(gallery.get(2).prompt().contains("正反面拼图逐格"));
    }

    @Test void existingSweetA10SingleUnprintedBackIgnoresOldRegenerationPrompt() {
        var analysis = ProductMainImageStylePolicyTest.analysis();
        analysis.put("productDescription", "待替换商品为模特身穿的深棕色短袖圆领上衣，以背面为主、略带侧面的角度展示，衣身呈修身轮廓，表面未见明显印花。模特的头发、皮肤、手臂与黑色下装属于穿搭和展示载体，不属于待替换商品。画面无独立商品小图或局部特写。");
        analysis.put("prompt", "请在模特所穿服装上复现{{product}}的印花和文字");
        var template = Map.<String,Object>of("images", List.of(Map.of("analysis", analysis, "storageKey", "back",
                "width", 1024, "height", 1024)));
        var detail = detail(List.of(sku("red-l", "RED", "Large", "269", 8)));
        when(capture.getTitle()).thenReturn("28 star print");
        var back = ProductPrintImagePlan.create(detail, template, style(), "", json, () -> "frozen-clean-red").slots().getFirst();
        assertTrue(back.blankBack());
        assertEquals("frozen-clean-red", back.sourceKey());
        assertEquals("back", back.referenceKey());
        assertFalse(back.prompt().contains("28"));
        assertFalse(back.prompt().contains("请在模特所穿服装上复现"));
        assertThrows(com.yingdao.aicommerce.common.exception.BusinessException.class,
                () -> ProductPrintImagePlan.create(detail, template, style(), "", json, () -> null));
        analysis.put("productDescription", "模特背面有大幅号码印花");
        assertFalse(ProductMainImageStylePolicy.blankBackOnly(analysis));
        analysis.put("productDescription", "白色无印花T恤，正面略侧身，后背被手臂遮挡");
        assertFalse(ProductMainImageStylePolicy.blankBackOnly(analysis));
    }

    @Test void confirmedBackPrintBindsEachPosterViewAndPublishesOnlyOneImagePerColor() {
        var detail = detail(List.of(sku("black-m", "BLACK", "M", "269", 8), sku("black-l", "BLACK", "L", "269", 8)));
        for (String frontResult : java.util.Arrays.asList("front-artwork", null)) {
            var side = new ProductPrintProductionService.PrintSideLayout("style", frontResult, "back-artwork", "front-png",
                    "back-png", "front-blank", "back-blank", "pair-png");
            when(capture.getRawData()).thenReturn(json.writeValueAsString(Map.of("printProductionTemplateId", "capture-template",
                    "printSkuSuffix", "AB12CD34", "printSideLayouts", List.of(side))));
            var front = ProductMainImageStylePolicyTest.analysis();
            front.put("productDescription", "T恤正面");
            var rear = ProductMainImageStylePolicyTest.analysis();
            rear.put("blankBackRegions", List.of(0));
            var templates = List.of(front, rear, ProductMainImageStylePolicyTest.colorAnalysis()).stream().map(analysis ->
                    Map.of("analysis", analysis, "storageKey", "poster", "width", 1024, "height", 1024)).toList();
            var plan = ProductPrintImagePlan.create(detail, Map.of("images", templates), style(), "", json);
            assertEquals(List.of("front-png", "back-png", "pair-png"), plan.slots().subList(0, 3).stream()
                    .map(ProductPrintImagePlan.Slot::sourceKey).toList());
            assertFalse(plan.slots().get(1).blankBack());
            assertTrue(plan.slots().get(1).prompt().contains("图片1是已确认的商品背面"));
            assertEquals(frontResult == null, plan.slots().getFirst().prompt().contains("正面为素色"));
            var work = plan.work();
            assertEquals(2, work.pairs().size());
            for (var pair : work.pairs()) {
                var image = plan.slots().get(pair.output());
                assertEquals(ProductPrintImagePlan.PAIRED_COLOR, image.size());
                assertEquals("front-png", work.slots().get(pair.front()).sourceKey());
                assertEquals("back-png", work.slots().get(pair.back()).sourceKey());
                assertTrue(work.slots().get(pair.front()).prompt().contains("正面"));
                assertEquals(ProductPrintImagePlan.FLATLAY_FACE, work.slots().get(pair.back()).size());
                assertTrue(work.slots().get(pair.back()).prompt().contains("透明 PNG"));
                assertFalse(work.slots().get(pair.back()).prompt().contains("保持原版型、角度、背景"));
                assertTrue(work.slots().get(pair.back()).prompt().contains("背面"));
            }
            var skus = upload(plan, detail.skus());
            assertEquals(4, skus.size());
            assertEquals(skus.get(0).getImageUrl(), skus.get(1).getImageUrl());
            assertEquals(skus.get(2).getImageUrl(), skus.get(3).getImageUrl());
            assertNotEquals(skus.get(0).getImageUrl(), skus.get(2).getImageUrl());
        }
    }

    @Test void originalPairSnapshotsKeepTheirHistoricModelPromptsAndDurableChildJobIds() {
        var old = new ProductPrintImagePlan.Slot("颜色 · 红", List.of(), "红色规格图", "PRINT_COLOR_PAIR", "back", "front");
        var face = new ProductPrintImagePlan("历史任务", List.of(old)).work().slots().get(2);
        var original = new ProductPrintImagePlan.Slot("颜色 · 红 · 背面", List.of(),
                "只展示参考图中的背面。已有印花完全保留；原本素色的区域保持素色。\n红色规格图", "PRINT_COMPOSITION_1", null, "back");
        assertEquals(original.jobId("org", "capture", 2, json), face.jobId("org", "capture", 2, json));
    }

    @Test void additionalBackBlankWithoutABackPrintKeepsColorImagesSingleSided() {
        var detail = detail(List.of(sku("black", "BLACK", "M", "269", 1)));
        var side = new ProductPrintProductionService.PrintSideLayout("style", "art", null, "front-png", null,
                "front-blank", "back-blank", null);
        when(capture.getRawData()).thenReturn(json.writeValueAsString(Map.of("printProductionTemplateId", "template",
                "printSkuSuffix", "AB12CD34", "printSideLayouts", List.of(side))));
        var plan = ProductPrintImagePlan.create(detail, Map.of(), style(), "", json);
        assertTrue(plan.work().pairs().isEmpty());
        assertTrue(plan.slots().stream().allMatch(slot -> ProductPrintImagePlan.MOCKUP.equals(slot.size())));
    }

    private List<ProductCaptureSku> upload(ProductPrintImagePlan plan, List<ProductCaptureSku> sourceSkus) {
        var db = mock(JdbcTemplate.class);
        var archive = mock(CommerceImageArchive.class);
        var assets = new ProductMainImageAssets(db, archive, json, mock(ProductMainImageTemplateService.class));
        var workflow = "87654321-1234-1234-1234-123456789012";
        var request = Map.<String,Object>of("printDirectListing", true, "shopId", "shop",
                "destinationPlatform", "SHOPEE", "idempotencyKey", "wf-" + workflow + "-publish");
        when(db.queryForList(contains("AND shop_id=? AND destination_platform=?"), eq(workflow), eq("org"),
                eq("capture"), eq("shop"), eq("SHOPEE"))).thenReturn(List.of(Map.of("request_json",
                json.writeValueAsString(Map.of("printDirectListing", true, ProductPrintImagePlan.SNAPSHOT, plan)))));
        for (int index = 0; index < plan.slots().size(); index++) {
            String id = plan.jobId(capture, index, json);
            when(db.queryForList(contains("status='READY'"), eq(id), eq("org"), eq("capture")))
                    .thenReturn(List.of(Map.of("storage_key", id)));
            when(archive.read("org", id)).thenReturn(new CommerceDesignImageGateway.Reference("image/png", "aW1hZ2U="));
        }

        List<ProductCaptureImage> gallery = assets.gallery(capture, request);
        assertEquals(plan.slots().stream().map(slot -> slot.variants().isEmpty() ? "MAIN" : "VARIANT").toList(),
                gallery.stream().map(ProductCaptureImage::getRoleName).toList());
        return assets.assignPrintColorImages(sourceSkus, gallery);
    }

    @Test void missingTemplateColorInheritsSourceSizesAndOffers() {
        var detail = detail(List.of(
                sku("black-m", "BLACK", "M", "249", 0),
                sku("black-xl", "BLACK", "XL(65-75KG)", "259", 8),
                sku("white-m", "WHITE", "M", "219", 3)
        ));
        var plan = ProductPrintImagePlan.create(detail, Map.of(), style(), "", json);
        assertEquals(List.of("商品主图", "颜色 · 黑", "颜色 · 红"),
                plan.slots().stream().map(ProductPrintImagePlan.Slot::label).toList());
        var upload = upload(plan, detail.skus());
        assertEquals(List.of("A01-BK-M-AB12CD34", "A01-BK-XL-AB12CD34", "A01-RED-M-AB12CD34", "A01-RED-XL-AB12CD34"),
                upload.stream().map(ProductCaptureSku::getSellerSku).toList());
        assertEquals(4, upload.stream().map(ProductCaptureSku::getSkuKey).distinct().count());
        assertEquals(List.of(0, 8, 0, 8), upload.stream().map(ProductCaptureSku::getStock).toList());
        assertEquals(List.of(249, 259, 249, 259), upload.stream().map(sku -> sku.getPrice().intValueExact()).toList());
        assertEquals(upload.get(2).getImageUrl(), upload.get(3).getImageUrl());
        assertNotEquals(upload.getFirst().getImageUrl(), upload.getLast().getImageUrl());
    }

    @Test void missingTemplateSizeUsesSameSizeThenSameColorThenFirstSourceOffer() {
        var base = style();
        var xl = new ProductCaptureTemplateService.Size("xl", "XL", "XL", null, null, null, null);
        var xxl = new ProductCaptureTemplateService.Size("xxl", "XXL", "XXL", null, null, null, null);
        var style = new ProductCaptureTemplateService.VariantView(base.id(), base.name(), null, null, null,
                base.colors(), "A01", List.of(xl, xxl));
        var detail = detail(List.of(
                sku("white-xl", "WHITE", "XL(65-75KG)", "219", 2),
                sku("black-m", "BLACK", "M", "249", 0)
        ));
        var plan = ProductPrintImagePlan.create(detail, Map.of(), style, "", json);
        var variants = plan.slots().stream().flatMap(slot -> slot.variants().stream()).toList();
        assertEquals(List.of("white-xl", "black-m", "white-xl", "white-xl"),
                variants.stream().map(ProductPrintImagePlan.Variant::offerKey).toList());
        var upload = upload(plan, detail.skus());
        assertEquals(List.of("A01-BK-XL-AB12CD34", "A01-BK-XXL-AB12CD34", "A01-RED-XL-AB12CD34", "A01-RED-XXL-AB12CD34"),
                upload.stream().map(ProductCaptureSku::getSellerSku).toList());
        assertEquals(List.of(2, 0, 2, 2), upload.stream().map(ProductCaptureSku::getStock).toList());
        assertEquals(List.of(219, 249, 219, 219), upload.stream().map(sku -> sku.getPrice().intValueExact()).toList());
        assertEquals(Map.of("Color", "红", "Size", "XXL"),
                json.readValue(upload.getLast().getAttributesJson(), Map.class));
    }

    @Test void legacySnapshotsUseTheirExistingSourceSkuKey() {
        var old = json.readValue("""
                {"key":"black-m","sku":"A01-BK-M-AB12CD34","color":"黑","size":"M","attributes":{"Color":"黑","Size":"M"}}
                """, ProductPrintImagePlan.Variant.class);
        assertEquals("black-m", old.offerKey());
    }

    @Test void matchingSourcePrintsUsePriceAndStockFromTheFirstCollectedOffer() {
        var black = sku("black", "BLACK/1", "M", "319", 0);
        var sameBlack = sku("second-print", "BLACK/2", "M", "389", 7);
        var detail = detail(List.of(black, sameBlack));
        var plan = ProductPrintImagePlan.create(detail, Map.of(), style(), "", json);
        var upload = upload(plan, detail.skus());
        assertEquals(List.of("A01-BK-M-AB12CD34", "A01-RED-M-AB12CD34"),
                upload.stream().map(ProductCaptureSku::getSellerSku).toList());
        assertEquals(List.of(0, 0), upload.stream().map(ProductCaptureSku::getStock).toList());
        assertEquals(List.of(319, 319), upload.stream().map(sku -> sku.getPrice().intValueExact()).toList());
    }

    @Test void onlyTheTemplateSizeIsUploadedWithItsShortCode() {
        var base = style();
        var xl = new ProductCaptureTemplateService.Size("xl", "xl", "XL", null, null, null, null);
        var style = new ProductCaptureTemplateService.VariantView(base.id(), base.name(), null, null, null,
                base.colors(), "A01", List.of(xl));
        var detail = detail(List.of(
                sku("black-s", "BLACK/1", "S(35-40KG)", "319", 3),
                sku("black-xl", "BLACK/1", "XL(65-75KG)", "389", 0),
                sku("black-xl-other-print", "BLACK/2", "XL (65-75KG)", "389", 0),
                sku("red-xl", "RED", "XL(65-75KG)", "269", 8),
                sku("red-xxl", "RED", "XXL(75-85KG)", "419", 4)
        ));
        var plan = ProductPrintImagePlan.create(detail, Map.of(), style, "", json);
        var selected = plan.slots().stream().flatMap(slot -> slot.variants().stream()).toList();
        assertEquals(List.of("black-xl", "red-xl"), selected.stream().map(ProductPrintImagePlan.Variant::offerKey).toList());
        assertEquals(List.of("A01-BK-XL-AB12CD34", "A01-RED-XL-AB12CD34"),
                selected.stream().map(ProductPrintImagePlan.Variant::sku).toList());
        assertTrue(selected.stream().allMatch(sku -> "XL".equals(sku.attributes().get("Size"))));
        assertEquals("S", ProductPrintImagePlan.sizeToken("S(35-40KG)"));
        assertEquals("XXL", ProductPrintImagePlan.sizeToken("XXL(75-85KG)"));
        assertEquals("XXXL", ProductPrintImagePlan.sizeToken("XXXL(85-100KG)"));
    }

    private ProductCaptureService.CaptureDetail detail(List<ProductCaptureSku> skus) {
        when(capture.getId()).thenReturn("capture");
        when(capture.getOrganizationId()).thenReturn("org");
        when(capture.getTitle()).thenReturn("Target garment");
        when(capture.getIdempotencyKey()).thenReturn("print-production-test");
        when(capture.getRawData()).thenReturn(json.writeValueAsString(Map.of(
                "printProductionTemplateId", "capture-template", "printSkuSuffix", "AB12CD34", "printSkuOrder", "STYLE_COLOR_SIZE")));
        return new ProductCaptureService.CaptureDetail(capture, skus, List.of(), List.of(), Map.of(), Map.of());
    }

    private ProductCaptureTemplateService.VariantView style() {
        return new ProductCaptureTemplateService.VariantView("style", "Tee", null, null, null, List.of(
                new ProductCaptureTemplateService.Color("black", "黑", "#0A0A0A", "BK"),
                new ProductCaptureTemplateService.Color("red", "红", "#81151B", "RED")), "A01",
                List.of());
    }

    private ProductCaptureSku sku(String key, String color, String size, String price, int stock) {
        return new ProductCaptureSku("org", "capture", key, key, "A01-UNK-M-AB12CD34",
                color + " " + size, new BigDecimal(price), null, stock, null, "", json.writeValueAsString(
                Map.of("Color", color, "Size", size)), "{}", 0);
    }
}
