package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.auth.PlatformPrincipal;
import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import com.yingdao.aicommerce.product.domain.ProductCaptureSku;
import com.yingdao.aicommerce.product.mapper.ProductCaptureImageMapper;
import com.yingdao.aicommerce.product.mapper.ProductCaptureMapper;
import com.yingdao.aicommerce.product.mapper.ProductCaptureSkuMapper;
import com.yingdao.aicommerce.product.domain.ProductPublishWorkflow;
import com.yingdao.aicommerce.product.mapper.ProductImageProcessingJobMapper;
import com.yingdao.aicommerce.product.mapper.ProductPublishAuditMapper;
import com.yingdao.aicommerce.product.mapper.ProductPublishWorkflowMapper;
import com.yingdao.aicommerce.saas.application.ModelConfigService;
import com.yingdao.aicommerce.shop.application.ShopIntegrationSettings;
import com.yingdao.aicommerce.shop.domain.Shop;
import com.yingdao.aicommerce.shop.mapper.ShopMapper;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProductMultiStylePrintTest {
    private final ObjectMapper json = new ObjectMapper();
    private final ProductCaptureTemplateService templates = mock(ProductCaptureTemplateService.class);
    private final ProductCaptureMapper captureMapper = mock(ProductCaptureMapper.class);
    private final List<ProductCaptureSku> rows = new ArrayList<>();
    private final List<ProductCaptureImage> images = new ArrayList<>();
    private final AtomicReference<ProductCapture> saved = new AtomicReference<>();
    private final PlatformPrincipal user = new PlatformPrincipal("maker", "org", "org", "maker", "Maker", "", true,
            List.of(), List.of("product:edit", "product:publish"));
    private final List<ProductCaptureTemplateService.Size> sizes = List.of("S", "M", "L", "XL", "2XL", "3XL").stream()
            .map(size -> new ProductCaptureTemplateService.Size(UUID.randomUUID().toString(), size, size, BigDecimal.TEN, null, null, null)).toList();
    private final List<ProductCaptureTemplateService.Color> colors = List.of("White", "Black", "Gray", "Red", "Brown").stream()
            .map(name -> new ProductCaptureTemplateService.Color(name, name, "#222222", ProductSkuNaming.color(name))).toList();
    private final ProductPrintListingProfile offer = new ProductPrintListingProfile("SHOPEE", "PH", "Shared product",
            new BigDecimal("299"), 0, "82", "", "", List.of());
    private final ProductCaptureTemplateService.VariantView tee = style("tee", "Classic", "A12", sizes, List.of(offer));
    private final ProductCaptureTemplateService.VariantView vest = style("vest", "Tank", "A13", sizes, List.of());
    private final ProductPrintProductionService.Settings selection =
            new ProductPrintProductionService.Settings("art", "template", 3L, true, List.of(vest.id(), tee.id()));
    private ProductPrintProductionService production;
    private MultipartFile teeImage, vestImage;

    @BeforeEach void setUp() throws Exception {
        teeImage = png(0x001122);
        vestImage = png(0x334455);
        var source = new ProductCapture("org", "maker", "key", "hash", "UPLOAD", "", null, "upload", "Source",
                null, null, null, null, null, null, "{}", "{}");
        source.assignPrintSource();
        var captures = mock(ProductCaptureService.class);
        when(captures.getPrintSource("source", user)).thenReturn(
                new ProductCaptureService.PrintSource(source, List.of()));
        var print = mock(ProductPrintCaptureService.class);
        when(print.results("source", user)).thenReturn(List.of(
                new CommerceSampleService.CaptureResult("image", "art", "READY", "/art", "", false)));
        setTemplate(tee, vest);
        var imageMapper = mock(ProductCaptureImageMapper.class);
        var skuMapper = mock(ProductCaptureSkuMapper.class);
        when(captureMapper.insert(any(ProductCapture.class))).thenAnswer(call -> { saved.set(call.getArgument(0)); return 1; });
        when(skuMapper.insert(any(ProductCaptureSku.class))).thenAnswer(call -> { rows.add(call.getArgument(0)); return 1; });
        when(skuMapper.selectPrintDraftSkus(anyString(), anyString())).thenAnswer(call -> List.copyOf(rows));
        when(imageMapper.insert(any(ProductCaptureImage.class))).thenAnswer(call -> { images.add(call.getArgument(0)); return 1; });
        var archive = mock(CommerceImageArchive.class);
        when(archive.store(eq("org"), any(byte[].class))).thenAnswer(call -> {
            byte[] bytes = call.getArgument(1);
            String hash = CommerceImageArchive.sha(bytes);
            return new CommerceImageArchive.Archived("a".repeat(64) + "/" + hash, hash, "image/png", bytes.length);
        });
        var naming = mock(ProductSkuNamingService.class);
        when(naming.printCompositionCode(eq("org"), eq("art"), anyString()))
                .thenAnswer(call -> new ProductSkuNaming.PatternCode("A01", call.<String>getArgument(2).substring(0,8).toUpperCase(java.util.Locale.ROOT)));
        var listings = mock(ProductListingTemplateService.class);
        when(listings.configuredPrintDescription("org", "template", "SHOPEE")).thenReturn("Saved listing details");
        production = new ProductPrintProductionService(captures, print, templates, archive, captureMapper, imageMapper, skuMapper, json, naming);
        ReflectionTestUtils.setField(production, "listingTemplates", listings);
    }

    private ProductCaptureTemplateService.VariantView style(String id, String label, String code,
            List<ProductCaptureTemplateService.Size> choices, List<ProductPrintListingProfile> profiles) {
        return new ProductCaptureTemplateService.VariantView(id, label, id + "-img", "/" + id, "shirt.png",
                colors, code, choices, profiles);
    }
    private void setTemplate(ProductCaptureTemplateService.VariantView first, ProductCaptureTemplateService.VariantView second) {
        when(templates.requirePrintBase("template", user)).thenReturn(new ProductCaptureTemplateService.View(
                "template", 3, "Shirts", "", List.of(first, second), false));
    }
    private MultipartFile png(int color) throws Exception {
        var bitmap = new BufferedImage(160, 160, BufferedImage.TYPE_INT_RGB);
        bitmap.setRGB(1, 1, color);
        var out = new ByteArrayOutputStream();
        ImageIO.write(bitmap, "PNG", out);
        return new MockMultipartFile("image", "layout.png", "image/png", out.toByteArray());
    }
    private ProductPrintImagePlan plan() {
        var detail = new ProductCaptureService.CaptureDetail(saved.get(), rows, images, List.of(), Map.of(), Map.of());
        return ProductPrintImagePlan.create(detail, Map.of(), null, "", json);
    }

    private ProductCaptureTemplateService.VariantView withBack(ProductCaptureTemplateService.VariantView style) {
        return new ProductCaptureTemplateService.VariantView(style.id(), style.name(), style.imageId(), style.image(),
                style.filename(), style.colors(), style.styleCode(), style.sizes(), style.listingProfiles(), null,
                style.id() + "-back", "/" + style.id() + "/back", "back.png");
    }

    @Test void freezesBothPrintFacesPerStyleAndPinsExactlyTheCoverBytesForListing() throws Exception {
        setTemplate(withBack(tee), withBack(vest));
        var print = (ProductPrintCaptureService)ReflectionTestUtils.getField(production, "print");
        when(print.results("source", user)).thenReturn(List.of(
                new CommerceSampleService.CaptureResult("i1","art","READY","/front","",false),
                new CommerceSampleService.CaptureResult("i2","back-art","READY","/back","",false)));
        var teePrint = new ProductPrintProductionService.SideSelection("tee", "art", "back-art");
        var vestPrint = new ProductPrintProductionService.SideSelection("vest", null, "back-art");
        var settings = new ProductPrintProductionService.Settings("art", "template", 3L, true,
                List.of("vest","tee"), List.of(teePrint, vestPrint));
        var teeBack = png(0x779900);
        var vestBack = png(0x1199CC);
        var result = production.prepare("source", settings, List.of(vestImage, teeImage), List.of(teeBack, vestBack), user);
        assertEquals(60, result.skuCount());
        var sides = ProductPrintProductionService.PrintSideLayout.read(saved.get(), json);
        assertEquals(List.of("tee","vest"), sides.stream().map(ProductPrintProductionService.PrintSideLayout::variantId).toList());
        assertEquals("art", sides.getFirst().frontResultId());
        assertNull(sides.getLast().frontResultId());
        assertEquals("back-art", sides.getFirst().backResultId());
        assertEquals("tee-back", sides.getFirst().backImageId());
        assertEquals("tee-img", sides.getFirst().frontImageId());
        assertTrue(sides.getFirst().frontStorageKey().endsWith(CommerceImageArchive.sha(teeImage.getBytes())));
        assertTrue(sides.getFirst().backStorageKey().endsWith(CommerceImageArchive.sha(teeBack.getBytes())));
        assertTrue(sides.getLast().backStorageKey().endsWith(CommerceImageArchive.sha(vestBack.getBytes())));
        var pairs = ProductPrintProductionService.PrintComposition.read(saved.get(), json);
        assertEquals(pairs.getFirst().storageKey(), sides.getFirst().pairedStorageKey());
        assertEquals(pairs.getLast().storageKey(), sides.getLast().pairedStorageKey());
        assertTrue(images.getFirst().getOriginalUrl().contains(sides.getFirst().pairedStorageKey()));
        assertEquals("tee-back", json.readTree(saved.get().getRawData()).path(ProductPrintProductionService.BLANK_STYLE_IMAGE).asText());
        var identity = saved.get().getRequestFingerprint();
        rows.clear(); images.clear();
        var reordered = new ProductPrintProductionService.Settings("art","template",3L,true,
                List.of("tee","vest"), List.of(vestPrint, teePrint));
        production.prepare("source", reordered, List.of(teeImage, vestImage), List.of(vestBack, teeBack), user);
        assertEquals(identity, saved.get().getRequestFingerprint());
        rows.clear(); images.clear();
        production.prepare("source", reordered, List.of(teeImage, vestImage), List.of(png(0xCC1100), teeBack), user);
        assertNotEquals(identity, saved.get().getRequestFingerprint());
    }

    @Test void mixedFrontOnlyAndBackOnlyStylesUseOnlyTheirOwnFacesForEveryColor() {
        setTemplate(tee, withBack(vest));
        var settings = new ProductPrintProductionService.Settings("art", "template", 3L, true, List.of("vest","tee"),
                List.of(new ProductPrintProductionService.SideSelection("tee", "art", null),
                        new ProductPrintProductionService.SideSelection("vest", null, "art")));
        production.prepare("source", settings, List.of(vestImage, teeImage), List.of(teeImage), user);
        var sides = ProductPrintProductionService.PrintSideLayout.read(saved.get(), json);
        var work = plan().work();
        assertEquals(5, work.pairs().size());
        for (var pair : work.pairs()) {
            var output = work.slots().get(pair.output());
            assertTrue(output.label().startsWith("Tank · "));
            assertEquals(sides.getLast().frontStorageKey(), work.slots().get(pair.front()).sourceKey());
            assertEquals(sides.getLast().backStorageKey(), work.slots().get(pair.back()).sourceKey());
        }
        var fronts = work.slots().stream().filter(slot -> slot.label().startsWith("Classic · ")).toList();
        assertEquals(5, fronts.size());
        assertTrue(fronts.stream().allMatch(slot -> sides.getFirst().frontStorageKey().equals(slot.sourceKey())));
    }

    @Test void explicitFrontOnlyRecoversTheSameDraftAsThePreviousClient() {
        var selection = new ProductPrintProductionService.Settings("art", "template", 3L, true, List.of("vest"));
        production.prepare("source", selection, List.of(vestImage), user);
        String identity = saved.get().getRequestFingerprint();
        rows.clear(); images.clear();
        var explicit = new ProductPrintProductionService.Settings("art", "template", 3L, true, List.of("vest"),
                List.of(new ProductPrintProductionService.SideSelection("vest", "art", null)));
        production.prepare("source", explicit, List.of(vestImage), List.of(), user);
        assertEquals(identity, saved.get().getRequestFingerprint());
        var side = ProductPrintProductionService.PrintSideLayout.read(saved.get(), json).getFirst();
        assertNull(side.pairedStorageKey());
        assertNull(side.backResultId());
        assertNotNull(side.frontStorageKey());
    }

    @Test void checksBothSourceOwnershipAndBackBaseBeforeCreatingAnyProductionRow() {
        var back = new ProductPrintProductionService.SideSelection("tee", null, "art");
        var select = new ProductPrintProductionService.Settings("art","template",3L,true,List.of("tee"),List.of(back));
        assertThrows(BusinessException.class, () -> production.prepare("source", select, List.of(teeImage), List.of(vestImage), user));
        setTemplate(withBack(tee), vest);
        assertThrows(BusinessException.class, () -> production.prepare("source", select, List.of(teeImage), List.of(), user));
        var unowned = new ProductPrintProductionService.Settings("art","template",3L,true,List.of("tee"),
                List.of(new ProductPrintProductionService.SideSelection("tee","art","foreign-result")));
        assertThrows(BusinessException.class, () -> production.prepare("source", unowned, List.of(teeImage), List.of(vestImage), user));
        assertThrows(BusinessException.class, () -> production.prepare("source", selection, List.of(vestImage, teeImage), List.of(vestImage), user));
        assertNull(saved.get());
    }

    @Test void preparesOneProductWithSixtyDistinctOffersAndBindsEachGarmentToItsFiveColors() throws Exception {
        var shortMasterChart = new ProductCaptureTemplateService.VariantView(tee.id(), tee.name(), tee.imageId(),
                tee.image(), tee.filename(), tee.colors(), tee.styleCode(), tee.sizes(), tee.listingProfiles(),
                List.of(sizes.getFirst()));
        setTemplate(shortMasterChart, vest);
        var draft = production.prepare("source", selection, List.of(vestImage, teeImage), user);
        assertEquals(60, draft.skuCount());
        assertEquals(tee.imageId(), json.readTree(saved.get().getRawData()).path(ProductPrintProductionService.BLANK_STYLE_IMAGE).asText());
        assertFalse(saved.get().getRawData().contains("\"styleMasterSizes\""));
        assertEquals(60, draft.printSkus().stream().map(ProductPublishWorkflowService.PrintSkuView::sku).distinct().count());
        assertEquals("Classic · White", draft.printSkus().getFirst().color());
        assertEquals("Tank · Brown", draft.printSkus().getLast().color());
        assertEquals(2, images.size());
        var comps = ProductPrintProductionService.PrintComposition.read(saved.get(), json);
        assertEquals(List.of("tee","vest"), comps.stream().map(comp -> comp.style().id()).toList());
        assertTrue(comps.getFirst().storageKey().endsWith(CommerceImageArchive.sha(teeImage.getBytes())));
        assertTrue(comps.getLast().storageKey().endsWith(CommerceImageArchive.sha(vestImage.getBytes())));
        var plan = plan();
        assertEquals(12, plan.slots().size());
        assertTrue(plan.slots().get(1).original());
        assertEquals(comps.getLast().storageKey(), plan.slots().get(1).referenceKey());
        var variants = new ArrayList<ProductCaptureImage>();
        var optionSuffixes = new HashSet<String>();
        for (int i = 0; i < 10; i++) {
            var slot = plan.slots().get(i + 2);
            var composition = comps.get(i / 5);
            String option = composition.style().name() + " · " + colors.get(i % 5).name();
            assertEquals(option, slot.label());
            assertEquals(composition.storageKey(), slot.sourceKey());
            assertEquals(sizes.stream().map(ProductCaptureTemplateService.Size::name).toList(),
                    slot.variants().stream().map(ProductPrintImagePlan.Variant::size).toList());
            String suffix = slot.variants().getFirst().sku().split("-")[3];
            assertTrue(optionSuffixes.add(suffix));
            for (var row : slot.variants()) {
                assertTrue(row.sku().startsWith(composition.style().styleCode() + "-"));
                assertTrue(row.sku().endsWith(suffix));
                assertEquals(Map.of("Style",option,"Size",row.size()), row.attributes());
            }
            String sourceUrl = images.get(i / 5).getOriginalUrl();
            assertTrue(rows.subList(i * 6, i * 6 + 6).stream().allMatch(row -> sourceUrl.equals(row.getImageUrl())));
            var tile = new ProductCaptureImage("org", draft.id(), "/option/" + i, "VARIANT", option, i,
                    "image/png", json.writeValueAsString(Map.of("printVariants", slot.variants())));
            tile.processed("/generated/" + i);
            variants.add(tile);
        }
        var assigned = new ProductMainImageAssets(null, null, json, null).assignPrintColorImages(rows, variants);
        assertEquals(60, assigned.size());
        for (int i=0; i<60; i++) {
            assertEquals("/generated/" + (i / 6), assigned.get(i).getImageUrl());
            assertEquals(rows.get(i).getSellerSku(), assigned.get(i).getSellerSku());
            assertEquals(0, assigned.get(i).getStock());
        }
        String identity = saved.get().getRequestFingerprint();
        rows.clear(); images.clear();
        var reordered = new ProductPrintProductionService.Settings("art", "template", 3L, true, List.of("tee","vest"));
        var rebuilt = production.prepare("source", reordered, List.of(teeImage, vestImage), user);
        assertEquals(identity, saved.get().getRequestFingerprint());
        assertEquals(draft.printSkus(), rebuilt.printSkus());
        when(captureMapper.selectOne(any())).thenReturn(saved.get());
        assertEquals(rebuilt, production.prepare("source", selection, List.of(vestImage, teeImage), user));
    }

    @Test void freezesActualWorkerInputsForBothCutsAndRejectsMismatchedSourceRows() {
        var draft = production.prepare("source", selection, List.of(vestImage, teeImage), user);
        var plan = plan();
        var comps = ProductPrintProductionService.PrintComposition.read(saved.get(), json);
        var insertions = new ArrayList<Object[]>();
        var db = mock(org.springframework.jdbc.core.JdbcTemplate.class, call -> {
            if (call.getMethod().getName().equals("update")) {
                insertions.add((Object[]) call.getRawArguments()[1]);
                return 1;
            }
            return org.mockito.Answers.RETURNS_DEFAULTS.answer(call);
        });
        var imageMapper = mock(ProductCaptureImageMapper.class);
        when(imageMapper.selectList(any())).thenReturn(images);
        var models = mock(ModelConfigService.class);
        when(models.requireCapturePrintConnection("org")).thenReturn(new ModelConfigService.RuntimeModelConnection("image-model", "", "", "", "", ""));
        var service = new ProductMainImageStyleService(db, imageMapper, mock(CommerceImageArchive.class), null, null,
                models, json, null, Runnable::run);
        var workflow = mock(ProductPublishWorkflow.class);
        when(workflow.getOrganizationId()).thenReturn("org");
        when(workflow.getCaptureId()).thenReturn(draft.id());
        var missingJobs = java.util.Collections.nCopies(plan.slots().size(), null);
        ReflectionTestUtils.invokeMethod(service, "preparePrintPlan", workflow, saved.get(), plan.work(), missingJobs);
        assertEquals(12, insertions.size());
        for (int i = 0; i < insertions.size(); i++) {
            var args = insertions.get(i);
            String key = (i == 1 || i >= 7 ? comps.getLast() : comps.getFirst()).storageKey();
            assertEquals(key, args[5], "garment base of slot " + i);
            assertEquals(key, args[6], "artwork reference of slot " + i);
            assertEquals(i == 1 ? "READY" : "PREPARED", args[11]);
        }
        when(imageMapper.selectList(any())).thenReturn(images.reversed());
        assertThrows(BusinessException.class, () -> ReflectionTestUtils.invokeMethod(service, "preparePrintPlan",
                workflow, saved.get(), plan.work(), missingJobs));
        assertEquals(12, insertions.size());
    }

    @Test void rejectsAmbiguousCombinedLabelsAndKeepsSavedStyleCodesOnPublication() {
        var customColor = new ProductCaptureTemplateService.Color("ambiguous", "Slim · Red", "#FF0000", "R2");
        var first = new ProductCaptureTemplateService.VariantView(tee.id(), tee.name(), tee.imageId(), tee.image(),
                tee.filename(), List.of(customColor), tee.styleCode(), sizes, List.of(offer));
        setTemplate(first, style("vest", "Classic · Slim", "A13", sizes, List.of()));
        assertThrows(BusinessException.class, () -> production.prepare("source", selection, List.of(vestImage, teeImage), user));
        setTemplate(tee, vest);
        production.prepare("source", selection, List.of(vestImage, teeImage), user);
        var naming = new ProductPublicationSkuNaming(null, json);
        assertSame(rows, naming.apply(saved.get(), rows, Map.of()));
        assertThrows(BusinessException.class, () -> naming.apply(saved.get(), rows, Map.of("merchantStyleCode","B22")));
    }

    @Test void fixedAttributesRequireTemplateListingDataEvenForAnOlderClient() {
        when(templates.requirePrintBase("template", user)).thenReturn(new ProductCaptureTemplateService.View("template",
                3, "Shirts", "", List.of(vest), false, Map.of("neckline","Round")));
        var settings = new ProductPrintProductionService.Settings("art", "template", 3L, false);
        var problem = assertThrows(BusinessException.class, () -> production.prepare("source", settings, List.of(vestImage), user));
        assertEquals("请在采集模板填写上架资料", problem.getMessage());
        verify(captureMapper, never()).insert(any(ProductCapture.class));
    }

    @Test void sharesTopLevelOfferWhenOnlySecondGarmentIsSelected() {
        var settings = new ProductPrintProductionService.Settings("art", "template", 3L, true, List.of("vest"));
        var draft = production.prepare("source", settings, List.of(vestImage), user);
        assertEquals(30, draft.skuCount());
        assertEquals("Shared product", draft.title());
        assertEquals("Saved listing details", saved.get().getDescription());
        assertTrue(rows.stream().allMatch(row -> row.getSellerSku().startsWith("A13-") && row.getPrice().equals(offer.price())));
        assertFalse(rows.getFirst().getAttributesJson().contains("Style"));
        assertEquals("White", draft.printSkus().getFirst().color());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false", "true,false", "true,true"})
    void freezesShopWarehouseAndSharedPlatformOfferWithExactlyTheSelectedGarments(boolean both, boolean backPrint) throws Exception {
        var tiktok = new ProductPrintListingProfile("TIKTOK_SHOP", "PH", "TikTok product", new BigDecimal("199"),
                12, "456", "", "", List.of());
        var shared = Map.of("material", "混纺", "sleeveType","Set-in", "neckline", "Crew neck");
        var firstStyle = style("tee", "Classic", "A12", sizes, List.of(offer, tiktok));
        var settings = both ? selection : new ProductPrintProductionService.Settings("art", "template", 3L, true, List.of("vest"));
        List<MultipartFile> backImages = List.of();
        var selectedStyles = List.of(firstStyle, vest);
        if (backPrint) {
            selectedStyles = List.of(withBack(firstStyle), withBack(vest));
            var print = (ProductPrintCaptureService) ReflectionTestUtils.getField(production, "print");
            when(print.results("source", user)).thenReturn(List.of(
                    new CommerceSampleService.CaptureResult("i1", "art", "READY", "/front", "", false),
                    new CommerceSampleService.CaptureResult("i2", "back-art", "READY", "/back", "", false)));
            settings = new ProductPrintProductionService.Settings("art", "template", 3L, true, List.of("vest", "tee"),
                    List.of(new ProductPrintProductionService.SideSelection("tee", "art", "back-art"),
                            new ProductPrintProductionService.SideSelection("vest", null, "back-art")));
            backImages = List.of(png(0x779900), png(0x1199CC));
        }
        when(templates.requirePrintBase("template", user)).thenReturn(new ProductCaptureTemplateService.View(
                "template", 3, "Shirts", "", selectedStyles, false, shared));
        var draft = production.prepare("source", settings, both ? List.of(vestImage, teeImage) : List.of(vestImage), backImages, user);
        for (var profile : ProductPrintListingProfile.profiles(saved.get(),json)) {
            assertEquals(shared, profile.fixedAttributes());
            assertEquals("混纺", profile.material());
        }
        var captures = mock(ProductCaptureService.class);
        when(captures.get(draft.id(), user)).thenReturn(new ProductCaptureService.CaptureDetail(
                saved.get(), rows, images, List.of(), Map.of(), Map.of()));
        var workflowMapper = mock(ProductPublishWorkflowMapper.class);
        var shops = mock(ShopMapper.class);
        var shop = mock(Shop.class);
        when(shop.getRegion()).thenReturn("PH");
        when(shop.getStatus()).thenReturn("ACTIVE");
        when(shops.selectOne(any())).thenReturn(shop);
        var config = mock(ShopIntegrationSettings.class);
        when(config.publishingProvider()).thenReturn("OFFICIAL");
        when(config.effectiveLivePublishing()).thenReturn(true);
        var workflows = new ProductPublishWorkflowService(workflowMapper, captureMapper, mock(ProductImageProcessingJobMapper.class),
                mock(ProductPublishAuditMapper.class), shops, captures, config, json);
        var masters = mock(CommerceSampleService.class);
        when(masters.captureArtworkKey("org", "source", "art")).thenReturn("master-front");
        when(masters.captureArtworkKey("org", "source", "back-art")).thenReturn("master-back");
        ReflectionTestUtils.setField(workflows, "printSamples", masters);
        var listings = mock(ProductListingTemplateService.class);
        when(listings.snapshot("org", "TIKTOK", saved.get())).thenReturn(Map.of("captureTemplateId", "template", "description", "Shared details"));
        ReflectionTestUtils.setField(workflows, "listingTemplates", listings);
        ReflectionTestUtils.setField(workflows, "mainImageTemplates", mock(ProductMainImageTemplateService.class));
        ReflectionTestUtils.setField(workflows, "captureSkus", mock(ProductCaptureSkuMapper.class));
        var warehouses = mock(ProductListingWarehouseService.class);
        when(warehouses.config("org", "tk-shop", CommerceModule.CAPTURE, "template"))
                .thenReturn(new ProductListingWarehouseService.Config("warehouse-shop-template", 2));
        ReflectionTestUtils.setField(workflows, "listingWarehouses", warehouses);
        when(captureMapper.selectOne(any())).thenReturn(saved.get());
        var request = Map.<String, Object>of("confirmed",true,"destinationPlatform","TIKTOK","shopId","tk-shop",
                "printDirectListing",true,"merchantStyleCode","B22","warehouseId","wrong-client-id",
                "printListingProfile",Map.of("fixedAttributes", Map.of("material","fake")));
        var result = workflows.create(draft.id(), request, "multi-workflow-123", user);
        var inserted = ArgumentCaptor.forClass(ProductPublishWorkflow.class);
        verify(workflowMapper).insert(inserted.capture());
        var frozen = workflows.request(inserted.getValue());
        if (backPrint) {
            var colorPairs = ProductPrintImagePlan.read(frozen, json).slots().stream()
                    .filter(slot -> ProductPrintImagePlan.PAIRED_COLOR.equals(slot.size())).toList();
            assertEquals(10, colorPairs.size());
            assertTrue(colorPairs.stream().allMatch(slot -> "master-back".equals(slot.artwork().backKey())));
            assertEquals(5, colorPairs.stream().filter(slot -> "master-front".equals(slot.artwork().frontKey())).count());
            assertEquals(5, colorPairs.stream().filter(slot -> slot.artwork().frontKey() == null).count());
            verify(masters).captureArtworkKey("org", "source", "art");
            verify(masters).captureArtworkKey("org", "source", "back-art");
        }
        assertEquals(draft.printSkus(), result.workflow().printSkus());
        assertEquals("warehouse-shop-template", frozen.get("warehouseId"));
        assertFalse(frozen.containsKey("categoryId"));
        assertTrue(ProductPrintListingProfile.hasFixedAttributes(frozen));
        assertEquals(shared,ProductPrintListingProfile.fixedAttributes(frozen));
        assertEquals("混纺",ProductPrintListingProfile.material(frozen));
        assertFalse(frozen.containsKey("merchantStyleCode"));
        assertEquals("Shared details", ProductListingTemplateService.snapshotFrom(frozen).get("description"));
        var stock = (Map<?,?>) frozen.get("skuStocks");
        assertEquals(both ? 60 : 30, stock.size());
        assertEquals(java.util.Set.of(12), new HashSet<>(stock.values()));
        var outgoing = ProductPrintListingProfile.applyOffer(rows, frozen, json);
        assertTrue(outgoing.stream().allMatch(row -> row.getStock() == 12 && row.getPrice().compareTo(tiktok.price()) == 0));
        when(workflowMapper.findByIdempotency("org", "multi-workflow-123")).thenReturn(inserted.getValue());
        assertFalse(workflows.create(draft.id(), request, "multi-workflow-123", user).created());
        verifyNoMoreInteractions(masters);
        verify(warehouses, times(1)).config("org", "tk-shop", CommerceModule.CAPTURE, "template");
    }

    @Test void identicalCompositionsKeepEachGarmentColorTailDistinct() {
        var draft = production.prepare("source", selection, List.of(teeImage, teeImage), user);
        assertEquals(10, draft.printSkus().stream().map(row -> row.sku().split("-")[3]).distinct().count());
        assertNotEquals(images.getFirst().getOriginalUrl(), images.getLast().getOriginalUrl());
    }

    @Test void mixedOneSizeAndSizedGarmentsDoNotLoseOrInventAnExtraVariant() {
        setTemplate(tee, style("vest", "Tank", "A13", List.of(), List.of()));
        var draft = production.prepare("source", selection, List.of(vestImage, teeImage), user);
        assertEquals(35, draft.skuCount());
        assertTrue(draft.printSkus().subList(30,35).stream().allMatch(row -> row.size().equals("One Size") && row.sku().contains("-NOSIZE-")));
    }

    @Test void rejectsMissingDuplicateOrObsoleteGarmentSelectionsWithoutCreatingADraft() {
        for (List<String> ids : List.of(List.of("tee", "tee"), List.of("tee", "old"), List.of("tee"))) {
            var settings = new ProductPrintProductionService.Settings("art", "template", 3L, true, ids);
            assertThrows(BusinessException.class, () -> production.prepare("source", settings, List.of(teeImage, vestImage), user));
        }
        assertThrows(BusinessException.class, () -> production.prepare("source",
                new ProductPrintProductionService.Settings("art", "template", 3L, true), List.of(teeImage), user));
        verify(captureMapper, never()).insert(any(ProductCapture.class));
    }

    @Test void checksTargetPlatformOptionLengthWithoutTruncatingConfirmedLabels() {
        setTemplate(tee, style("vest", "Classic Relaxed Tank", "A13", sizes, List.of()));
        production.prepare("source", selection, List.of(vestImage, teeImage), user);
        assertThrows(BusinessException.class,
                () -> ProductPrintProductionService.PrintComposition.validateOptionLength(saved.get(), json, "SHOPEE"));
        assertDoesNotThrow(() -> ProductPrintProductionService.PrintComposition.validateOptionLength(saved.get(), json, "TIKTOK_SHOP"));
    }

}
