package com.yingdao.aicommerce.product.application;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.yingdao.aicommerce.auth.PlatformPrincipal;
import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.application.provider.DryRunProductPublishingProvider;
import com.yingdao.aicommerce.product.application.provider.ProductEnrichmentProvider;
import com.yingdao.aicommerce.product.application.provider.ProductEnrichmentRegistry;
import com.yingdao.aicommerce.product.application.provider.ProductPublishingRegistry;
import com.yingdao.aicommerce.product.application.provider.WatermarkRemovalProvider;
import com.yingdao.aicommerce.product.application.provider.WatermarkRemovalRegistry;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.product.domain.ProductCaptureFieldSource;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import com.yingdao.aicommerce.product.domain.ProductCaptureSku;
import com.yingdao.aicommerce.product.domain.ProductImageProcessingJob;
import com.yingdao.aicommerce.product.domain.ProductPublishAudit;
import com.yingdao.aicommerce.product.mapper.ProductCaptureFieldSourceMapper;
import com.yingdao.aicommerce.product.mapper.ProductCaptureImageMapper;
import com.yingdao.aicommerce.product.mapper.ProductCaptureMapper;
import com.yingdao.aicommerce.product.mapper.ProductCaptureSkuMapper;
import com.yingdao.aicommerce.product.mapper.ProductImageProcessingJobMapper;
import com.yingdao.aicommerce.product.mapper.ProductPublishAuditMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProductCaptureServiceTest {
    private static Map<String, String> assertColorSuffixes(List<String> codes, List<String> expectedPrefixes) {
        assertEquals(expectedPrefixes.size(), codes.size());
        var suffixes = new LinkedHashMap<String, String>();
        for (int i = 0; i < codes.size(); i++) {
            String code = codes.get(i);
            assertTrue(code.matches("[A-Z][0-9]{2}-[A-Z0-9]+-[A-Z0-9]+-[0-9A-F]{8}"), code);
            int lastDash = code.lastIndexOf('-');
            assertEquals(expectedPrefixes.get(i), code.substring(0, lastDash));
            String color = code.split("-")[1];
            String suffix = code.substring(lastDash + 1);
            String existing = suffixes.putIfAbsent(color, suffix);
            if (existing != null) assertEquals(existing, suffix, "Sizes of " + color + " must keep the same suffix");
        }
        assertEquals(suffixes.size(), new HashSet<>(suffixes.values()).size(),
                "Each color must have its own suffix: " + suffixes);
        return suffixes;
    }

    private ProductCaptureMapper captureMapper;
    private ProductCaptureSkuMapper skuMapper;
    private ProductCaptureImageMapper imageMapper;
    private ProductCaptureFieldSourceMapper fieldSourceMapper;
    private ProductPublishAuditMapper publishAuditMapper;
    private ProductImageProcessingJobMapper imageJobMapper;
    private ProductEnrichmentRegistry enrichmentRegistry;
    private ProductPublishingRegistry publishingRegistry;
    private WatermarkRemovalRegistry watermarkRegistry;
    private ProductCaptureService service;

    @BeforeEach
    void setUp() {
        captureMapper = mock(ProductCaptureMapper.class);
        skuMapper = mock(ProductCaptureSkuMapper.class);
        imageMapper = mock(ProductCaptureImageMapper.class);
        fieldSourceMapper = mock(ProductCaptureFieldSourceMapper.class);
        publishAuditMapper = mock(ProductPublishAuditMapper.class);
        imageJobMapper = mock(ProductImageProcessingJobMapper.class);
        enrichmentRegistry = mock(ProductEnrichmentRegistry.class);
        publishingRegistry = mock(ProductPublishingRegistry.class);
        watermarkRegistry = mock(WatermarkRemovalRegistry.class);
        when(enrichmentRegistry.enrich(anyString(), any(), any()))
                .thenReturn(ProductEnrichmentProvider.EnrichmentResult.empty());
        when(skuMapper.selectList(any())).thenReturn(List.of());
        when(imageMapper.selectList(any())).thenReturn(List.of());
        when(fieldSourceMapper.selectList(any())).thenReturn(List.of());
        when(captureMapper.updateById(any(ProductCapture.class))).thenReturn(1);
        service = new ProductCaptureService(
                captureMapper, skuMapper, imageMapper, fieldSourceMapper,
                imageJobMapper, publishAuditMapper,
                new ProductSourceUrlParser(), new SafeProductImageUrl(), enrichmentRegistry,
                watermarkRegistry, publishingRegistry, new ObjectMapper()
        );
    }

    private void storeDraftSkus() {
        var rows = new ArrayList<ProductCaptureSku>();
        when(skuMapper.insert(any(ProductCaptureSku.class))).thenAnswer(call -> {
            rows.add(call.getArgument(0));
            return 1;
        });
        when(skuMapper.selectPrintDraftSkus(anyString(), anyString())).thenAnswer(call -> rows.stream()
                .filter(row -> row.getOrganizationId().equals(call.getArgument(0)) && row.getCaptureId().equals(call.getArgument(1)))
                .sorted(java.util.Comparator.comparingInt(ProductCaptureSku::getSortOrder)).toList());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void printProductionCreatesAnApprovableDraftAndReusesItOnRetry(boolean sized) throws Exception {
        storeDraftSkus();
        var json = new ObjectMapper();
        var print = mock(ProductPrintCaptureService.class);
        var captureTemplates = mock(ProductCaptureTemplateService.class);
        var archive = mock(CommerceImageArchive.class);
        var naming = mock(ProductSkuNamingService.class);
        var user = new PlatformPrincipal("maker", "org-a", "org-a", "maker", "Maker", "",
                true, List.of(), List.of("product:edit", "product:publish"));
        var source = new ProductCapture(user.organizationId(), user.userId(), "print-source", "hash",
                "SHOPEE", "https://shopee.ph/product/1/2", "1", "2", "source", "Cotton shirt", "T-Shirts",
                null, "PHP", BigDecimal.TEN, BigDecimal.TEN, json.writeValueAsString(Map.of(
                        "skuCompleteness", Map.of("complete", true, "hasVariants", sized,
                                "variantDimensionCount", sized ? 2 : 0, "expectedCount", sized ? 2 : 1,
                                "capturedCount", sized ? 2 : 1))), "{}");
        source.assignPrintSource();
        String skuImage = "https://images.example.com/print.jpg";
        var first = new ProductCaptureSku("org-a", source.getId(), "first", "1", "old-1", "source one",
                BigDecimal.TEN, BigDecimal.TEN, 0, skuImage, "SKU",
                sized ? json.writeValueAsString(Map.of("Color", "黑色", "Size", "Small")) : "{}", "{}", 0);
        var second = new ProductCaptureSku("org-a", source.getId(), "second", "2", "old-2", "source two",
                BigDecimal.valueOf(20), BigDecimal.valueOf(25), null, skuImage, "SKU",
                json.writeValueAsString(Map.of("Color", "红色", "Size", "Medium")), "{}", 1);
        when(skuMapper.selectList(any())).thenReturn(sized ? List.of(first, second) : List.of(first));
        when(captureMapper.selectOne(any())).thenReturn(source, (ProductCapture) null);
        when(print.results(source.getId(), user)).thenReturn(List.of(
                new CommerceSampleService.CaptureResult("photo", "artwork", "READY", "/artwork.png", "", false)));
        var sizes = sized ? List.of(
                new ProductCaptureTemplateService.Size(java.util.UUID.randomUUID().toString(), "Small", "S",
                        BigDecimal.valueOf(88), BigDecimal.valueOf(62), null, null),
                new ProductCaptureTemplateService.Size(java.util.UUID.randomUUID().toString(), "Medium", "M",
                        BigDecimal.valueOf(94), BigDecimal.valueOf(65), null, null)) : List.<ProductCaptureTemplateService.Size>of();
        var colors = sized ? List.of(
                new ProductCaptureTemplateService.Color("black", "黑色", "#0A0A0A", "BK"),
                new ProductCaptureTemplateService.Color("red", "红色", "#81151B", "RED"))
                : List.<ProductCaptureTemplateService.Color>of();
        var variant = new ProductCaptureTemplateService.VariantView("variant", "T-shirt", "base", "/base.png",
                "base.png", colors, "A01", sizes);
        when(captureTemplates.requirePrintBase("style", user)).thenReturn(
                new ProductCaptureTemplateService.View("style", 3, "T-shirt", "", List.of(variant), false));
        when(archive.store(eq(user.organizationId()), any(byte[].class)))
                .thenReturn(new CommerceImageArchive.Archived("tenant/artwork", "hash", "image/png", 128));

        var image = new java.awt.image.BufferedImage(160, 160, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "PNG", png);
        var file = new org.springframework.mock.web.MockMultipartFile("image", "layout.png", "image/png", png.toByteArray());
        String compositionHash = CommerceImageArchive.sha(file.getBytes());
        when(naming.printCompositionCode(user.organizationId(), "artwork", compositionHash))
                .thenReturn(new ProductSkuNaming.PatternCode("Z99", "8F3A6C2D"));
        var settings = new ProductPrintProductionService.Settings("artwork", "style", 3L);
        var production = new ProductPrintProductionService(service, print, captureTemplates, archive,
                captureMapper, imageMapper, skuMapper, json, naming);
        var draft = production.prepare(source.getId(), settings, file, user);

        var saved = org.mockito.ArgumentCaptor.forClass(ProductCapture.class);
        var sku = org.mockito.ArgumentCaptor.forClass(ProductCaptureSku.class);
        var gallery = org.mockito.ArgumentCaptor.forClass(ProductCaptureImage.class);
        verify(captureMapper).insert(saved.capture());
        verify(skuMapper, times(sized ? 2 : 1)).insert(sku.capture());
        verify(imageMapper).insert(gallery.capture());
        assertEquals("READY", draft.status());
        assertEquals(sized ? 2 : 1, draft.skuCount());
        var skus = sku.getAllValues();
        assertEquals(0, skus.getFirst().getStock());
        assertEquals("source", draft.title());
        assertEquals("T-Shirts", saved.getValue().getCategoryName());
        assertEquals("PHP", saved.getValue().getCurrency());
        assertEquals("style", ProductPrintProductionService.templateId(saved.getValue(), json));
        assertEquals(List.of(), service.approvalMissingFields(saved.getValue(), skus, List.of(gallery.getValue())));
        if (sized) {
            assertEquals(Map.of("Color", "黑色", "Size", "Small"), json.readValue(skus.getFirst().getAttributesJson(), Map.class));
            assertEquals(Map.of("Color", "红色", "Size", "Medium"), json.readValue(skus.getLast().getAttributesJson(), Map.class));
            assertColorSuffixes(skus.stream().map(ProductCaptureSku::getSellerSku).toList(),
                    List.of("A01-BK-S", "A01-RED-M"));
            assertEquals(999, skus.getLast().getStock());
            assertEquals(BigDecimal.valueOf(20), skus.getLast().getPrice());
            assertEquals(BigDecimal.valueOf(25), skus.getLast().getOriginalPrice());
            assertEquals("2", skus.getLast().getExternalSkuId());
            assertTrue(ProductPrintProductionService.sharedColorImage(saved.getValue(), json));
            var publisher = new ProductPublicationSkuNaming(naming, json);
            var styleOverride = Map.<String, Object>of("merchantStyleCode", "B02");
            var overrides = publisher.apply(saved.getValue(), skus, styleOverride);
            assertEquals(skus.stream().map(row -> row.getSellerSku().replaceFirst("^A01-", "B02-")).toList(),
                    overrides.stream().map(ProductCaptureSku::getSellerSku).toList());
            var wrongColorSuffix = skus.getLast().forPublication("A01-RED-M-" + skus.getFirst().getSellerSku().split("-")[3]);
            assertThrows(BusinessException.class, () -> publisher.apply(saved.getValue(), List.of(wrongColorSuffix), styleOverride));
            var detail = new ProductCaptureService.CaptureDetail(saved.getValue(), skus, List.of(gallery.getValue()),
                    List.of(), Map.of(), Map.of());
            var plan = ProductPrintImagePlan.create(detail, Map.of(), variant, "B02", json);
            var planned = plan.slots().stream().flatMap(slot -> slot.variants().stream())
                    .map(ProductPrintImagePlan.Variant::sku).toList();
            var byColor = assertColorSuffixes(planned, List.of("B02-BK-S", "B02-BK-M", "B02-RED-S", "B02-RED-M"));
            assertEquals(byColor.get("BK"), skus.getFirst().getSellerSku().split("-")[3]);
            assertEquals(byColor.get("RED"), skus.getLast().getSellerSku().split("-")[3]);
            assertEquals(List.of("Small  Chest 88 cm / Length 62 cm", "Medium  Chest 94 cm / Length 65 cm"),
                    ProductPrintProductionService.sizeMeasurements(saved.getValue(), json));
        }
        when(captureMapper.selectOne(any())).thenReturn(source, saved.getValue());
        assertEquals(draft, production.prepare(source.getId(), settings, file, user));
        verify(captureMapper, times(1)).insert(any(ProductCapture.class));
        verify(naming).printCompositionCode(user.organizationId(), "artwork", compositionHash);

        image.setRGB(80, 80, 0xED0707);
        png.reset();
        javax.imageio.ImageIO.write(image, "PNG", png);
        var recolored = new org.springframework.mock.web.MockMultipartFile("image", "layout.png", "image/png", png.toByteArray());
        String recoloredHash = CommerceImageArchive.sha(recolored.getBytes());
        when(captureMapper.selectOne(any())).thenReturn(source, (ProductCapture) null);
        when(naming.printCompositionCode(user.organizationId(), "artwork", recoloredHash))
                .thenReturn(new ProductSkuNaming.PatternCode("Z98", "61E2F4A0"));
        var recoloredDraft = production.prepare(source.getId(), settings, recolored, user);

        var drafts = ArgumentCaptor.forClass(ProductCapture.class);
        verify(captureMapper, times(2)).insert(drafts.capture());
        assertEquals(recoloredDraft.id(), drafts.getValue().getId());
        assertEquals("61E2F4A0", ProductPrintProductionService.skuSuffix(drafts.getValue(), json));
        var allSkus = ArgumentCaptor.forClass(ProductCaptureSku.class);
        verify(skuMapper, times(sized ? 4 : 2)).insert(allSkus.capture());
        var recoloredCodes = allSkus.getAllValues().stream().filter(row -> recoloredDraft.id().equals(row.getCaptureId()))
                .map(ProductCaptureSku::getSellerSku).toList();
        var prefixes = skus.stream().map(ProductCaptureSku::getSellerSku)
                .map(code -> code.substring(0, code.lastIndexOf('-'))).toList();
        assertColorSuffixes(recoloredCodes, prefixes);
        for (int i = 0; i < skus.size(); i++) {
            assertNotEquals(skus.get(i).getSellerSku(), recoloredCodes.get(i),
                    "A different composition needs a different suffix for the same color and size");
        }
    }

    @Test
    void collectionPersistsMerchantCodesAndRetainsOriginalSkuFacts() {
        ProductSkuNamingService naming = mock(ProductSkuNamingService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "skuNaming", naming);
        when(naming.assign(eq("org-a"), anyString(), any(), any())).thenAnswer(call ->
                ProductSkuNaming.assign(call.getArgument(0), call.getArgument(1),
                        call.getArgument(2), call.getArgument(3), ignored -> new ProductSkuNaming.PatternCode("K58", "8F3A6C2D")));
        var source = completeSku("model-1", Map.of("Color", "Black", "Size", "M"));
        service.create(captureRequest(List.of(source), Map.of("complete", true, "expectedCount", 1,
                "capturedCount", 1, "source", "SHOPEE_PAGE_RESPONSE", "dimensionCount", 2)),
                "new-merchant-sku", principal("org-a"));
        var saved = ArgumentCaptor.forClass(ProductCaptureSku.class);
        verify(skuMapper).insert(saved.capture());
        assertTrue(saved.getValue().getSellerSku().matches("BK-K58-M-8F3A6C2D"));
        assertEquals("model-1", saved.getValue().getExternalSkuId());
        assertEquals(new BigDecimal("99.00"), saved.getValue().getPrice());
        assertEquals(8, saved.getValue().getStock());
        assertEquals(source.get("imageUrl"), saved.getValue().getImageUrl());
        assertTrue(saved.getValue().getSourceJson().contains("_merchantSkuNaming"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"SHOPEE,legacy,6", "UPLOAD,legacy,6",
            "UPLOAD,different,5", "UPLOAD,one-each,5", "UPLOAD,all,30"})
    void v2ImageOnlySourcesCreateTheConfiguredColorSizeSkus(String platform, String scenario, int count) throws Exception {
        storeDraftSkus();
        var json = new ObjectMapper();
        var print = mock(ProductPrintCaptureService.class);
        var templates = mock(ProductCaptureTemplateService.class);
        var listings = mock(ProductListingTemplateService.class);
        var archive = mock(CommerceImageArchive.class);
        var naming = mock(ProductSkuNamingService.class);
        var user = new PlatformPrincipal("maker", "org-a", "org-a", "maker", "Maker", "",
                true, List.of(), List.of("product:edit", "product:publish"));
        var source = new ProductCapture("org-a", "maker", "image-source", "hash", platform,
                "https://example.test/product", null, "source", "Original title", null,
                "Original category", "Original brand", null, null, null, "{\"attributes\":{\"Material\":\"Original\"}}", "{}");
        source.assignPrintSource();
        when(captureMapper.selectOne(any())).thenReturn(source, (ProductCapture) null);
        when(print.results(source.getId(), user)).thenReturn(List.of(
                new CommerceSampleService.CaptureResult("photo", "artwork", "READY", "/artwork.png", "", false)));
        boolean allColors = "all".equals(scenario);
        boolean oneEach = "one-each".equals(scenario);
        var names = allColors ? List.of("S", "M", "L", "XL", "2XL", "3XL")
                : oneEach ? List.of("S") : List.of("S", "M", "L");
        var sizes = names.stream().map(size -> new ProductCaptureTemplateService.Size(java.util.UUID.randomUUID().toString(),
                size, size, BigDecimal.TEN, null, null, null)).toList();
        var colors = new java.util.ArrayList<ProductCaptureTemplateService.Color>();
        colors.add(new ProductCaptureTemplateService.Color("white", "White", "#FFFFFF", "WH", allColors ? sizes : null));
        colors.add(new ProductCaptureTemplateService.Color("black", "Black", "#111111", "BK",
                "different".equals(scenario) ? sizes.subList(1, 3) : allColors ? sizes : null));
        if (allColors || oneEach) {
            colors.add(new ProductCaptureTemplateService.Color("gray", "Gray", "#777777", "GY", sizes));
            colors.add(new ProductCaptureTemplateService.Color("red", "Red", "#AA1111", "RD", sizes));
            colors.add(new ProductCaptureTemplateService.Color("brown", "Brown", "#663B24", "BR", sizes));
        }
        var profile = new ProductPrintListingProfile("SHOPEE", "PH", "Template title", BigDecimal.valueOf(299),
                0, "82", "", "", List.of());
        var variant = new ProductCaptureTemplateService.VariantView("variant", "Shirt", "base", "/base.png",
                "base.png", colors, "A01", sizes, List.of(profile));
        when(templates.requirePrintBase("style", user)).thenReturn(
                new ProductCaptureTemplateService.View("style", 3, "Shirt", "", List.of(variant), false));
        when(listings.configuredPrintDescription("org-a", "style", "SHOPEE")).thenReturn("Saved template details");
        when(archive.store(eq("org-a"), any(byte[].class))).thenReturn(
                new CommerceImageArchive.Archived("tenant/composition", "hash", "image/png", 100));
        when(naming.printCompositionCode(eq("org-a"), eq("artwork"), anyString()))
                .thenReturn(new ProductSkuNaming.PatternCode("A01", "8F3A6C2D"));
        var production = new ProductPrintProductionService(service, print, templates, archive, captureMapper,
                imageMapper, skuMapper, json, naming);
        org.springframework.test.util.ReflectionTestUtils.setField(production, "listingTemplates", listings);
        var png = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(160, 160, java.awt.image.BufferedImage.TYPE_INT_RGB), "PNG", png);
        var file = new org.springframework.mock.web.MockMultipartFile("image", "layout.png", "image/png", png.toByteArray());

        var draft = production.prepare(source.getId(), new ProductPrintProductionService.Settings("artwork", "style", 3L, true), file, user);
        var saved = ArgumentCaptor.forClass(ProductCapture.class);
        var skus = ArgumentCaptor.forClass(ProductCaptureSku.class);
        var gallery = ArgumentCaptor.forClass(ProductCaptureImage.class);
        verify(captureMapper).insert(saved.capture());
        verify(skuMapper, times(count)).insert(skus.capture());
        verify(imageMapper).insert(gallery.capture());
        assertEquals(count, draft.skuCount());
        assertEquals("Template title", draft.title());
        assertEquals("Saved template details", saved.getValue().getDescription());
        assertEquals("PHP", saved.getValue().getCurrency());
        assertFalse(saved.getValue().getNormalizedData().contains("Original"));
        var generated = skus.getAllValues().stream().map(ProductCaptureSku::getSellerSku).toList();
        assertEquals(count, generated.stream().distinct().count());
        var prefixes = colors.stream().flatMap(color -> color.effectiveSizes(sizes).stream()
                .map(size -> "A01-" + color.colorCode() + "-" + size.sizeCode())).toList();
        assertColorSuffixes(generated, prefixes);
        assertEquals(generated, draft.printSkus().stream().map(ProductPublishWorkflowService.PrintSkuView::sku).toList());
        var expectedOptions = colors.stream().flatMap(color -> color.effectiveSizes(sizes).stream()
                .map(size -> color.name() + " · " + size.name())).toList();
        assertEquals(expectedOptions, draft.printSkus().stream().map(row -> row.color() + " · " + row.size()).toList());
        when(captureMapper.selectOne(any())).thenReturn(source, saved.getValue());
        var settings = new ProductPrintProductionService.Settings("artwork", "style", 3L, true);
        assertEquals(draft, production.prepare(source.getId(), settings, file, user));
        if (allColors) {
            var reversed = new ProductCaptureTemplateService.VariantView(variant.id(), variant.name(), variant.imageId(),
                    variant.image(), variant.filename(), colors.reversed(), "A01", sizes, List.of(profile));
            when(templates.requirePrintBase("style", user)).thenReturn(
                    new ProductCaptureTemplateService.View("style", 4, "Shirt", "", List.of(reversed), false));
            when(captureMapper.selectOne(any())).thenReturn(source, (ProductCapture) null);
            var reordered = production.prepare(source.getId(),
                    new ProductPrintProductionService.Settings("artwork", "style", 4L, true), file, user);
            assertNotEquals(draft.id(), reordered.id());
            assertEquals(new HashSet<>(generated), new HashSet<>(reordered.printSkus().stream()
                    .map(ProductPublishWorkflowService.PrintSkuView::sku).toList()));

            when(templates.requirePrintBase("style", user)).thenReturn(
                    new ProductCaptureTemplateService.View("style", 3, "Shirt", "", List.of(variant), false));
            when(captureMapper.selectOne(any())).thenReturn(source, null, saved.getValue());
            when(captureMapper.insert(any(ProductCapture.class)))
                    .thenThrow(new org.springframework.dao.DuplicateKeyException("concurrent preparation"));
            when(skuMapper.selectPrintDraftSkus("org-a", draft.id())).thenReturn(List.of(skus.getValue()));
            var winner = production.prepare(source.getId(), settings, file, user);
            assertEquals(draft.id(), winner.id());
            assertEquals(1, winner.skuCount());
            assertEquals(List.of(draft.printSkus().getLast()), winner.printSkus());
        }

        var measurements = ProductPrintProductionService.sizeMeasurements(saved.getValue(), json);
        assertEquals("different".equals(scenario) ? 5 : names.size(), measurements.size());
        if ("different".equals(scenario)) {
            assertTrue(measurements.contains("White · S  Chest 10 cm"));
            assertFalse(measurements.contains("Black · S  Chest 10 cm"));
        }
        assertTrue(skus.getAllValues().stream().allMatch(sku -> draft.id().equals(sku.getCaptureId()) && sku.getStock() == 0));
        assertEquals(List.of(), service.approvalMissingFields(saved.getValue(), skus.getAllValues(), List.of(gallery.getValue())));
        var detail = new ProductCaptureService.CaptureDetail(saved.getValue(), skus.getAllValues(),
                List.of(gallery.getValue()), List.of(), Map.of(), Map.of());
        var plan = ProductPrintImagePlan.create(detail, Map.of(), variant, "", json);
        assertEquals(generated, plan.slots().stream().flatMap(slot -> slot.variants().stream())
                .map(ProductPrintImagePlan.Variant::sku).toList());
        var overridePlan = ProductPrintImagePlan.create(detail, Map.of(), variant, "B02", json);
        assertEquals(generated.stream().map(code -> code.replaceFirst("^A01-", "B02-")).toList(),
                overridePlan.slots().stream().flatMap(slot -> slot.variants().stream())
                        .map(ProductPrintImagePlan.Variant::sku).toList());
        assertEquals(allColors ? List.of(0, 6, 6, 6, 6, 6)
                : oneEach ? List.of(0, 1, 1, 1, 1, 1)
                : "different".equals(scenario) ? List.of(0, 3, 2) : List.of(0, 3, 3),
                plan.slots().stream().map(slot -> slot.variants().size()).toList());
    }

    @Test
    void printSourceLookupUsesExactTenantAndMarketplaceIdentity() {
        ProductCapture capture = capture("org-a");
        when(captureMapper.selectList(any())).thenReturn(List.of(capture));

        var source = service.findPrintSource("https://shopee.ph/product/105/209?tracking=123", principal("org-a"));

        assertEquals(capture.getId(), source.capture().getId());
        var query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(captureMapper).selectList(query.capture());
        String where = query.getValue().getSqlSegment();
        assertTrue(where.contains("organization_id ="));
        assertTrue(where.contains("data_module IN"));
        assertTrue(where.contains("source_shop_id ="));
        assertTrue(where.contains("source_product_id ="));
        assertTrue(where.contains("NOT EXISTS"));
        assertTrue(query.getValue().getParamNameValuePairs().values().containsAll(
                List.of("org-a", CommerceModule.CAPTURE, CommerceModule.PRINT_SOURCE, "SHOPEE", "105", "209")));
        verify(skuMapper, never()).selectList(any());
    }

    @Test
    void pluginStoresImageOnlySnapshotOutsideTheOriginalCaptureQueue() {
        String photo = "https://images.example.com/print.jpg";
        String id = service.importPrintSource("https://shopee.ph/product/105/209", "花朵印花", List.of(photo, photo), null, principal("org-a"));
        var capture = ArgumentCaptor.forClass(ProductCapture.class);
        verify(captureMapper).insert(capture.capture());
        assertEquals(id, capture.getValue().getId());
        assertEquals(CommerceModule.PRINT_SOURCE, capture.getValue().getDataModule());
        assertTrue(capture.getValue().getIdempotencyKey().startsWith("print-source-"));
        var image = ArgumentCaptor.forClass(ProductCaptureImage.class);
        verify(imageMapper).insert(image.capture());
        assertEquals(photo, image.getValue().getOriginalUrl());
        assertEquals(id, image.getValue().getCaptureId());
        org.mockito.Mockito.verifyNoInteractions(skuMapper);
    }

    @Test
    void pluginRecollectsSkuFactsInPlaceWithoutReplacingPrintImages() {
        String url = "https://shopee.ph/product/105/209";
        String photo = "https://images.example.com/print.jpg";
        var user = principal("org-a");
        var existing = new ProductCapture("org-a", user.userId(), "print-source-existing", "hash",
                "SHOPEE", url, "105", "209", "Source", null, null, null, null, null, null, "{}", "{}");
        existing.assignPrintSource();
        when(captureMapper.selectList(any())).thenReturn(List.of(existing));
        var sku = Map.of("externalSkuId", "123", "price", 125, "originalPrice", 140,
                "stock", 17, "attributes", Map.of("Color", "Black", "Size", "M"));
        var product = Map.<String, Object>of("description", "Product description", "categoryName", "T-shirts",
                "currency", "PHP", "priceMin", 125, "priceMax", 125, "skus", List.of(sku),
                "domData", Map.of("skuCompleteness", Map.of("complete", true, "expectedCount", 1,
                        "capturedCount", 1, "variantDimensionCount", 2)));
        assertEquals(existing.getId(), service.importPrintSource(url, "Source", List.of(photo), product, user));
        var saved = ArgumentCaptor.forClass(ProductCaptureSku.class);
        verify(skuMapper).insert(saved.capture());
        assertEquals("123", saved.getValue().getExternalSkuId());
        assertEquals(17, saved.getValue().getStock());
        assertEquals(new BigDecimal("125.00"), saved.getValue().getPrice());
        assertEquals("T-shirts", existing.getCategoryName());
        verify(captureMapper, never()).insert(any(ProductCapture.class));
        org.mockito.Mockito.verifyNoInteractions(imageMapper);
    }

    @Test
    void imageOnlyPrintSourceCanReuseVerifiedFactsForTheSameLink() {
        String url = "https://shopee.ph/product/105/209";
        String photo = "https://images.example.com/print.jpg";
        var user = principal("org-a");
        var old = new ProductCapture("org-a", "first-collector", "print-source-existing", "hash",
                "SHOPEE", url, "105", "209", "Source", null, null, null, null, null, null, "{}", "{}");
        old.assignPrintSource();
        var full = new ProductCapture("org-a", user.userId(), "regular-source", "hash",
                "SHOPEE", url, "105", "209", "Source", "Description", "T-shirts", null, "PHP",
                BigDecimal.TEN, BigDecimal.TEN, """
                {"skuCompleteness":{"complete":true,"expectedCount":1,"capturedCount":1}}
                """, "{}");
        var sku = new ProductCaptureSku("org-a", full.getId(), "1", "1", "S1", "Default",
                BigDecimal.TEN, BigDecimal.TEN, 4, photo, "SKU", "{}", "{}", 0);
        when(captureMapper.selectOne(any())).thenReturn(old);
        when(captureMapper.selectList(any())).thenReturn(List.of(full));
        when(skuMapper.selectList(any())).thenReturn(List.of(), List.of(sku));
        assertEquals(full.getId(), service.printSourceForProduction(old.getId(), user).capture().getId());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<QueryWrapper<ProductCapture>> query = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(captureMapper).selectList(query.capture());
        assertTrue(query.getValue().getCustomSqlSegment().contains("source_url ="));
        assertTrue(query.getValue().getParamNameValuePairs().values().containsAll(List.of(url, "org-a")));
        verify(captureMapper, never()).updateById(any(ProductCapture.class));
    }

    @Test
    void listsPagedSummariesWithoutLoadingSkuRawDataOrDetailCollections() {
        ProductCapture capture = capture("org-a");
        Page<ProductCapture> databasePage = new Page<>(1, 2);
        databasePage.setTotal(7);
        databasePage.setRecords(List.of(capture));
        when(captureMapper.selectPage(any(Page.class), any())).thenReturn(databasePage);
        when(captureMapper.selectMaps(any())).thenReturn(List.of(
                Map.of("STATUS", "CAPTURED", "TOTAL", 7L),
                Map.of("STATUS", "APPROVED", "TOTAL", 2L)
        ));
        ProductCaptureImage thumbnail = new ProductCaptureImage(
                "org-a", capture.getId(), "https://cdn.example.com/original.webp",
                "MAIN", null, 0, "image/webp", "{}"
        );
        thumbnail.processed("https://cdn.example.com/processed.webp");
        when(imageMapper.selectFirstByCaptureIds("org-a", List.of(capture.getId())))
                .thenReturn(List.of(thumbnail));

        ProductCaptureService.CapturePage result = service.list(
                "org-a", "DRAFT", "model-42", 0, 2
        );

        assertEquals(0, result.page());
        assertEquals(2, result.size());
        assertEquals(7, result.totalElements());
        assertEquals(4, result.totalPages());
        assertEquals(capture, result.content().getFirst().capture());
        assertEquals(thumbnail, result.content().getFirst().thumbnail());
        assertEquals(7L, result.statusCounts().get("CAPTURED"));
        assertEquals(2L, result.statusCounts().get("APPROVED"));
        assertEquals(0L, result.statusCounts().get("FAILED"));
        verify(skuMapper, never()).selectList(any());
        verify(fieldSourceMapper, never()).selectList(any());
        verify(imageMapper, never()).selectList(any());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<QueryWrapper<ProductCapture>> criteria =
                ArgumentCaptor.forClass(QueryWrapper.class);
        verify(captureMapper).selectPage(any(Page.class), criteria.capture());
        assertTrue(criteria.getValue().getSqlSegment().contains("EXISTS"));
        assertTrue(criteria.getValue().getParamNameValuePairs().containsValue("org-a"));
        assertTrue(criteria.getValue().getParamNameValuePairs().containsValue("CAPTURED"));
        assertTrue(criteria.getValue().getParamNameValuePairs().containsValue("model-42"));
    }

    @Test
    void listResolvesMixedOriginsInOneOrganizationScopedBatchQuery() {
        ProductCapture captured = capture("org-a");
        ProductCapture generated = capture("org-a");
        Page<ProductCapture> page = new Page<>(1, 30);
        page.setTotal(2); page.setRecords(List.of(captured, generated));
        when(captureMapper.selectPage(any(Page.class), any())).thenReturn(page);
        when(captureMapper.selectCommerceGeneratedCaptureIds("org-a", List.of(captured.getId(), generated.getId())))
                .thenReturn(List.of(generated.getId()));

        var result = service.list("org-a", null, null, 0, 30);

        assertEquals(List.of("CAPTURED", "COMMERCE_GENERATED"),
                result.content().stream().map(ProductCaptureService.CaptureSummary::originType).toList());
        assertEquals(captured.getTitle(), generated.getTitle());
        assertEquals(captured.getSourceProductId(), generated.getSourceProductId());
        verify(captureMapper, times(1)).selectCommerceGeneratedCaptureIds(anyString(), any());
        verify(captureMapper).selectCommerceGeneratedCaptureIds("org-a", List.of(captured.getId(), generated.getId()));
        verify(skuMapper, never()).selectList(any());
        verify(fieldSourceMapper, never()).selectList(any());
    }

    @Test
    void emptyPageSkipsOriginQuery() {
        Page<ProductCapture> page = new Page<>(1, 30);
        page.setRecords(List.of());
        when(captureMapper.selectPage(any(Page.class), any())).thenReturn(page);

        assertTrue(service.list("org-a", null, null, 0, 30).content().isEmpty());

        verify(captureMapper, never()).selectCommerceGeneratedCaptureIds(anyString(), any());
    }

    @Test
    void detailOriginComesFromSameOrganizationPublicationRatherThanCapturedClaims() {
        ProductCapture capture = new ProductCapture(
                "org-a", "user-1", "commerce-fake-origin", "fingerprint",
                "SHOPEE", "https://shopee.ph/a-i.123.456", "123", "456",
                "裂变生成商品 V1", "描述", null, null, "PHP",
                BigDecimal.TEN, BigDecimal.TEN, "{\"originType\":\"COMMERCE_GENERATED\"}", "{}"
        );
        when(captureMapper.selectOne(any())).thenReturn(capture);
        when(captureMapper.selectCommerceGeneratedCaptureIds("org-a", List.of(capture.getId())))
                .thenReturn(List.of(), List.of(capture.getId()));

        assertEquals("CAPTURED", service.get(capture.getId(), principal("org-a")).originType());
        assertEquals("COMMERCE_GENERATED", service.get(capture.getId(), principal("org-a")).originType());

        verify(captureMapper, times(2)).selectCommerceGeneratedCaptureIds("org-a", List.of(capture.getId()));
    }

    @Test
    void unauthorizedCaptureDoesNotQueryOriginMetadata() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        assertThrows(BusinessException.class, () -> service.get("foreign-capture", principal("org-a")));
        verify(captureMapper, never()).selectCommerceGeneratedCaptureIds(anyString(), any());
    }

    @Test
    void createsDirectDomDraftWithoutInventingSkuAndSanitizesTrackedUrls() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        Map<String, Object> request = Map.of(
                "sourceUrl", "https://shopee.ph/a-i.123.456?utm_source=secret",
                "sourcePlatform", "SHOPEE",
                "title", "DOM 商品",
                "price", "PHP 199.00",
                "skus", List.of(),
                "capturedAt", "2026-09-04T00:00:00Z",
                "domData", Map.of(
                        "pageUrl", "https://shopee.ph/a-i.123.456?track=secret",
                        "customVisibleField", "kept"
                )
        );

        ProductCaptureService.CaptureDetail detail = service.create(
                request, "capture-stable-123", principal("org-a")
        );

        assertEquals("DIRECT_DOM", detail.normalizedData().get("captureMode"));
        assertTrue(detail.skus().isEmpty());
        verify(skuMapper, never()).insert(any(ProductCaptureSku.class));
        Map<?, ?> rawRequest = (Map<?, ?>) detail.rawData().get("captureRequest");
        assertEquals("https://shopee.ph/a-i.123.456", rawRequest.get("sourceUrl"));
        Map<?, ?> dom = (Map<?, ?>) rawRequest.get("domData");
        assertEquals("https://shopee.ph/a-i.123.456", dom.get("pageUrl"));
        assertEquals("kept", dom.get("customVisibleField"));
    }
    @Test
    void everyNewCaptureAutomaticallyProcessesTitleWithOriginalFactsAndRetainsRawTitle() {
        var titles=mock(ProductListingTitleService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"listingTitles",titles);
        when(titles.generate(anyString(),anyMap(),anyString())).thenReturn("Women Cotton Short Sleeve Casual T-shirt");
        var request=Map.<String,Object>of("sourceUrl","https://shopee.ph/a-i.123.456","title","COD Women Cotton Tee",
                "categoryName","Women > T-shirts","attributes",Map.of("Sleeve Length","Short Sleeves"));
        var result=service.create(request,"capture-auto-title-123",principal("org-a"));
        assertEquals("Women Cotton Short Sleeve Casual T-shirt",result.capture().getTitle());
        assertEquals("COD Women Cotton Tee",result.normalizedData().get("originalTitle"));
        assertEquals("SUCCEEDED",((Map<?,?>)result.normalizedData().get("titleAi")).get("status"));
        assertEquals("MAIN_IMAGE_AND_COLLECTED_FACTS",((Map<?,?>)result.normalizedData().get("titleAi")).get("basis"));
        assertEquals("COD Women Cotton Tee",((Map<?,?>)result.rawData().get("captureRequest")).get("title"));
        verify(titles).generate(eq("org-a"),argThat(facts->facts.get("categoryName").equals("Women > T-shirts")
                && facts.get("attributes").equals(Map.of("Sleeve Length","Short Sleeves")) && facts.containsKey("images")),eq("SHOPEE"));
    }
    @Test
    void titleModelOutageKeepsCapturedDataAndRecordsFailureWithoutClaimingAiSuccess() {
        var titles=mock(ProductListingTitleService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"listingTitles",titles);
        when(titles.generate(anyString(),anyMap(),anyString()))
                .thenThrow(new BusinessException(HttpStatus.UNPROCESSABLE_ENTITY,"AI 标题生成失败"));
        var result=service.create(Map.of("sourceUrl","https://shopee.ph/a-i.123.456","title","Original Cotton Tee"),
                "capture-failed-title-123",principal("org-a"));
        assertEquals("Original Cotton Tee",result.capture().getTitle());
        assertEquals("FAILED",((Map<?,?>)result.normalizedData().get("titleAi")).get("status"));
        verify(captureMapper).insert(any(ProductCapture.class));
    }

    @Test
    void stableIdempotencyKeyReturnsSameProductDespiteDynamicCaptureFields() {
        AtomicReference<ProductCapture> stored = new AtomicReference<>();
        when(captureMapper.selectOne(any())).thenAnswer(invocation -> stored.get());
        when(captureMapper.insert(any(ProductCapture.class))).thenAnswer(invocation -> {
            stored.set(invocation.getArgument(0));
            return 1;
        });

        Map<String, Object> first = Map.of(
                "sourceUrl", "https://shopee.ph/a-i.123.456?utm_source=one",
                "title", "商品", "capturedAt", "first"
        );
        Map<String, Object> second = Map.of(
                "sourceUrl", "https://shopee.ph/a-i.123.456?utm_source=two",
                "title", "变化后的页面标题", "capturedAt", "second"
        );

        var created = service.create(first, "capture-stable-456", principal("org-a"));
        var repeated = service.create(second, "capture-stable-456", principal("org-a"));

        assertSame(created.capture(), repeated.capture());
        verify(captureMapper).insert(any(ProductCapture.class));
    }

    @Test
    void tiktokIdentityIgnoresOptionalShopIdForFingerprintAndDefaultIdempotency() {
        AtomicReference<ProductCapture> stored = storedCapture();
        Map<String, Object> first = Map.of(
                "sourceUrl", "https://shop.tiktok.com/view/product/1736046921727116747?region=PH",
                "sourceShopId", "111",
                "title", "第一次采集"
        );
        Map<String, Object> second = Map.of(
                "sourceUrl", "https://shop.tiktok.com/view/product/1736046921727116747?region=PH",
                "sourceShopId", "222",
                "title", "第二次采集"
        );

        ProductCaptureService.CaptureDetail initial = service.create(
                first, null, principal("org-a")
        );
        ProductCaptureService.CaptureDetail repeated = service.create(
                second, null, principal("org-a")
        );

        assertSame(initial.capture(), repeated.capture());
        assertSame(stored.get(), repeated.capture());
        assertEquals("第二次采集", repeated.capture().getTitle());
        verify(captureMapper).insert(any(ProductCapture.class));
    }

    @Test
    void shopeeFingerprintStillIncludesShopId() {
        AtomicReference<ProductCapture> stored = storedCapture();
        service.create(Map.of(
                "sourceUrl", "https://shopee.ph/a-i.123.456", "title", "第一次采集"
        ), "capture-same-explicit-key", principal("org-a"));

        BusinessException failure = assertThrows(BusinessException.class, () -> service.create(
                Map.of("sourceUrl", "https://shopee.ph/a-i.124.456", "title", "另一店铺"),
                "capture-same-explicit-key", principal("org-a")
        ));

        assertEquals(HttpStatus.CONFLICT, failure.getStatus());
        assertEquals("第一次采集", stored.get().getTitle());
    }

    @Test
    void preservesUnknownStockAsNullAndPatchReplacesSkuCollection() {
        ProductCapture capture = capture("org-a");
        when(captureMapper.selectOne(any())).thenReturn(capture);
        service.patch(capture.getId(), Map.of("version", capture.getVersion(), "skus", List.of(Map.of(
                "id", "", "variationName", "默认规格", "price", "99.00"
        ))), principal("org-a"));

        verify(skuMapper).delete(any());
        ArgumentCaptor<ProductCaptureSku> inserted = ArgumentCaptor.forClass(ProductCaptureSku.class);
        verify(skuMapper).insert(inserted.capture());
        assertNull(inserted.getValue().getStock());
        assertEquals(new BigDecimal("99.00"), inserted.getValue().getPrice());
    }

    @Test
    void patchRequiresCurrentClientVersionBeforeChangingAnything() {
        ProductCapture capture = capture("org-a");
        when(captureMapper.selectOne(any())).thenReturn(capture);

        BusinessException missing = assertThrows(BusinessException.class, () -> service.patch(
                capture.getId(), Map.of("title", "没有版本"), principal("org-a")
        ));
        BusinessException stale = assertThrows(BusinessException.class, () -> service.patch(
                capture.getId(), Map.of("version", capture.getVersion() + 1, "title", "陈旧修改"),
                principal("org-a")
        ));

        assertEquals(HttpStatus.BAD_REQUEST, missing.getStatus());
        assertEquals(HttpStatus.CONFLICT, stale.getStatus());
        assertTrue(stale.getMessage().contains("刷新"));
        assertEquals("商品", capture.getTitle());
        verify(captureMapper, never()).updateById(any(ProductCapture.class));
    }

    @Test
    void patchRejectsProtectedStructuresInsideNormalizedData() {
        ProductCapture capture = capture("org-a");
        when(captureMapper.selectOne(any())).thenReturn(capture);

        BusinessException failure = assertThrows(BusinessException.class, () -> service.patch(
                capture.getId(), Map.of(
                        "version", capture.getVersion(),
                        "normalizedData", Map.of(
                                "imageCompleteness", Map.of("complete", true),
                                "skus", List.of()
                        )
                ), principal("org-a")
        ));

        assertEquals(HttpStatus.BAD_REQUEST, failure.getStatus());
        assertTrue(failure.getMessage().contains("imageCompleteness"));
        assertTrue(failure.getMessage().contains("skus"));
        verify(captureMapper, never()).updateById(any(ProductCapture.class));
    }

    @Test
    void fractionalSkuStockIsRejectedInsteadOfTruncated() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("sourceUrl", "https://shopee.ph/a-i.123.456");
        request.put("title", "非法库存商品");
        request.put("skus", List.of(Map.of(
                "externalSkuId", "model-1", "price", "10.00", "stock", 1.9
        )));

        BusinessException failure = assertThrows(BusinessException.class, () -> service.create(
                request, "capture-fractional-stock", principal("org-a")
        ));

        assertEquals(HttpStatus.BAD_REQUEST, failure.getStatus());
        assertTrue(failure.getMessage().contains("库存"));
        verify(skuMapper, never()).insert(any(ProductCaptureSku.class));
    }

    @Test
    void onlyMarksSkuCompleteWhenCountsAndEverySkuFieldAreVerified() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        Map<String, Object> completeSku = Map.of(
                "externalSkuId", "model-1",
                "variationName", "红色 / M",
                "price", "99.00",
                "originalPrice", "129.00",
                "stock", 8,
                "imageUrl", "https://cdn.example.com/model-1.webp",
                "attributes", Map.of("颜色", "红色", "尺码", "M")
        );
        Map<String, Object> request = Map.of(
                "sourceUrl", "https://shopee.ph/a-i.123.456",
                "title", "DOM 商品",
                "description", "描述",
                "skus", List.of(completeSku),
                "skuCompleteness", Map.of(
                        "expectedCount", 1,
                        "capturedCount", 1,
                        "hasVariants", true,
                        "variantDimensionCount", 2,
                        "complete", true,
                        "source", "DOM",
                        "issues", List.of()
                )
        );

        ProductCaptureService.CaptureDetail detail = service.create(
                request, "capture-complete-sku", principal("org-a")
        );

        Map<?, ?> completeness = (Map<?, ?>) detail.normalizedData().get("skuCompleteness");
        assertEquals(true, completeness.get("complete"));
        assertEquals(1, completeness.get("expectedCount"));
        assertEquals(1, completeness.get("capturedCount"));
        ArgumentCaptor<ProductCaptureSku> inserted = ArgumentCaptor.forClass(ProductCaptureSku.class);
        verify(skuMapper).insert(inserted.capture());
        assertEquals(8, inserted.getValue().getStock());
    }

    @Test
    void stockOnlyParserIssuesDoNotMakeSkuIncomplete() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        Map<String, Object> request = Map.of(
                "sourceUrl", "https://shopee.ph/a-i.123.456",
                "title", "DOM 商品",
                "description", "描述",
                "skus", List.of(Map.of(
                        "externalSkuId", "model-1",
                        "variationName", "默认规格",
                        "price", "99.00",
                        "originalPrice", "129.00",
                        "imageUrl", "https://cdn.example.com/model-1.webp",
                        "attributes", Map.of()
                )),
                "skuCompleteness", Map.of(
                        "expectedCount", 1,
                        "capturedCount", 1,
                        "hasVariants", false,
                        "variantDimensionCount", 0,
                        "complete", false,
                        "source", "SHOPEE_PAGE_RESPONSE",
                        "issues", List.of("SKU_1_STOCK_MISSING")
                )
        );

        ProductCaptureService.CaptureDetail detail = service.create(
                request, "capture-optional-stock", principal("org-a")
        );

        Map<?, ?> completeness = (Map<?, ?>) detail.normalizedData().get("skuCompleteness");
        assertEquals(true, completeness.get("complete"));
        assertEquals(List.of(), completeness.get("issues"));
        ArgumentCaptor<ProductCaptureSku> inserted = ArgumentCaptor.forClass(ProductCaptureSku.class);
        verify(skuMapper).insert(inserted.capture());
        assertNull(inserted.getValue().getStock());
    }

    @Test
    void collectorCannotClaimUserOrManualSkuCompletenessSource() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        for (String claimedSource : List.of("USER", "MANUAL_REVIEW", "HUMAN_EDITOR")) {
            Map<String, Object> request = captureRequest(
                    List.of(completeSku("model-" + claimedSource, Map.of())),
                    Map.of(
                            "expectedCount", 1, "capturedCount", 1,
                            "hasVariants", false, "variantDimensionCount", 0,
                            "complete", true, "source", claimedSource,
                            "manualConfirmed", true, "issues", List.of()
                    )
            );

            ProductCaptureService.CaptureDetail detail = service.create(
                    request, "capture-source-" + claimedSource.toLowerCase(), principal("org-a")
            );

            Map<?, ?> completeness = (Map<?, ?>) detail.normalizedData().get("skuCompleteness");
            assertEquals("DOM", completeness.get("source"));
            assertEquals(true, completeness.get("complete"));
        }
    }

    @Test
    void identicalSkuPatchCannotDriftAutomaticCompletenessSourceToUser() {
        ProductCapture capture = new ProductCapture(
                "org-a", "user-1", "capture-source-stable", "fingerprint",
                "SHOPEE", "https://shopee.ph/a-i.123.456", "123", "456",
                "商品", "完整描述", null, null, "PHP",
                BigDecimal.TEN, BigDecimal.TEN,
                "{\"skuCompleteness\":{\"expectedCount\":1,\"capturedCount\":1,\"complete\":true,\"source\":\"SHOPEE_PDP_API\",\"hasVariants\":false,\"variantDimensionCount\":0,\"issues\":[]}}",
                "{}"
        );
        ProductCaptureSku sku = persistedSku(capture, "model-1", BigDecimal.TEN, Map.of());
        when(captureMapper.selectOne(any())).thenReturn(capture);
        when(skuMapper.selectList(any())).thenReturn(List.of(sku));

        ProductCaptureService.CaptureDetail detail = service.patch(capture.getId(), Map.of(
                "version", capture.getVersion(),
                "title", "只修改标题",
                "skus", List.of(completeSkuAtPrice("model-1", BigDecimal.TEN, Map.of())),
                "skuCompleteness", Map.of(
                        "expectedCount", 1, "capturedCount", 1,
                        "hasVariants", false, "variantDimensionCount", 0,
                        "complete", true, "source", "USER", "issues", List.of()
                )
        ), principal("org-a"));

        Map<?, ?> completeness = (Map<?, ?>) detail.normalizedData().get("skuCompleteness");
        assertEquals("SHOPEE_PDP_API", completeness.get("source"));
        verify(skuMapper, never()).delete(any());
    }

    @Test
    void explicitManualConfirmationMaySetUserCompletenessSource() {
        ProductCapture capture = new ProductCapture(
                "org-a", "user-1", "capture-manual-confirm", "fingerprint",
                "SHOPEE", "https://shopee.ph/a-i.123.456", "123", "456",
                "商品", "完整描述", null, null, "PHP",
                BigDecimal.TEN, BigDecimal.TEN,
                "{\"skuCompleteness\":{\"expectedCount\":1,\"capturedCount\":1,\"complete\":true,\"source\":\"DOM\",\"hasVariants\":false,\"variantDimensionCount\":0,\"issues\":[]}}",
                "{}"
        );
        ProductCaptureSku sku = persistedSku(capture, "model-1", BigDecimal.TEN, Map.of());
        when(captureMapper.selectOne(any())).thenReturn(capture);
        when(skuMapper.selectList(any())).thenReturn(List.of(sku));

        ProductCaptureService.CaptureDetail detail = service.patch(capture.getId(), Map.of(
                "version", capture.getVersion(),
                "skuCompleteness", Map.of(
                        "expectedCount", 1, "capturedCount", 1,
                        "hasVariants", false, "variantDimensionCount", 0,
                        "complete", true, "source", "USER",
                        "manualConfirmed", true, "issues", List.of()
                )
        ), principal("org-a"));

        Map<?, ?> completeness = (Map<?, ?>) detail.normalizedData().get("skuCompleteness");
        assertEquals("USER", completeness.get("source"));
        assertEquals(true, completeness.get("complete"));
    }

    @Test
    void singleSkuWithoutVariantsAllowsEmptyAttributesAndInheritsMainImage() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        Map<String, Object> request = Map.of(
                "sourceUrl", "https://shopee.ph/a-i.123.456",
                "title", "无规格商品",
                "skus", List.of(Map.of(
                        "externalSkuId", "model-1",
                        "price", "99.00",
                        "originalPrice", "99.00",
                        "stock", 8,
                        "attributes", Map.of()
                )),
                "images", List.of("https://cdn.example.com/main.webp"),
                "skuCompleteness", Map.of(
                        "expectedCount", 1,
                        "capturedCount", 1,
                        "hasVariants", false,
                        "variantDimensionCount", 0,
                        "complete", true,
                        "source", "DOM",
                        "issues", List.of()
                )
        );

        ProductCaptureService.CaptureDetail detail = service.create(
                request, "capture-single-no-variant", principal("org-a")
        );

        Map<?, ?> completeness = (Map<?, ?>) detail.normalizedData().get("skuCompleteness");
        assertEquals(true, completeness.get("complete"));
        assertEquals(false, completeness.get("hasVariants"));
        ArgumentCaptor<ProductCaptureSku> inserted = ArgumentCaptor.forClass(ProductCaptureSku.class);
        verify(skuMapper).insert(inserted.capture());
        assertEquals("https://cdn.example.com/main.webp", inserted.getValue().getImageUrl());
        assertEquals("PRODUCT_MAIN", inserted.getValue().getImageSource());
    }

    @Test
    void clientImageDeclarationCanOnlyMakeServerPlanMoreConservative() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        List<String> images = new ArrayList<>();
        for (int index = 0; index < 121; index++) {
            images.add("https://cdn.example.com/image-" + index + ".webp");
        }
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("sourceUrl", "https://shopee.ph/a-i.123.456");
        request.put("title", "图片超限商品");
        request.put("images", images);
        request.put("imageCompleteness", Map.of(
                "expectedCount", 120,
                "capturedCount", 120,
                "requiredSkuImageCount", 0,
                "coveredSkuImageCount", 0,
                "complete", true,
                "issues", List.of()
        ));

        ProductCaptureService.CaptureDetail detail = service.create(
                request, "capture-image-limit", principal("org-a")
        );

        Map<?, ?> completeness = (Map<?, ?>) detail.normalizedData().get("imageCompleteness");
        assertEquals(121, completeness.get("expectedCount"));
        assertEquals(120, completeness.get("capturedCount"));
        assertEquals(false, completeness.get("complete"));
        assertTrue(((List<?>) completeness.get("issues")).contains("IMAGE_LIMIT_EXCEEDED"));
        verify(imageMapper, org.mockito.Mockito.times(120)).insert(any(ProductCaptureImage.class));
    }

    @Test
    void incompleteClientImageDeclarationCannotBecomeCompleteOnServer() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("sourceUrl", "https://shopee.ph/a-i.123.456");
        request.put("title", "图片缺失商品");
        request.put("images", List.of("https://cdn.example.com/main.webp"));
        request.put("normalizedData", Map.of("imageCompleteness", Map.of(
                "expectedCount", 2,
                "capturedCount", 1,
                "requiredSkuImageCount", 0,
                "coveredSkuImageCount", 0,
                "complete", false,
                "issues", List.of("GALLERY_IMAGE_MISSING")
        )));

        ProductCaptureService.CaptureDetail detail = service.create(
                request, "capture-client-image-incomplete", principal("org-a")
        );

        Map<?, ?> completeness = (Map<?, ?>) detail.normalizedData().get("imageCompleteness");
        assertEquals(2, completeness.get("expectedCount"));
        assertEquals(1, completeness.get("capturedCount"));
        assertEquals(false, completeness.get("complete"));
        assertEquals(List.of("GALLERY_IMAGE_MISSING"), completeness.get("issues"));
    }

    @Test
    void legacyProductMainPageImageSourceIsPersistedCanonically() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        Map<String, Object> sku = completeSku("model-legacy-main", Map.of());
        sku = new java.util.LinkedHashMap<>(sku);
        sku.put("imageSource", "PRODUCT_MAIN_PAGE");

        service.create(captureRequest(
                List.of(sku),
                Map.of(
                        "expectedCount", 1, "capturedCount", 1,
                        "hasVariants", false, "variantDimensionCount", 0,
                        "complete", true, "source", "DOM", "issues", List.of()
                )
        ), "capture-canonical-main-image", principal("org-a"));

        ArgumentCaptor<ProductCaptureSku> inserted = ArgumentCaptor.forClass(ProductCaptureSku.class);
        verify(skuMapper).insert(inserted.capture());
        assertEquals("PRODUCT_MAIN", inserted.getValue().getImageSource());
    }

    @Test
    void declaredVariantWithEmptyAttributesRemainsIncomplete() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        Map<String, Object> request = captureRequest(
                List.of(completeSku("model-1", Map.of())),
                Map.of(
                        "expectedCount", 1, "capturedCount", 1,
                        "hasVariants", true, "variantDimensionCount", 1,
                        "complete", true, "source", "DOM", "issues", List.of()
                )
        );

        ProductCaptureService.CaptureDetail detail = service.create(
                request, "capture-empty-variant", principal("org-a")
        );

        Map<?, ?> completeness = (Map<?, ?>) detail.normalizedData().get("skuCompleteness");
        assertEquals(false, completeness.get("complete"));
        assertEquals(true, completeness.get("hasVariants"));
    }

    @Test
    void multiVariantSkuWithMissingDimensionRemainsIncomplete() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        Map<String, Object> request = captureRequest(
                List.of(
                        completeSku("model-1", Map.of("颜色", "红色", "尺码", "M")),
                        completeSku("model-2", Map.of("颜色", "蓝色"))
                ),
                Map.of(
                        "expectedCount", 2, "capturedCount", 2,
                        "variantDimensionCount", 2, "complete", true,
                        "source", "DOM", "issues", List.of()
                )
        );

        ProductCaptureService.CaptureDetail detail = service.create(
                request, "capture-missing-dimension", principal("org-a")
        );

        Map<?, ?> completeness = (Map<?, ?>) detail.normalizedData().get("skuCompleteness");
        assertEquals(false, completeness.get("complete"));
        assertEquals(2, completeness.get("variantDimensionCount"));
    }

    @Test
    void multipleSkusCannotForgeNoVariantsOrDuplicateAttributeCombination() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        Map<String, Object> request = captureRequest(
                List.of(
                        completeSku("model-1", Map.of("颜色", "红色")),
                        completeSku("model-2", Map.of("颜色", "红色"))
                ),
                Map.of(
                        "expectedCount", 2, "capturedCount", 2,
                        "hasVariants", false, "variantDimensionCount", 0,
                        "complete", true, "source", "DOM", "issues", List.of()
                )
        );

        ProductCaptureService.CaptureDetail detail = service.create(
                request, "capture-duplicate-combination", principal("org-a")
        );

        Map<?, ?> completeness = (Map<?, ?>) detail.normalizedData().get("skuCompleteness");
        assertEquals(true, completeness.get("hasVariants"));
        assertEquals(false, completeness.get("complete"));
    }

    @Test
    void parserIssuesArePreservedAndForceSkuIncomplete() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        List<String> issues = List.of("SKU_1_IMAGE_MISSING", "SKU_COUNT_MISMATCH");
        Map<String, Object> request = Map.of(
                "sourceUrl", "https://shopee.ph/a-i.123.456",
                "title", "DOM 商品",
                "description", "完整描述",
                "skus", List.of(completeSku("model-1", Map.of())),
                "domData", Map.of(
                        "variantHints", List.of(),
                        "skuCompleteness", Map.of(
                                "expectedCount", 1, "capturedCount", 1,
                                "variantDimensionCount", 0, "complete", true,
                                "source", "SHOPEE_PDP_API", "issues", issues
                        )
                )
        );

        ProductCaptureService.CaptureDetail detail = service.create(
                request, "capture-parser-issues", principal("org-a")
        );

        Map<?, ?> completeness = (Map<?, ?>) detail.normalizedData().get("skuCompleteness");
        assertEquals(issues, completeness.get("issues"));
        assertEquals(false, completeness.get("complete"));
    }

    @Test
    void recaptureAtomicallyReplacesIncompleteSkusWithCompleteSet() {
        AtomicReference<ProductCapture> storedCapture = new AtomicReference<>();
        List<ProductCaptureSku> storedSkus = new ArrayList<>();
        when(captureMapper.selectOne(any())).thenAnswer(invocation -> storedCapture.get());
        when(captureMapper.insert(any(ProductCapture.class))).thenAnswer(invocation -> {
            storedCapture.set(invocation.getArgument(0));
            return 1;
        });
        when(skuMapper.insert(any(ProductCaptureSku.class))).thenAnswer(invocation -> {
            storedSkus.add(invocation.getArgument(0));
            return 1;
        });
        when(skuMapper.delete(any())).thenAnswer(invocation -> {
            storedSkus.clear();
            return 1;
        });
        when(skuMapper.selectList(any())).thenAnswer(invocation -> List.copyOf(storedSkus));

        Map<String, Object> first = captureRequest(
                List.of(
                        completeSku("model-1", Map.of("颜色", "红色")),
                        completeSku("model-2", Map.of("颜色", "蓝色"))
                ),
                Map.of(
                        "expectedCount", 3, "capturedCount", 2,
                        "variantDimensionCount", 1, "complete", false,
                        "source", "DOM", "issues", List.of("SKU_COUNT_MISMATCH")
                )
        );
        Map<String, Object> second = captureRequest(
                List.of(
                        completeSku("model-1", Map.of("颜色", "红色")),
                        completeSku("model-2", Map.of("颜色", "蓝色")),
                        completeSku("model-3", Map.of("颜色", "绿色"))
                ),
                Map.of(
                        "expectedCount", 3, "capturedCount", 3,
                        "variantDimensionCount", 1, "complete", true,
                        "source", "DOM", "issues", List.of()
                )
        );

        var initial = service.create(first, "capture-retry-same-product", principal("org-a"));
        var retried = service.create(second, "capture-retry-same-product", principal("org-a"));

        assertSame(initial.capture(), retried.capture());
        assertEquals(initial.capture().getId(), retried.capture().getId());
        assertEquals(3, retried.skus().size());
        Map<?, ?> completeness = (Map<?, ?>) retried.normalizedData().get("skuCompleteness");
        assertEquals(true, completeness.get("complete"));
        assertEquals(List.of(), completeness.get("issues"));
        assertEquals("CAPTURED", retried.capture().getStatus());
    }

    @Test
    void incompleteRecapturePreservesAll96SkusButCompletePriceRefreshStillWorks() {
        AtomicReference<ProductCapture> stored = storedCapture();
        List<ProductCaptureSku> storedSkus = new ArrayList<>();
        when(skuMapper.insert(any(ProductCaptureSku.class))).thenAnswer(invocation -> {
            storedSkus.add(invocation.getArgument(0));
            return 1;
        });
        when(skuMapper.delete(any())).thenAnswer(invocation -> {
            storedSkus.clear();
            return 1;
        });
        when(skuMapper.selectList(any())).thenAnswer(invocation -> List.copyOf(storedSkus));
        List<Map<String, Object>> fullSkus = new ArrayList<>();
        List<Map<String, Object>> updatedSkus = new ArrayList<>();
        for (int index = 0; index < 96; index++) {
            Map<String, Object> attributes = Map.of("Color", "Color-" + index / 6, "Size", "Size-" + index % 6);
            fullSkus.add(completeSku("model-" + index, attributes));
            updatedSkus.add(completeSkuAtPrice("model-" + index, new BigDecimal("109.00"), attributes));
        }
        Map<String, Object> complete = Map.of("expectedCount", 96, "capturedCount", 96,
                "variantDimensionCount", 2, "complete", true, "source", "SHOPEE_PAGE_RESPONSE", "issues", List.of());
        var original = service.create(captureRequest(fullSkus, complete), "capture-preserve-96", principal("org-a"));
        String originalRaw = stored.get().getRawData();
        String originalNormalized = stored.get().getNormalizedData();

        var incomplete = captureRequest(List.of(), Map.of("expectedCount", 96, "capturedCount", 0,
                "variantDimensionCount", 2, "complete", false, "source", "UNAVAILABLE", "issues", List.of("SKU_COUNT_MISMATCH")));
        BusinessException rejected = assertThrows(BusinessException.class,
                () -> service.create(incomplete, "capture-preserve-96", principal("org-a")));
        assertEquals(HttpStatus.CONFLICT, rejected.getStatus());
        assertTrue(rejected.getMessage().contains("已保留之前完整的商品数据"));
        assertEquals(96, storedSkus.size());
        assertEquals(originalRaw, stored.get().getRawData());
        assertEquals(originalNormalized, stored.get().getNormalizedData());
        verify(captureMapper, never()).updateById(any(ProductCapture.class));
        verify(skuMapper, never()).delete(any());
        verify(imageMapper, never()).delete(any());
        verify(fieldSourceMapper, never()).delete(any());

        var refreshed = service.create(captureRequest(updatedSkus, complete), "capture-preserve-96", principal("org-a"));
        assertEquals(original.capture().getId(), refreshed.capture().getId());
        assertEquals(96, refreshed.skus().size());
        assertTrue(refreshed.skus().stream().allMatch(sku -> new BigDecimal("109.00").compareTo(sku.getPrice()) == 0));
        assertEquals(true, ((Map<?, ?>) refreshed.normalizedData().get("skuCompleteness")).get("complete"));
    }

    @Test
    void recaptureCannotOverwriteApprovedProduct() {
        AtomicReference<ProductCapture> stored = new AtomicReference<>();
        when(captureMapper.selectOne(any())).thenAnswer(invocation -> stored.get());
        when(captureMapper.insert(any(ProductCapture.class))).thenAnswer(invocation -> {
            stored.set(invocation.getArgument(0));
            return 1;
        });
        Map<String, Object> request = Map.of(
                "sourceUrl", "https://shopee.ph/a-i.123.456",
                "title", "首次采集"
        );
        ProductCapture created = service.create(
                request, "capture-approved-immutable", principal("org-a")
        ).capture();
        created.startImageProcessing();
        created.imagesReady();
        created.approve("reviewer-1");

        BusinessException failure = assertThrows(BusinessException.class, () -> service.create(
                Map.of("sourceUrl", "https://shopee.ph/a-i.123.456", "title", "恶意覆盖"),
                "capture-approved-immutable", principal("org-a")
        ));

        assertEquals(HttpStatus.CONFLICT, failure.getStatus());
        assertEquals("首次采集", created.getTitle());
        assertEquals("APPROVED", created.getStatus());
    }

    @Test
    void recaptureCannotOverwriteDraftCreatedByAnotherUser() {
        AtomicReference<ProductCapture> stored = storedCapture();
        Map<String, Object> original = Map.of(
                "sourceUrl", "https://shopee.ph/a-i.123.456", "title", "首次采集"
        );
        service.create(original, "capture-other-owner", principal("org-a", "user-1"));

        BusinessException failure = assertThrows(BusinessException.class, () -> service.create(
                Map.of("sourceUrl", "https://shopee.ph/a-i.123.456", "title", "越权覆盖"),
                "capture-other-owner", principal("org-a", "user-2")
        ));

        assertEquals(HttpStatus.CONFLICT, failure.getStatus());
        assertEquals("首次采集", stored.get().getTitle());
    }

    @Test
    void recaptureCannotOverwriteReadyOrFailedDraft() {
        AtomicReference<ProductCapture> stored = storedCapture();
        Map<String, Object> original = Map.of(
                "sourceUrl", "https://shopee.ph/a-i.123.456", "title", "首次采集"
        );
        ProductCapture capture = service.create(
                original, "capture-processed-state", principal("org-a")
        ).capture();
        capture.startImageProcessing();
        capture.imagesReady();

        BusinessException readyFailure = assertThrows(BusinessException.class, () -> service.create(
                original, "capture-processed-state", principal("org-a")
        ));
        assertEquals(HttpStatus.CONFLICT, readyFailure.getStatus());

        capture.updateDraft(
                capture.getTitle(), capture.getDescription(), capture.getCategoryName(),
                capture.getBrandName(), capture.getCurrency(), capture.getPriceMin(),
                capture.getPriceMax(), capture.getNormalizedData()
        );
        capture.fail("processing failed");
        BusinessException failedFailure = assertThrows(BusinessException.class, () -> service.create(
                original, "capture-processed-state", principal("org-a")
        ));

        assertEquals(HttpStatus.CONFLICT, failedFailure.getStatus());
        assertEquals("首次采集", stored.get().getTitle());
    }

    @Test
    void explicitlyConfirmedSkuMetadataBlocksLaterCollectorRecapture() throws Exception {
        AtomicReference<ProductCapture> stored = storedCapture();
        Map<String, Object> original = Map.of(
                "sourceUrl", "https://shopee.ph/a-i.123.456", "title", "首次采集"
        );
        ProductCapture capture = service.create(
                original, "capture-user-edited", principal("org-a")
        ).capture();
        service.patch(capture.getId(), Map.of(
                "version", capture.getVersion(),
                "skuCompleteness", Map.of(
                        "expectedCount", 0, "capturedCount", 0,
                        "complete", true, "source", "USER",
                        "manualConfirmed", true, "issues", List.of()
                )
        ), principal("org-a"));

        BusinessException failure = assertThrows(BusinessException.class, () -> service.create(
                Map.of("sourceUrl", "https://shopee.ph/a-i.123.456", "title", "插件覆盖"),
                "capture-user-edited", principal("org-a")
        ));

        assertEquals(HttpStatus.CONFLICT, failure.getStatus());
        Map<?, ?> completeness = (Map<?, ?>) new ObjectMapper().readValue(
                stored.get().getNormalizedData(), Map.class
        ).get("skuCompleteness");
        assertEquals("USER", completeness.get("source"));
    }

    @Test
    void patchingImagesPersistsUserEditSourceMarker() {
        ProductCapture capture = capture("org-a");
        when(captureMapper.selectOne(any())).thenReturn(capture);

        service.patch(capture.getId(), Map.of(
                "version", capture.getVersion(),
                "images", List.of("https://cdn.example.com/reviewer.webp")
        ), principal("org-a"));

        ArgumentCaptor<ProductCaptureFieldSource> sources =
                ArgumentCaptor.forClass(ProductCaptureFieldSource.class);
        verify(fieldSourceMapper, org.mockito.Mockito.atLeastOnce()).insert(sources.capture());
        assertTrue(sources.getAllValues().stream().anyMatch(source ->
                "images".equals(source.getFieldName()) && "USER".equals(source.getSourceType())));
    }

    @Test
    void patchingScalarAliasPersistsUserEditSourceMarker() {
        ProductCapture capture = capture("org-a");
        when(captureMapper.selectOne(any())).thenReturn(capture);

        service.patch(capture.getId(), Map.of(
                "version", capture.getVersion(), "name", "人工修改标题"
        ), principal("org-a"));

        ArgumentCaptor<ProductCaptureFieldSource> sources =
                ArgumentCaptor.forClass(ProductCaptureFieldSource.class);
        verify(fieldSourceMapper, org.mockito.Mockito.atLeastOnce()).insert(sources.capture());
        assertTrue(sources.getAllValues().stream().anyMatch(source ->
                "title".equals(source.getFieldName())
                        && "USER".equals(source.getSourceType())
                        && "$.name".equals(source.getSourcePath())));
    }

    @Test
    void collectorFieldSourcesAreClampedToTrustedAutomaticSource() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        Map<String, Object> request = new java.util.LinkedHashMap<>();
        request.put("sourceUrl", "https://shopee.ph/a-i.123.456");
        request.put("title", "来源保护商品");
        request.put("fieldSources", List.of(
                Map.of("field", "title", "source", "USER", "path", "$.title"),
                Map.of("field", "priceMin", "source", "REEFAPI", "path", "$.price"),
                Map.of("field", "brandName", "source", "TMAPI", "path", "$.brand")
        ));

        service.create(request, "capture-clamped-sources", principal("org-a"));

        ArgumentCaptor<ProductCaptureFieldSource> sources =
                ArgumentCaptor.forClass(ProductCaptureFieldSource.class);
        verify(fieldSourceMapper, org.mockito.Mockito.atLeast(3)).insert(sources.capture());
        assertTrue(sources.getAllValues().stream()
                .allMatch(source -> "DOM".equals(source.getSourceType())));
    }

    @Test
    void patchFieldSourcesAreAlwaysRecordedAsUserAuthored() {
        ProductCapture capture = capture("org-a");
        when(captureMapper.selectOne(any())).thenReturn(capture);

        service.patch(capture.getId(), Map.of(
                "version", capture.getVersion(),
                "title", "人工标题",
                "fieldSources", List.of(Map.of(
                        "field", "title", "source", "REEFAPI", "path", "$.title"
                ))
        ), principal("org-a"));

        ArgumentCaptor<ProductCaptureFieldSource> sources =
                ArgumentCaptor.forClass(ProductCaptureFieldSource.class);
        verify(fieldSourceMapper, org.mockito.Mockito.atLeastOnce()).insert(sources.capture());
        assertTrue(sources.getAllValues().stream()
                .allMatch(source -> "USER".equals(source.getSourceType())));
    }

    @Test
    void tenantScopedLookupReturnsNotFoundForAnotherOrganization() {
        when(captureMapper.selectOne(any())).thenReturn(null);
        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.get("capture-id", principal("org-b")));
        assertEquals(HttpStatus.NOT_FOUND, failure.getStatus());
    }

    @Test
    void retryingImageProcessingReusesAlreadyProcessedImages() throws Exception {
        ProductCapture capture = capture("org-a");
        capture.fail("earlier image failed");
        ProductCaptureImage completed = new ProductCaptureImage(
                "org-a", capture.getId(), "https://cdn.example.com/completed-original.webp",
                "MAIN", null, 0, "image/webp", "{}");
        completed.processed("https://cdn.example.com/completed-clean.webp");
        ProductCaptureImage retry = new ProductCaptureImage(
                "org-a", capture.getId(), "https://cdn.example.com/retry-original.webp",
                "GALLERY", null, 1, "image/webp", "{}");
        retry.failed("temporary provider failure");
        when(captureMapper.selectOne(any())).thenReturn(capture);
        when(imageMapper.selectList(any())).thenReturn(List.of(completed, retry));
        when(imageJobMapper.selectOne(any())).thenReturn(null);
        WatermarkRemovalProvider provider = mock(WatermarkRemovalProvider.class);
        when(provider.code()).thenReturn("TEST_WATERMARK");
        when(provider.process(any(ProductCapture.class), any(ProductCaptureImage.class)))
                .thenReturn(new WatermarkRemovalProvider.ProcessedImage(
                        "https://cdn.example.com/retry-clean.webp", Map.of("requestId", "wm-2")));
        when(watermarkRegistry.current()).thenReturn(provider);

        ProductCaptureService.ImageProcessResult result = service.processImages(
                capture.getId(), Map.of(), "retry-images-123", principal("org-a"));

        assertEquals("SUCCEEDED", result.job().getStatus(), result.job().getErrorMessage());
        assertEquals(2, result.job().getTotalImages());
        assertEquals(2, result.job().getProcessedImages());
        assertEquals("READY", result.capture().capture().getStatus());
        assertEquals("https://cdn.example.com/completed-clean.webp", completed.getProcessedUrl());
        verify(provider, never()).process(capture, completed);
        verify(provider).process(capture, retry);
    }

    @Test
    void publishRequiresConfirmationAndPriorApproval() {
        ProductCapture draft = capture("org-a");
        when(captureMapper.selectOne(any())).thenReturn(draft);
        when(publishAuditMapper.selectOne(any())).thenReturn(null);

        BusinessException notConfirmed = assertThrows(BusinessException.class,
                () -> service.publish(draft.getId(), Map.of("confirmed", false),
                        "publish-key-0001", principal("org-a")));
        assertEquals(HttpStatus.BAD_REQUEST, notConfirmed.getStatus());

        BusinessException notApproved = assertThrows(BusinessException.class,
                () -> service.publish(draft.getId(), Map.of(
                                "confirmed", true, "destinationPlatform", "SHOPEE", "shopId", "123"),
                        "publish-key-0002", principal("org-a")));
        assertEquals(HttpStatus.CONFLICT, notApproved.getStatus());
    }

    @Test
    void dryRunPublishStillRequiresTargetShopId() {
        ProductCapture approved = capture("org-a");
        approved.startImageProcessing();
        approved.imagesReady();
        approved.approve("reviewer-1");
        when(captureMapper.selectOne(any())).thenReturn(approved);

        BusinessException failure = assertThrows(BusinessException.class, () -> service.publish(
                approved.getId(), Map.of(
                        "confirmed", true, "destinationPlatform", "SHOPEE"
                ), "publish-missing-shop", principal("org-a")
        ));

        assertEquals(HttpStatus.BAD_REQUEST, failure.getStatus());
        assertTrue(failure.getMessage().contains("店铺"));
        verify(publishAuditMapper, never()).insert(any(ProductPublishAudit.class));
        verify(publishingRegistry, never()).current();
    }

    @Test
    void approvedDryRunCreatesAuditButDoesNotMarkProductPublished() {
        ProductCapture approved = capture("org-a");
        approved.startImageProcessing();
        approved.imagesReady();
        approved.approve("reviewer-1");
        when(captureMapper.selectOne(any())).thenReturn(approved);
        when(publishAuditMapper.selectOne(any())).thenReturn(null);
        when(publishingRegistry.forPlatform("SHOPEE")).thenReturn(new DryRunProductPublishingProvider());

        ProductCaptureService.PublishResult result = service.publish(
                approved.getId(), Map.of(
                        "confirmed", true,
                        "destinationPlatform", "SHOPEE",
                        "shopId", "123"
                ), "publish-key-0003", principal("org-a")
        );

        ProductPublishAudit audit = result.audit();
        assertTrue(audit.isDryRun());
        assertEquals("DRY_RUN_SUCCEEDED", audit.getStatus());
        assertEquals("APPROVED", approved.getStatus());
        assertNull(approved.getPublishedAt());
    }

    @Test
    void headerOnlyPublishPassesResolvedKeyToProviderWithoutChangingAuditOrRetryIdentity() {
        ProductCapture approved = capture("org-a");
        approved.startImageProcessing(); approved.imagesReady(); approved.approve("reviewer-1");
        when(captureMapper.selectOne(any())).thenReturn(approved);
        when(publishAuditMapper.selectOne(any())).thenReturn(null);
        var provider = mock(com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.class);
        when(provider.code()).thenReturn("TIKTOK_SHOP_OFFICIAL_202309");
        when(publishingRegistry.forPlatform("TIKTOK")).thenReturn(provider);
        Map<String, Object> request = Map.of("confirmed", true, "destinationPlatform", "TIKTOK_SHOP",
                "shopId", "target-tiktok-shop", "publishStock", 999);
        String headerKey = "header-only-publish-0001";
        AtomicReference<Map<String, Object>> providerBody = new AtomicReference<>();
        when(provider.publish(any(), anyString(), anyString(), any(), any())).thenAnswer(call -> {
            Map<String, Object> parameters = call.getArgument(3);
            providerBody.set(new java.util.LinkedHashMap<>(parameters));
            parameters.put("providerOnlyState", "internal");
            return new com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.PublishResult(
                    "remote-tiktok-product", Map.of("remoteStatus", "DRAFT"));
        });

        ProductCaptureService.PublishResult first = service.publish(approved.getId(), request, headerKey, principal("org-a"));
        Map<String, Object> expectedProviderBody = new java.util.LinkedHashMap<>(request);
        expectedProviderBody.put("idempotencyKey", headerKey);
        assertEquals(expectedProviderBody, providerBody.get());
        assertEquals(headerKey, first.audit().getIdempotencyKey());
        assertEquals("PUBLISHED", first.audit().getStatus());
        String originalAuditJson = first.audit().getRequestJson();
        assertEquals(request, new ObjectMapper().readValue(originalAuditJson, Map.class));
        assertFalse(request.containsKey("idempotencyKey"));
        assertFalse(request.containsKey("providerOnlyState"));

        when(publishAuditMapper.selectOne(any())).thenReturn(first.audit());
        assertSame(first.audit(), service.publish(approved.getId(), request, headerKey, principal("org-a")).audit());
        assertSame(first.audit(), service.publish(approved.getId(), expectedProviderBody, headerKey, principal("org-a")).audit());
        assertEquals(originalAuditJson, first.audit().getRequestJson());
        verify(provider, org.mockito.Mockito.times(1)).publish(any(), anyString(), anyString(), any(), any());
        verify(publishAuditMapper, org.mockito.Mockito.times(1)).insert(any(ProductPublishAudit.class));
    }

    @Test
    void pendingVideoBeforeItemCreateRollsBackProvisionalPublishAuditForWorkflowRetry() {
        ProductCapture approved = capture("org-a");
        approved.startImageProcessing(); approved.imagesReady(); approved.approve("reviewer-1");
        when(captureMapper.selectOne(any())).thenReturn(approved);
        when(publishAuditMapper.selectOne(any())).thenReturn(null);
        var provider = mock(com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.class);
        when(provider.code()).thenReturn("SHOPEE_OFFICIAL_V2");
        when(publishingRegistry.forPlatform("SHOPEE")).thenReturn(provider);
        var pending = new com.yingdao.aicommerce.product.application.provider.VideoUploadPendingException("视频仍在转码");
        when(provider.publish(any(), anyString(), anyString(), any(), any())).thenThrow(pending);
        var manager = mock(org.springframework.transaction.PlatformTransactionManager.class);
        var transaction = new org.springframework.transaction.support.SimpleTransactionStatus();
        when(manager.getTransaction(any())).thenReturn(transaction);
        var factory = new org.springframework.aop.framework.ProxyFactory(service);
        factory.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(manager,
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        var transactionalService = (ProductCaptureService) factory.getProxy();
        var boundaryCalls = new java.util.concurrent.atomic.AtomicInteger();

        assertSame(pending, assertThrows(com.yingdao.aicommerce.product.application.provider.VideoUploadPendingException.class,
                () -> transactionalService.publish(approved.getId(), Map.of("confirmed", true, "destinationPlatform", "SHOPEE", "shopId", "123"),
                        "video-pending-publish", principal("org-a"), boundaryCalls::incrementAndGet)));

        verify(manager).rollback(transaction);
        verify(manager, never()).commit(any());
        assertEquals(0, boundaryCalls.get());
        assertEquals("APPROVED", approved.getStatus());
        verify(publishAuditMapper, org.mockito.Mockito.times(1)).updateById(any(ProductPublishAudit.class));
        assertEquals(org.springframework.transaction.annotation.Propagation.REQUIRES_NEW,
                com.yingdao.aicommerce.product.application.provider.ShopeeProductVideoUploadLedger.class
                        .getAnnotation(org.springframework.transaction.annotation.Transactional.class).propagation());
    }

    @Test
    void pendingExceptionAfterItemCreateBoundaryRemainsFailedAndCannotAuthorizeAnotherCreate() {
        ProductCapture approved = capture("org-a");
        approved.startImageProcessing(); approved.imagesReady(); approved.approve("reviewer-1");
        when(captureMapper.selectOne(any())).thenReturn(approved);
        when(publishAuditMapper.selectOne(any())).thenReturn(null);
        var provider = mock(com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.class);
        when(provider.code()).thenReturn("SHOPEE_OFFICIAL_V2");
        when(publishingRegistry.forPlatform("SHOPEE")).thenReturn(provider);
        when(provider.publish(any(), anyString(), anyString(), any(), any())).thenAnswer(call -> {
            ((com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.ExternalCreateBoundary) call.getArgument(4)).enter();
            throw new com.yingdao.aicommerce.product.application.provider.VideoUploadPendingException("结果尚未确认");
        });
        var boundaryCalls = new java.util.concurrent.atomic.AtomicInteger();
        var result = service.publish(approved.getId(), Map.of("confirmed", true, "destinationPlatform", "SHOPEE", "shopId", "123"),
                "video-after-create", principal("org-a"), boundaryCalls::incrementAndGet);
        assertEquals("FAILED", result.audit().getStatus());
        assertEquals(1, boundaryCalls.get());
    }

    static java.util.stream.Stream<RuntimeException> temporaryPrePublicationFailures() {
        return java.util.stream.Stream.of(
                new com.yingdao.aicommerce.shop.infrastructure.MarketplaceApiException("店铺官方接口请求失败", new java.io.IOException("connection reset")),
                new ProductListingTitleService.TransientTitleException(HttpStatus.TOO_MANY_REQUESTS, "标题模型请求过于频繁"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("temporaryPrePublicationFailures")
    void transportBeforeItemCreateRollsBackProvisionalPublishAuditForWorkflowRetry(RuntimeException pending) {
        ProductCapture approved = capture("org-a");
        approved.startImageProcessing(); approved.imagesReady(); approved.approve("reviewer-1");
        when(captureMapper.selectOne(any())).thenReturn(approved);
        when(publishAuditMapper.selectOne(any())).thenReturn(null);
        var provider = mock(com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.class);
        when(provider.code()).thenReturn("SHOPEE_OFFICIAL_V2");
        when(publishingRegistry.forPlatform("SHOPEE")).thenReturn(provider);
        when(provider.publish(any(), anyString(), anyString(), any(), any())).thenThrow(pending);
        var manager = mock(org.springframework.transaction.PlatformTransactionManager.class);
        var transaction = new org.springframework.transaction.support.SimpleTransactionStatus();
        when(manager.getTransaction(any())).thenReturn(transaction);
        var factory = new org.springframework.aop.framework.ProxyFactory(service);
        factory.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(manager,
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        var transactionalService = (ProductCaptureService) factory.getProxy();
        var boundaryCalls = new java.util.concurrent.atomic.AtomicInteger();

        assertSame(pending, assertThrows(pending.getClass(),
                () -> transactionalService.publish(approved.getId(), Map.of("confirmed", true, "destinationPlatform", "SHOPEE", "shopId", "123"),
                        "video-pending-publish", principal("org-a"), boundaryCalls::incrementAndGet)));

        verify(manager).rollback(transaction);
        verify(manager, never()).commit(any());
        assertEquals(0, boundaryCalls.get());
        assertEquals("APPROVED", approved.getStatus());
        verify(publishAuditMapper, org.mockito.Mockito.times(1)).updateById(any(ProductPublishAudit.class));
        assertEquals(org.springframework.transaction.annotation.Propagation.REQUIRES_NEW,
                com.yingdao.aicommerce.product.application.provider.ShopeeProductVideoUploadLedger.class
                        .getAnnotation(org.springframework.transaction.annotation.Transactional.class).propagation());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("temporaryPrePublicationFailures")
    void transportAfterItemCreateRemainsFailedAndCannotAuthorizeAnotherCreate(RuntimeException pending) {
        ProductCapture approved = capture("org-a");
        approved.startImageProcessing(); approved.imagesReady(); approved.approve("reviewer-1");
        when(captureMapper.selectOne(any())).thenReturn(approved);
        when(publishAuditMapper.selectOne(any())).thenReturn(null);
        var provider = mock(com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.class);
        when(provider.code()).thenReturn("SHOPEE_OFFICIAL_V2");
        when(publishingRegistry.forPlatform("SHOPEE")).thenReturn(provider);
        when(provider.publish(any(), anyString(), anyString(), any(), any())).thenAnswer(call -> {
            ((com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.ExternalCreateBoundary) call.getArgument(4)).enter();
            throw pending;
        });
        var boundaryCalls = new java.util.concurrent.atomic.AtomicInteger();
        var result = service.publish(approved.getId(), Map.of("confirmed", true, "destinationPlatform", "SHOPEE", "shopId", "123"),
                "video-after-create", principal("org-a"), boundaryCalls::incrementAndGet);
        assertEquals("FAILED", result.audit().getStatus());
        assertEquals(1, boundaryCalls.get());
    }

    @Test
    void rollbackOnlyProviderFailureKeepsTheOriginalCauseAndDoesNotLoseTheCreateBoundarySignal() throws Exception {
        for (boolean created : List.of(false, true)) {
            ProductCapture approved = capture("org-a");
            approved.startImageProcessing(); approved.imagesReady(); approved.approve("reviewer-1");
            when(captureMapper.selectOne(any())).thenReturn(approved);
            when(publishAuditMapper.selectOne(any())).thenReturn(null);
            var dataSource = mock(javax.sql.DataSource.class);
            var connection = mock(java.sql.Connection.class);
            when(connection.getAutoCommit()).thenReturn(true);
            when(dataSource.getConnection()).thenReturn(connection);
            var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource);
            var delegate = mock(com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.class);
            when(delegate.code()).thenReturn("TIKTOK_SHOP_OFFICIAL_202309");
            BusinessException original = new BusinessException(HttpStatus.BAD_GATEWAY, "original provider failure");
            when(delegate.publish(any(), anyString(), anyString(), any(), any())).thenAnswer(call -> {
                if (created) ((com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.ExternalCreateBoundary) call.getArgument(4)).enter();
                throw original;
            });
            var attributes = new org.springframework.transaction.interceptor.NameMatchTransactionAttributeSource();
            attributes.addTransactionalMethod("publish", new org.springframework.transaction.interceptor.DefaultTransactionAttribute());
            var providerFactory = new org.springframework.aop.framework.ProxyFactory();
            providerFactory.setTarget(delegate);
            providerFactory.setInterfaces(com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.class);
            providerFactory.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(manager, attributes));
            when(publishingRegistry.forPlatform("TIKTOK")).thenReturn(
                    (com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider) providerFactory.getProxy());
            var serviceFactory = new org.springframework.aop.framework.ProxyFactory(service);
            serviceFactory.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(manager,
                    new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
            ProductCaptureService transactionalService = (ProductCaptureService) serviceFactory.getProxy();
            var boundaryCalls = new java.util.concurrent.atomic.AtomicInteger();

            assertSame(original, assertThrows(BusinessException.class, () -> transactionalService.publish(approved.getId(),
                    Map.of("confirmed", true, "destinationPlatform", "TIKTOK_SHOP", "shopId", "target-shop"),
                    "rollback-cause-" + created, principal("org-a"), boundaryCalls::incrementAndGet)));
            assertEquals(created ? 1 : 0, boundaryCalls.get());
            verify(connection).rollback();
            verify(connection, never()).commit();
            verify(delegate, org.mockito.Mockito.times(1)).publish(any(), anyString(), anyString(), any(), any());
            assertEquals("APPROVED", approved.getStatus());
        }
    }

    @Test
    void publishedProductCanBePublishedToAnotherAuthorizedShop() {
        ProductCapture published = capture("org-a");
        published.startImageProcessing();
        published.imagesReady();
        published.approve("reviewer-1");
        published.published();
        when(captureMapper.selectOne(any())).thenReturn(published);
        when(publishAuditMapper.selectOne(any())).thenReturn(null);
        when(publishingRegistry.forPlatform("SHOPEE"))
                .thenReturn(new DryRunProductPublishingProvider());

        ProductCaptureService.PublishResult result = service.publish(
                published.getId(), Map.of(
                        "confirmed", true,
                        "destinationPlatform", "SHOPEE",
                        "shopId", "shop-2"
                ), "publish-second-shop", principal("org-a")
        );

        assertEquals("shop-2", result.audit().getShopId());
        assertEquals("DRY_RUN_SUCCEEDED", result.audit().getStatus());
        assertEquals("PUBLISHED", published.getStatus());
    }

    @Test
    void concurrentPublicationsToTwoShopsKeepBothConfirmedReceiptsAfterTheCaptureVersionChanges() throws Exception {
        ProductCapture first = capture("org-a");
        first.startImageProcessing(); first.imagesReady(); first.approve("reviewer-1");
        ProductCapture second = capture("org-a");
        second.startImageProcessing(); second.imagesReady(); second.approve("reviewer-1");
        org.springframework.test.util.ReflectionTestUtils.setField(second, "id", first.getId());
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        AtomicReference<ProductCapture> committed = new AtomicReference<>();
        when(captureMapper.selectOne(any())).thenAnswer(call -> call.getArgument(0) instanceof QueryWrapper<?>
                ? committed.get() : reads.getAndIncrement() == 0 ? first : second);
        when(captureMapper.updateById(any(ProductCapture.class))).thenAnswer(call -> {
            synchronized (committed) {
                ProductCapture candidate = call.getArgument(0);
                if (committed.get() != null) return 0;
                org.springframework.test.util.ReflectionTestUtils.setField(candidate, "version", candidate.getVersion() + 1);
                committed.set(candidate);
                return 1;
            }
        });
        var bothCreating = new java.util.concurrent.CyclicBarrier(2);
        var provider = mock(com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.class);
        when(provider.code()).thenReturn("TIKTOK_SHOP_OFFICIAL_202309");
        when(provider.publish(any(), anyString(), anyString(), any(), any())).thenAnswer(call -> {
            bothCreating.await(5, java.util.concurrent.TimeUnit.SECONDS);
            ((com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.ExternalCreateBoundary) call.getArgument(4)).enter();
            String shopId = call.getArgument(2);
            return new com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.PublishResult(
                    "product-" + shopId, Map.of("remoteStatus", "DRAFT", "remoteSkuIds", Map.of("source-sku", "sku-" + shopId)));
        });
        when(publishingRegistry.forPlatform("TIKTOK")).thenReturn(provider);
        var boundaries = new java.util.concurrent.atomic.AtomicInteger();
        try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var results = List.of("shop-1", "shop-2").stream().map(shop -> executor.submit(() -> service.publish(
                    first.getId(), Map.of("confirmed", true, "destinationPlatform", "TIKTOK_SHOP", "shopId", shop),
                    "concurrent-" + shop, principal("org-a"), boundaries::incrementAndGet))).toList();
            for (var pending : results) {
                var result = pending.get(10, java.util.concurrent.TimeUnit.SECONDS);
                assertEquals("PUBLISHED", result.audit().getStatus());
                assertEquals("product-" + result.audit().getShopId(), result.audit().getExternalId());
                var receipt = new ObjectMapper().readValue(result.audit().getResponseJson(), Map.class);
                assertEquals("DRAFT", receipt.get("remoteStatus"));
                assertEquals(Map.of("source-sku", "sku-" + result.audit().getShopId()), receipt.get("remoteSkuIds"));
                assertSame(committed.get(), result.capture().capture());
                assertEquals(1, result.capture().capture().getVersion());
            }
        }
        assertEquals(2, boundaries.get());
        verify(provider, org.mockito.Mockito.times(2)).publish(any(), anyString(), anyString(), any(), any());
        verify(captureMapper, org.mockito.Mockito.times(2)).updateById(any(ProductCapture.class));
        verify(publishAuditMapper, org.mockito.Mockito.times(4)).updateById(any(ProductPublishAudit.class));
    }

    @Test
    void confirmedPublicationPreservesAConcurrentUserEditAndReturnsTheCurrentCapture() {
        ProductCapture stale = capture("org-a");
        stale.startImageProcessing(); stale.imagesReady(); stale.approve("reviewer-1");
        ProductCapture edited = capture("org-a");
        org.springframework.test.util.ReflectionTestUtils.setField(edited, "id", stale.getId());
        org.springframework.test.util.ReflectionTestUtils.setField(edited, "version", 1L);
        edited.updateDraft("用户的新标题", "新的商品内容", null, null, "PHP", BigDecimal.ONE, BigDecimal.ONE, "{}");
        when(captureMapper.selectOne(any())).thenAnswer(call -> call.getArgument(0) instanceof QueryWrapper<?>
                ? edited : stale);
        when(captureMapper.updateById(any(ProductCapture.class))).thenReturn(0);
        var provider = mock(com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.class);
        when(provider.code()).thenReturn("TIKTOK_SHOP_OFFICIAL_202309");
        when(provider.publish(any(), anyString(), anyString(), any(), any())).thenReturn(
                new com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.PublishResult(
                        "confirmed-product", Map.of("remoteStatus", "DRAFT", "remoteSkuIds", Map.of("sku", "remote-sku"))));
        when(publishingRegistry.forPlatform("TIKTOK")).thenReturn(provider);

        var result = service.publish(stale.getId(),
                Map.of("confirmed", true, "destinationPlatform", "TIKTOK_SHOP", "shopId", "shop-1"),
                "concurrent-user-edit", principal("org-a"));

        assertEquals("PUBLISHED", result.audit().getStatus());
        assertEquals("confirmed-product", result.audit().getExternalId());
        assertNull(result.audit().getErrorMessage());
        var receipt = new ObjectMapper().readValue(result.audit().getResponseJson(), Map.class);
        assertEquals("DRAFT", receipt.get("remoteStatus"));
        assertEquals(Map.of("sku", "remote-sku"), receipt.get("remoteSkuIds"));
        assertSame(edited, result.capture().capture());
        assertEquals("用户的新标题", edited.getTitle());
        assertEquals("CAPTURED", edited.getStatus());
        assertEquals(1, edited.getVersion());
        verify(captureMapper).updateById(stale);
        verify(captureMapper, never()).updateById(edited);
        verify(provider).publish(any(), anyString(), anyString(), any(), any());
        @SuppressWarnings("unchecked") var query = ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(captureMapper, org.mockito.Mockito.times(2)).selectOne(query.capture());
        var currentRead = (QueryWrapper<?>) query.getAllValues().getLast();
        assertTrue(currentRead.getSqlSegment().endsWith("FOR SHARE"));
        assertTrue(currentRead.getSqlSegment().contains("organization_id"));
        assertTrue(currentRead.getParamNameValuePairs().containsValue("org-a"));
        assertTrue(currentRead.getParamNameValuePairs().containsValue(stale.getId()));
    }

    @Test
    void databaseFailureAfterConfirmedCreationStillRollsBackAndKeepsTheCreateBoundary() throws Exception {
        ProductCapture approved = capture("org-a");
        approved.startImageProcessing(); approved.imagesReady(); approved.approve("reviewer-1");
        when(captureMapper.selectOne(any())).thenReturn(approved);
        var databaseFailure = new org.springframework.dao.CannotAcquireLockException("capture update failed");
        when(captureMapper.updateById(any(ProductCapture.class))).thenThrow(databaseFailure);
        var provider = mock(com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.class);
        when(provider.code()).thenReturn("TIKTOK_SHOP_OFFICIAL_202309");
        when(provider.publish(any(), anyString(), anyString(), any(), any())).thenAnswer(call -> {
            ((com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.ExternalCreateBoundary) call.getArgument(4)).enter();
            return new com.yingdao.aicommerce.product.application.provider.ProductPublishingProvider.PublishResult(
                    "confirmed-product", Map.of("remoteStatus", "DRAFT"));
        });
        when(publishingRegistry.forPlatform("TIKTOK")).thenReturn(provider);
        var dataSource = mock(javax.sql.DataSource.class);
        var connection = mock(java.sql.Connection.class);
        when(connection.getAutoCommit()).thenReturn(true);
        when(dataSource.getConnection()).thenReturn(connection);
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource);
        var factory = new org.springframework.aop.framework.ProxyFactory(service);
        factory.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(manager,
                new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
        ProductCaptureService proxy = (ProductCaptureService) factory.getProxy();
        var boundaries = new java.util.concurrent.atomic.AtomicInteger();

        assertSame(databaseFailure, assertThrows(org.springframework.dao.CannotAcquireLockException.class,
                () -> proxy.publish(approved.getId(),
                        Map.of("confirmed", true, "destinationPlatform", "TIKTOK_SHOP", "shopId", "shop-1"),
                        "confirmed-db-failure", principal("org-a"), boundaries::incrementAndGet)));

        assertEquals(1, boundaries.get());
        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(provider).publish(any(), anyString(), anyString(), any(), any());
        verify(publishAuditMapper).updateById(any(ProductPublishAudit.class));
    }

    @Test
    void reusedPublishIdempotencyKeyCannotTargetADifferentShop() {
        ProductCapture approved = capture("org-a");
        approved.startImageProcessing();
        approved.imagesReady();
        approved.approve("reviewer-1");
        ProductPublishAudit firstShopAudit = new ProductPublishAudit(
                "org-a", approved.getId(), "user-1", "shared-publish-key",
                "SHOPEE", "shop-1", "DRY_RUN", true, "{}"
        );
        when(captureMapper.selectOne(any())).thenReturn(approved);
        when(publishAuditMapper.selectOne(any())).thenReturn(firstShopAudit);

        BusinessException failure = assertThrows(BusinessException.class, () -> service.publish(
                approved.getId(), Map.of(
                        "confirmed", true,
                        "destinationPlatform", "SHOPEE",
                        "shopId", "shop-2"
                ), "shared-publish-key", principal("org-a")
        ));

        assertEquals(HttpStatus.CONFLICT, failure.getStatus());
        verify(publishingRegistry, never()).forPlatform(anyString());
    }

    @Test
    void reusedPublishIdempotencyKeyCannotChangePublishParameters() {
        ProductCapture approved = capture("org-a");
        approved.startImageProcessing();
        approved.imagesReady();
        approved.approve("reviewer-1");
        ProductPublishAudit originalRequest = new ProductPublishAudit(
                "org-a", approved.getId(), "user-1", "stable-publish-key",
                "SHOPEE", "shop-1", "DRY_RUN", true,
                "{\"confirmed\":true,\"destinationPlatform\":\"SHOPEE\","
                        + "\"shopId\":\"shop-1\",\"publishStock\":10}"
        );
        when(captureMapper.selectOne(any())).thenReturn(approved);
        when(publishAuditMapper.selectOne(any())).thenReturn(originalRequest);

        BusinessException failure = assertThrows(BusinessException.class, () -> service.publish(
                approved.getId(), Map.of(
                        "confirmed", true,
                        "destinationPlatform", "SHOPEE",
                        "shopId", "shop-1",
                        "publishStock", 20
                ), "stable-publish-key", principal("org-a")
        ));

        assertEquals(HttpStatus.CONFLICT, failure.getStatus());
        verify(publishingRegistry, never()).forPlatform(anyString());
    }

    @Test
    void approveAcceptsMissingSkuStockWhenAllRequiredFieldsAreReady() {
        ProductCapture ready = new ProductCapture(
                "org-a", "user-1", "capture-optional-stock-approval", "fingerprint",
                "SHOPEE", "https://shopee.ph/a-i.123.456", "123", "456",
                "商品", "完整描述", null, null, "PHP",
                BigDecimal.TEN, BigDecimal.TEN,
                "{\"skuCompleteness\":{\"expectedCount\":1,\"capturedCount\":1,"
                        + "\"complete\":false,\"source\":\"SHOPEE_PAGE_RESPONSE\","
                        + "\"hasVariants\":false,\"variantDimensionCount\":0,"
                        + "\"issues\":[\"SKU_1_STOCK_MISSING\"]},"
                        + "\"imageCompleteness\":{\"expectedCount\":1,\"capturedCount\":1,"
                        + "\"requiredSkuImageCount\":1,\"coveredSkuImageCount\":1,"
                        + "\"complete\":true,\"issues\":[]}}",
                "{}"
        );
        ready.startImageProcessing();
        ready.imagesReady();
        ProductCaptureImage image = new ProductCaptureImage(
                "org-a", ready.getId(), "https://cdn.example.com/main.webp",
                "MAIN", null, 0, "image/webp", "{}"
        );
        image.processed(image.getOriginalUrl());
        ProductCaptureSku sku = new ProductCaptureSku(
                "org-a", ready.getId(), "model-1", "model-1", null, "默认规格",
                BigDecimal.TEN, BigDecimal.TEN, null, image.getOriginalUrl(),
                "PRODUCT_MAIN", "{}", "{}", 0
        );
        when(captureMapper.selectOne(any())).thenReturn(ready);
        when(imageMapper.selectList(any())).thenReturn(List.of(image));
        when(skuMapper.selectList(any())).thenReturn(List.of(sku));

        ProductCaptureService.CaptureDetail approved = service.approve(
                ready.getId(), principal("org-a")
        );

        assertEquals("APPROVED", approved.capture().getStatus());
        assertNull(approved.skus().getFirst().getStock());
    }

    @Test
    void approveRejectsProductPriceRangeThatDisagreesWithSkuPrices() {
        ProductCapture ready = new ProductCapture(
                "org-a", "user-1", "capture-price-mismatch", "fingerprint",
                "SHOPEE", "https://shopee.ph/a-i.123.456", "123", "456",
                "商品", "完整描述", null, null, "PHP",
                BigDecimal.TEN, BigDecimal.TEN,
                "{\"skuCompleteness\":{\"expectedCount\":2,\"capturedCount\":2,\"complete\":true,\"source\":\"DOM\",\"hasVariants\":true,\"variantDimensionCount\":1,\"issues\":[]}}",
                "{}"
        );
        ready.startImageProcessing();
        ready.imagesReady();
        ProductCaptureImage image = new ProductCaptureImage(
                "org-a", ready.getId(), "https://cdn.example.com/a.webp",
                "MAIN", null, 0, "image/webp", "{}"
        );
        image.processed(image.getOriginalUrl());
        ProductCaptureSku low = new ProductCaptureSku(
                "org-a", ready.getId(), "model-1", "model-1", null, "红色",
                BigDecimal.TEN, BigDecimal.TEN, 5, "https://cdn.example.com/a.webp",
                "MODEL", "{\"颜色\":\"红色\"}", "{}", 0
        );
        ProductCaptureSku high = new ProductCaptureSku(
                "org-a", ready.getId(), "model-2", "model-2", null, "蓝色",
                new BigDecimal("12.00"), new BigDecimal("12.00"), 5,
                "https://cdn.example.com/a.webp", "MODEL",
                "{\"颜色\":\"蓝色\"}", "{}", 1
        );
        when(captureMapper.selectOne(any())).thenReturn(ready);
        when(imageMapper.selectList(any())).thenReturn(List.of(image));
        when(skuMapper.selectList(any())).thenReturn(List.of(low, high));

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.approve(ready.getId(), principal("org-a")));

        assertEquals(HttpStatus.CONFLICT, failure.getStatus());
        assertTrue(failure.getMessage().contains("商品价格区间与 SKU 售价不一致"));
        assertEquals("READY", ready.getStatus());
    }

    @Test
    void approveRejectsSkuImageThatWasNotPartOfTheProcessedImageSet() {
        ProductCapture ready = new ProductCapture(
                "org-a", "user-1", "capture-unprocessed-sku-image", "fingerprint",
                "SHOPEE", "https://shopee.ph/a-i.123.456", "123", "456",
                "商品", "完整描述", null, null, "PHP",
                BigDecimal.TEN, BigDecimal.TEN,
                "{\"skuCompleteness\":{\"expectedCount\":1,\"capturedCount\":1,\"complete\":true,\"source\":\"DOM\"},"
                        + "\"imageCompleteness\":{\"expectedCount\":2,\"capturedCount\":2,"
                        + "\"requiredSkuImageCount\":1,\"coveredSkuImageCount\":1,"
                        + "\"complete\":true,\"issues\":[]}}",
                "{}"
        );
        ready.startImageProcessing();
        ready.imagesReady();
        ProductCaptureImage main = new ProductCaptureImage(
                "org-a", ready.getId(), "https://cdn.example.com/main.webp",
                "MAIN", null, 0, "image/webp", "{}"
        );
        main.processed(main.getOriginalUrl());
        ProductCaptureSku sku = new ProductCaptureSku(
                "org-a", ready.getId(), "model-1", "model-1", null, "默认规格",
                BigDecimal.TEN, BigDecimal.TEN, 5, "https://cdn.example.com/model-1.webp",
                "MODEL", "{}", "{}", 0
        );
        when(captureMapper.selectOne(any())).thenReturn(ready);
        when(imageMapper.selectList(any())).thenReturn(List.of(main));
        when(skuMapper.selectList(any())).thenReturn(List.of(sku));

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.approve(ready.getId(), principal("org-a")));

        assertEquals(HttpStatus.CONFLICT, failure.getStatus());
        assertTrue(failure.getMessage().contains("尚未处理完成的 SKU 图片"));
        assertEquals("READY", ready.getStatus());
    }

    @Test
    void approveRejectsDraftWithoutImageCompletenessMetadata() {
        ProductCapture ready = new ProductCapture(
                "org-a", "user-1", "capture-missing-image-metadata", "fingerprint",
                "SHOPEE", "https://shopee.ph/a-i.123.456", "123", "456",
                "商品", "完整描述", null, null, "PHP",
                BigDecimal.TEN, BigDecimal.TEN,
                "{\"skuCompleteness\":{\"expectedCount\":1,\"capturedCount\":1,"
                        + "\"complete\":true,\"source\":\"DOM\",\"hasVariants\":false,"
                        + "\"variantDimensionCount\":0,\"issues\":[]}}",
                "{}"
        );
        ready.startImageProcessing();
        ready.imagesReady();
        ProductCaptureImage image = new ProductCaptureImage(
                "org-a", ready.getId(), "https://cdn.example.com/main.webp",
                "MAIN", null, 0, "image/webp", "{}"
        );
        image.processed(image.getOriginalUrl());
        ProductCaptureSku sku = new ProductCaptureSku(
                "org-a", ready.getId(), "model-1", "model-1", null, "默认规格",
                BigDecimal.TEN, BigDecimal.TEN, 5, image.getOriginalUrl(),
                "PRODUCT_MAIN", "{}", "{}", 0
        );
        when(captureMapper.selectOne(any())).thenReturn(ready);
        when(imageMapper.selectList(any())).thenReturn(List.of(image));
        when(skuMapper.selectList(any())).thenReturn(List.of(sku));

        BusinessException failure = assertThrows(BusinessException.class,
                () -> service.approve(ready.getId(), principal("org-a")));

        assertEquals(HttpStatus.CONFLICT, failure.getStatus());
        assertTrue(failure.getMessage().contains("商品图片完整性声明"));
        assertEquals("READY", ready.getStatus());
    }

    @Test
    void approveAcceptsServerVerifiedCompleteSkuSet() {
        ProductCapture ready = new ProductCapture(
                "org-a", "user-1", "capture-complete-key", "fingerprint",
                "SHOPEE", "https://shopee.ph/a-i.123.456", "123", "456",
                "商品", "完整描述", null, null, "PHP",
                BigDecimal.TEN, BigDecimal.TEN,
                "{\"skuCompleteness\":{\"expectedCount\":1,\"capturedCount\":1,\"complete\":true,\"source\":\"DOM\"},"
                        + "\"imageCompleteness\":{\"expectedCount\":2,\"capturedCount\":2,"
                        + "\"requiredSkuImageCount\":1,\"coveredSkuImageCount\":1,"
                        + "\"complete\":true,\"issues\":[]}}",
                "{}"
        );
        ready.startImageProcessing();
        ready.imagesReady();
        ProductCaptureImage image = new ProductCaptureImage(
                "org-a", ready.getId(), "https://cdn.example.com/a.webp",
                "MAIN", null, 0, "image/webp", "{}"
        );
        image.processed(image.getOriginalUrl());
        ProductCaptureImage variantImage = new ProductCaptureImage(
                "org-a", ready.getId(), "https://cdn.example.com/model-1.webp",
                "VARIANT", "红色 / M", 1, "image/webp", "{}"
        );
        variantImage.processed(variantImage.getOriginalUrl());
        ProductCaptureSku sku = new ProductCaptureSku(
                "org-a", ready.getId(), "model-1", "model-1", null, "红色 / M",
                BigDecimal.TEN, BigDecimal.TEN, 5, "https://cdn.example.com/model-1.webp",
                "MODEL", "{\"颜色\":\"红色\",\"尺码\":\"M\"}", "{}", 0
        );
        when(captureMapper.selectOne(any())).thenReturn(ready);
        when(imageMapper.selectList(any())).thenReturn(List.of(image, variantImage));
        when(skuMapper.selectList(any())).thenReturn(List.of(sku));

        ProductCaptureService.CaptureDetail approved = service.approve(
                ready.getId(), principal("org-a")
        );

        assertEquals("APPROVED", approved.capture().getStatus());
    }

    private Map<String, Object> captureRequest(List<Map<String, Object>> skus,
                                               Map<String, Object> skuCompleteness) {
        return Map.of(
                "sourceUrl", "https://shopee.ph/a-i.123.456",
                "title", "DOM 商品",
                "description", "完整描述",
                "skus", skus,
                "skuCompleteness", skuCompleteness
        );
    }

    private Map<String, Object> completeSku(String id, Map<String, Object> attributes) {
        return Map.of(
                "externalSkuId", id,
                "variationName", id,
                "price", "99.00",
                "originalPrice", "129.00",
                "stock", 8,
                "imageUrl", "https://cdn.example.com/" + id + ".webp",
                "imageSource", "MODEL",
                "attributes", attributes
        );
    }

    private Map<String, Object> completeSkuAtPrice(String id, BigDecimal price,
                                                    Map<String, Object> attributes) {
        return Map.of(
                "externalSkuId", id,
                "variationName", id,
                "price", price,
                "originalPrice", price,
                "stock", 8,
                "imageUrl", "https://cdn.example.com/" + id + ".webp",
                "imageSource", "MODEL",
                "attributes", attributes
        );
    }

    private ProductCaptureSku persistedSku(ProductCapture capture, String id, BigDecimal price,
                                            Map<String, Object> attributes) {
        return new ProductCaptureSku(
                capture.getOrganizationId(), capture.getId(), id, id, null, id,
                price, price, 8, "https://cdn.example.com/" + id + ".webp",
                "MODEL", new ObjectMapper().writeValueAsString(attributes), "{}", 0
        );
    }

    private ProductCapture capture(String organizationId) {
        return new ProductCapture(
                organizationId, "user-1", "capture-test-key", "fingerprint",
                "SHOPEE", "https://shopee.ph/a-i.123.456", "123", "456",
                "商品", "完整描述", null, null, "PHP",
                BigDecimal.TEN, BigDecimal.TEN, "{}", "{}"
        );
    }

    private PlatformPrincipal principal(String organizationId) {
        return principal(organizationId, "user-1");
    }

    private PlatformPrincipal principal(String organizationId, String userId) {
        return new PlatformPrincipal(
                userId, organizationId, "tenant", "13800000000", "测试用户",
                "password", true, List.of("ADMIN"), List.of(
                        "product:collect", "product:view", "product:edit",
                        "product:publish", "asset:watermark"
                )
        );
    }

    private AtomicReference<ProductCapture> storedCapture() {
        AtomicReference<ProductCapture> stored = new AtomicReference<>();
        when(captureMapper.selectOne(any())).thenAnswer(invocation -> stored.get());
        when(captureMapper.insert(any(ProductCapture.class))).thenAnswer(invocation -> {
            stored.set(invocation.getArgument(0));
            return 1;
        });
        return stored;
    }
}
