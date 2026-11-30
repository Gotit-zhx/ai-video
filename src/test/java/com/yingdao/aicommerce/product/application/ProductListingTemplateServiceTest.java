package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.auth.PlatformPrincipal;
import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ProductListingTemplateServiceTest {
    @Test void batchChartOverridesTemplateWithoutChangingItsSnapshot() {
        var snapshot=Map.<String,Object>of("enabled",true,"sizeChartImageKey","shared-chart");
        var body=new LinkedHashMap<String,Object>(Map.of("sizeChartImageKey","batch-chart"));
        ProductListingTemplateService.apply(body,snapshot);
        assertEquals("batch-chart",ProductListingTemplateService.sizeChartImageKey(body));
        assertEquals("shared-chart",snapshot.get("sizeChartImageKey"));
        body.remove("sizeChartImageKey");
        assertEquals("shared-chart",ProductListingTemplateService.sizeChartImageKey(body));
    }
    @Test void templateChartIsCapturedInSnapshotAndDisabledTemplateNeverSuppliesIt() {
        var service=spy(new ProductListingTemplateService(mock(JdbcTemplate.class),new ObjectMapper()));
        var configured=new ProductListingTemplateService.Template("SHOPEE","Template",true,"Text",
                BigDecimal.ONE,BigDecimal.ONE,BigDecimal.ONE,BigDecimal.ONE,3,"tenant/chart");
        doReturn(configured).when(service).get("org-a","SHOPEE","CAPTURE");
        var snapshot=service.snapshot("org-a","SHOPEE",capture("{}"));
        assertEquals("tenant/chart",snapshot.get("sizeChartImageKey"));
        assertEquals("tenant/chart",ProductListingTemplateService.sizeChartImageKey(Map.of("listingTemplateSnapshot",snapshot)));
        assertEquals("",ProductListingTemplateService.sizeChartImageKey(Map.of(
                "listingTemplateSnapshot",Map.of("enabled",false,"sizeChartImageKey","tenant/chart"))));
    }
    @Test void producedPrintUsesTheSelectedStylesChartForEachPlatform() {
        var db = mock(JdbcTemplate.class);
        var json = new ObjectMapper();
        var service = new ProductListingTemplateService(db, json);
        var scope = "30a96487-b38d-46cb-a4eb-c35d60db4564";
        var capture = new ProductCapture("org-a", "user", "print-production-hash", "hash", "SHOPEE",
                "https://shopee.ph/p", null, "1", "Printed T-shirt", "Cotton shirt", "Women > T-shirts",
                null, "PHP", BigDecimal.TEN, BigDecimal.TEN, "{}",
                json.writeValueAsString(Map.of("printProductionTemplateId", scope,
                        "printSizeMeasurements", List.of("M  Chest 94 cm / Length 65 cm"))));
        var shopee = new ProductListingTemplateService.Template("SHOPEE", "Shopee", true, "Text",
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, 3, "shopee-chart");
        var tiktok = new ProductListingTemplateService.Template("TIKTOK_SHOP", "TikTok", false, "",
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, 4, "tiktok-chart");
        when(db.query(contains("capture_template_id=?"), any(RowMapper.class), eq("org-a"), eq("SHOPEE"), eq("CAPTURE"), eq(scope)))
                .thenReturn(List.of(shopee));
        when(db.query(contains("capture_template_id=?"), any(RowMapper.class), eq("org-a"), eq("TIKTOK_SHOP"), eq("CAPTURE"), eq(scope)))
                .thenReturn(List.of(tiktok));
        for (var template : List.of(shopee, tiktok)) {
            var body = new LinkedHashMap<String, Object>();
            ProductListingTemplateService.apply(body, service.snapshot("org-a", template.platform(), capture));
            assertEquals(template.sizeChartImageKey(), ProductListingTemplateService.sizeChartImageKey(body));
            assertEquals((template.enabled() ? "Text" : "Cotton shirt")
                            + "\n\nSize measurements\nM  Chest 94 cm / Length 65 cm",
                    ProductListingTemplateService.publicationDescription(capture, body));
        }
    }
    @Test void v2PrefersStoredDescriptionRegardlessOfTheParcelSwitch() {
        var db = mock(JdbcTemplate.class);
        var service = new ProductListingTemplateService(db, new ObjectMapper());
        var selected = new ProductListingTemplateService.Template("TIKTOK_SHOP", "Style A", false, "Saved description",
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, 5, null);
        when(db.query(contains("capture_template_id=?"), any(RowMapper.class), eq("org-a"), eq("TIKTOK_SHOP"), eq("CAPTURE"), eq("style-a")))
                .thenReturn(List.of(selected));
        var snapshot = service.snapshot("org-a", "TIKTOK", printCapture());
        assertEquals("Saved description", snapshot.get("description"));
        assertEquals(false, snapshot.get("enabled"));
        var body = new LinkedHashMap<String,Object>(Map.of("weightGrams", "350"));
        ProductListingTemplateService.apply(body, snapshot);
        assertEquals("350", body.get("weightGrams"));
        assertEquals("Saved description", ProductListingTemplateService.publicationDescription(printCapture(), body));
    }

    @Test void v2UnsavedStyleCanUseTheCompanyDescriptionEvenWithParcelsDisabled() {
        var db = mock(JdbcTemplate.class);
        var service = new ProductListingTemplateService(db, new ObjectMapper());
        var common = new ProductListingTemplateService.Template("TIKTOK_SHOP", "Shared", false, "Shared description",
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, 2);
        when(db.query(contains("capture_template_id=''"), any(RowMapper.class), eq("org-a"), eq("TIKTOK_SHOP"), eq("CAPTURE")))
                .thenReturn(List.of(common));
        var snapshot = service.snapshot("org-a", "TIKTOK", printCapture());
        assertEquals("Shared description", snapshot.get("description"));
        assertFalse(snapshot.containsKey("weightGrams"));
        assertEquals("source description", service.snapshot("org-a","TIKTOK",capture("{}")).get("description"));
    }

    private ProductCapture printCapture() {
        return new ProductCapture("org-a","user","print-production-hash","fingerprint","SHOPEE","https://shopee.ph/p",null,"1",
                "Printed T-shirt","source description","Women > T-shirts",null,"PHP",BigDecimal.TEN,BigDecimal.TEN,
                "{}", "{\"printProductionTemplateId\":\"style-a\"}");
    }
    @Test void sourceMeasurementsSurviveMarketingDescriptionReplacement() {
        var json=new ObjectMapper();
        var original="Size (cm) Chest Length\\nS 80 55\\nM 84 57";
        var capture=capture(json.writeValueAsString(Map.of("originalDescription",original,"listingTemplate",Map.of("version",2))));
        assertEquals(original,ProductListingTemplateService.sourceDescription(capture,json));
        assertEquals("source description",ProductListingTemplateService.sourceDescription(capture("{}"),json));
    }
    private PlatformPrincipal principal(String org, String permission) {
        return new PlatformPrincipal("user",org,org,"name","Name","",true,List.of(),List.of(permission));
    }
    private ProductCapture capture(String normalized) {
        return new ProductCapture("org-a","user","capture-key","fingerprint","SHOPEE","https://shopee.ph/p",null,"1",
                "Women Short Sleeve Cotton T-shirt","source description","Women > T-shirts",null,"PHP",
                BigDecimal.TEN,BigDecimal.TEN,normalized,"{}");
    }
    @Test void defaultShopeeHasExactFixedParcelAndCleanDescriptionWhileTikTokIsIndependent() {
        var db = mock(JdbcTemplate.class);
        var service = new ProductListingTemplateService(db,new ObjectMapper());
        var shopee = service.get("org-a","SHOPEE");
        assertTrue(shopee.enabled());
        assertEquals(new BigDecimal("200"),shopee.weightGrams());
        assertEquals(new BigDecimal("5"),shopee.packageLengthCm());
        assertEquals(new BigDecimal("25"),shopee.packageWidthCm());
        assertEquals(new BigDecimal("25"),shopee.packageHeightCm());
        assertTrue(shopee.description().endsWith("CurveLuxe PH — “Stretch. Slay.”"));
        assertFalse(shopee.description().contains("无法匹配"));
        assertFalse(service.get("org-b","TIKTOK").enabled());
        verify(db).query(anyString(),any(RowMapper.class),eq("org-a"),eq("SHOPEE"),eq("CAPTURE"));
        verify(db).query(anyString(),any(RowMapper.class),eq("org-b"),eq("TIKTOK_SHOP"),eq("CAPTURE"));
    }
    @Test void savedStyleListingConfigIsIsolatedAndUnsavedStyleStartsWithCurrentCompanyValues() {
        var db = mock(JdbcTemplate.class);
        var service = new ProductListingTemplateService(db, new ObjectMapper());
        var user = principal("org-a", "product:edit");
        var shared = new ProductListingTemplateService.Template("SHOPEE", "Shared", true, "Shared detail",
                BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, 4);
        var own = new ProductListingTemplateService.Template("SHOPEE", "Style A", true, "Own detail",
                BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, 1);
        when(db.query(contains("capture_template_id=''"), any(RowMapper.class), eq("org-a"), eq("SHOPEE"), eq("CAPTURE")))
                .thenReturn(List.of(shared));
        when(db.query(contains("capture_template_id=?"), any(RowMapper.class), eq("org-a"), eq("SHOPEE"), eq("CAPTURE"), eq("style-a")))
                .thenReturn(List.of(own));
        var body = new LinkedHashMap<String, Object>(Map.of("name", "Style A", "enabled", true,
                "description", "Own detail", "weightGrams", "10", "packageLengthCm", "1", "packageWidthCm", "1",
                "packageHeightCm", "1", "version", 0, "sizeChartImageKey", ""));
        when(db.update(contains("INSERT IGNORE INTO product_listing_templates"), eq("org-a"), eq("SHOPEE"),
                eq("CAPTURE"), eq("style-a"), eq("Style A"), eq(true), eq("Own detail"), isNull(),
                any(BigDecimal.class), any(BigDecimal.class), any(BigDecimal.class), any(BigDecimal.class), eq("user")))
                .thenReturn(1);

        assertEquals(own, service.save("SHOPEE", body, user, "style-a"));
        assertEquals(own, service.list(user, "style-a").getFirst());
        var other = service.list(user, "style-b").getFirst();
        assertEquals("Shared detail", other.description());
        assertEquals(0L, other.version());
        assertEquals(shared, service.list(user).getFirst());
    }

    @Test void unauthorizedReadAndReadOnlyWriteNeverTouchDatabase() {
        var db=mock(JdbcTemplate.class);
        var service=new ProductListingTemplateService(db,new ObjectMapper());
        assertThrows(BusinessException.class,()->service.list(principal("org-a","hr:access")));
        assertThrows(BusinessException.class,()->service.save("SHOPEE",Map.of(),principal("org-a","product:view")));
        verifyNoInteractions(db);
    }
    @Test void invalidDimensionsAndVersionFailBeforeDatabaseWrite() {
        var db=mock(JdbcTemplate.class);
        var service=new ProductListingTemplateService(db,new ObjectMapper());
        var body=new LinkedHashMap<String,Object>(Map.of("name","Template","enabled",true,
                "description","Detail","weightGrams","200","packageLengthCm","5","packageWidthCm","25","packageHeightCm","25","version",0));
        for (String value:List.of("0","-1","NaN","0.0001","1000001")) {
            body.put("weightGrams",value);
            assertThrows(BusinessException.class,()->service.save("SHOPEE",body,principal("org-a","product:edit")));
        }
        verifyNoInteractions(db);
    }
    @Test void captureConversionKeepsOriginalFactsAndCrossPlatformUsesOriginalDescription() {
        var service=new ProductListingTemplateService(mock(JdbcTemplate.class),new ObjectMapper());
        var data=new LinkedHashMap<String,Object>();
        data.put("description","Sleeve length: short sleeved Collar: Round neck");
        data.put("attributes",Map.of("Neckline","Others")); data.put("weightGrams","350"); data.put("skus",List.of("sku"));
        service.applyCapture("org-a","SHOPEE",data);
        assertEquals(ProductListingTemplateService.SHOPEE_DESCRIPTION,data.get("description"));
        assertEquals("Sleeve length: short sleeved Collar: Round neck",data.get("originalDescription"));
        assertEquals("350",data.get("weightGrams")); assertEquals(List.of("sku"),data.get("skus"));
        try {
            var snapshot=service.snapshot("org-a","TIKTOK",capture(new ObjectMapper().writeValueAsString(data)));
            assertFalse((Boolean)snapshot.get("enabled"));
            assertEquals(data.get("originalDescription"),snapshot.get("description"));
            assertFalse(snapshot.containsKey("weightGrams"));
        } catch(Exception e) { fail(e); }
    }
    @Test void serverOwnedSnapshotOverridesParcelFieldsAndProvidesActualProviderDescription() {
        var service=new ProductListingTemplateService(mock(JdbcTemplate.class),new ObjectMapper());
        var capture=capture("{}"); var body=new LinkedHashMap<String,Object>();
        body.put("weightGrams","999"); body.put("listingTemplateSnapshot",Map.of("description","forged"));
        ProductListingTemplateService.apply(body,service.snapshot("org-a","SHOPEE",capture));
        assertEquals("200",body.get("weightGrams"));
        assertEquals(ProductListingTemplateService.SHOPEE_DESCRIPTION,ProductListingTemplateService.publicationDescription(capture,body));
        ProductListingTemplateService.apply(body,Map.of());
        assertFalse(body.containsKey("listingTemplateSnapshot"));
    }
    @Test void persistedWorkflowSnapshotIsTenantScopedAndCannotChangeWithCurrentConfiguration() {
        var db=mock(JdbcTemplate.class); var service=spy(new ProductListingTemplateService(db,new ObjectMapper()));
        var snapshot=Map.<String,Object>of("enabled",true,"description","saved","weightGrams","200");
        when(db.query(anyString(),any(RowMapper.class),eq("org-a"),eq("capture-a"),eq("workflow-key")))
                .thenReturn(List.of(Map.of("listingTemplateSnapshot",snapshot)));
        assertEquals(snapshot,service.publishSnapshot("org-a","capture-a","workflow-key","SHOPEE","shop-a",capture("{}")));
        verify(service,never()).get(anyString(),anyString());
    }

    @Test void v2PublishUsesTheQueuedDescriptionAcrossTemplateEdits() {
        var db = mock(JdbcTemplate.class);
        var service = new ProductListingTemplateService(db, new ObjectMapper());
        String workflow = "60d15765-273c-4339-8110-42d8bc511474";
        var snapshot = Map.<String,Object>of("enabled", false, "description", "Queued text", "captureTemplateId", "style-a");
        when(db.query(contains("id=? AND destination_platform=?"),any(RowMapper.class),
                eq("org-a"),eq("capture-a"),eq(workflow),eq("TIKTOK"),eq("shop-a"),eq("shop-a")))
                .thenReturn(List.of(Map.of("listingTemplateSnapshot",snapshot)));
        assertEquals(snapshot,service.publishSnapshot("org-a","capture-a","wf-"+workflow+"-publish","TIKTOK","shop-a",printCapture()));
        verify(db).query(contains("shop_id=?"),any(RowMapper.class),
                eq("org-a"),eq("capture-a"),eq(workflow),eq("TIKTOK"),eq("shop-a"),eq("shop-a"));
        verifyNoMoreInteractions(db);
    }
}
