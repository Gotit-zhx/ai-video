package com.yingdao.aicommerce.product.application.provider;

import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import com.yingdao.aicommerce.product.domain.ProductCaptureSku;
import com.yingdao.aicommerce.product.mapper.ProductCaptureImageMapper;
import com.yingdao.aicommerce.product.mapper.ProductCaptureSkuMapper;
import com.yingdao.aicommerce.shop.application.MarketplaceAccess;
import com.yingdao.aicommerce.shop.application.ShopAuthorizationService;
import com.yingdao.aicommerce.shop.domain.MarketplacePlatform;
import com.yingdao.aicommerce.shop.domain.Shop;
import com.yingdao.aicommerce.shop.infrastructure.MarketplaceApiException;
import com.yingdao.aicommerce.shop.infrastructure.MarketplaceImageDownloader;
import com.yingdao.aicommerce.shop.infrastructure.TikTokShopOfficialClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TikTokShopOfficialPublishingProviderTest {

    @Test
    void localSeaShopChecksTheExactProductPayloadBeforeCreateAndConfirmsByGetProduct() {
        verifyConfirmedDraftFlow("LOCAL", null);
    }

    @Test
    void selectedStyleReplacesOnlyTheMainGalleryAndIsRecheckedBeforeCreate() {
        verifyConfirmedDraftFlow("LOCAL", null, true);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,6", "true,6", "false,30", "false,60", "false,72"})
    void oneV2ProductSendsAndReadsBackAllSkusOnFirstListing(boolean useAiTitle, int skuCount) {
        verifyPrintListing(useAiTitle, skuCount, false);
    }

    @Test void confirmedSiblingLeafAndFixedAttributesReachListingCheckCreateAndReadback() {
        verifyPrintListing(true, 60, true);
    }

    private void verifyPrintListing(boolean useAiTitle, int skuCount, boolean usePeer) {
        var authorization = mock(ShopAuthorizationService.class);
        var client = mock(TikTokShopOfficialClient.class);
        var skuMapper = mock(ProductCaptureSkuMapper.class);
        var imageMapper = mock(ProductCaptureImageMapper.class);
        var downloader = mock(MarketplaceImageDownloader.class);
        var provider = provider(authorization, client, skuMapper, imageMapper, downloader);
        var seed = skuCount == 72 ? capture("print-production-multistyle") : capture();
        var capture = useAiTitle ? seed.forListing("", seed.getDescription(), seed.getCurrency(), seed.getPriceMin(), seed.getBrandName()) : seed;
        var titles = mock(com.yingdao.aicommerce.product.application.ProductListingTitleService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(provider, "listingTitles", titles);
        var matrix = skuCount == 72 ? PrintSkuMatrix.philippinePrint(capture) : PrintSkuMatrix.create(capture, skuCount);
        var assets = matrix.imageAssets(capture);
        org.springframework.test.util.ReflectionTestUtils.setField(provider, "mainImageAssets", assets);
        var connection = connection("LOCAL", "PH");
        when(authorization.connectionForPublishing("org-1", "shop-local", MarketplacePlatform.TIKTOK_SHOP))
                .thenReturn(connection);
        when(skuMapper.selectList(any())).thenReturn(matrix.skus());
        when(imageMapper.selectList(any())).thenReturn(matrix.gallery());
        if (useAiTitle) when(titles.generatePrintTitle(eq(capture), any(), eq("TIKTOK_SHOP")))
                .thenReturn("Women Printed Short Sleeve Crew Neck Tee");
        when(downloader.downloadProductImage(anyString(), any(ProductCaptureImage.class))).thenReturn(
                new MarketplaceImageDownloader.ImageBinary(new byte[]{1, 2, 3}, "image/png", ".png"));
        when(client.apiVersion()).thenReturn("202309");
        var neckDefinition = Map.of("id", "neck-id", "type", "PRODUCT_PROPERTY", "name", "Neckline",
                "values", List.of(Map.of("id", "crew-id", "name", "Crew Neck")));
        when(client.apiGet(eq("/product/202309/categories/601302/attributes"), eq("access-token"),
                eq("shop-cipher"), anyMap())).thenReturn(Map.of("data", Map.of(
                        "attributes", skuCount == 60 ? List.of(neckDefinition) : List.of())));
        var uploadCount = new java.util.concurrent.atomic.AtomicInteger();
        when(client.apiMultipart(anyString(), eq(connection), any(), anyString(), anyString(), any(byte[].class), any()))
                .thenAnswer(call -> uploadResponse("image-" + uploadCount.incrementAndGet()));
        when(client.apiPost(eq("/product/202309/products/listing_check"), eq(connection), any(), any()))
                .thenReturn(Map.of("data", Map.of("check_result", "PASS")));
        var json = new ObjectMapper();
        var remote = new java.util.concurrent.atomic.AtomicReference<List<Map<String, Object>>>();
        when(client.apiPost(eq("/product/202309/products"), eq(connection), any(), any())).thenAnswer(call -> {
            Map<String, Object> submitted = call.getArgument(3);
            var values = json.convertValue(submitted.get("skus"), new tools.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});
            for (int index = 0; index < values.size(); index++) values.get(index).put("id", "remote-" + index);
            remote.set(values);
            return Map.of("data", Map.of("product_id", "product-1", "skus", values));
        });
        when(client.apiGet("/product/202309/products/product-1", "access-token", "shop-cipher", Map.of())).thenAnswer(call ->
                Map.of("data", Map.of("id", "product-1", "status", "ACTIVATE", "skus", remote.get())));
        var request = publishRequest();
        request.put("printDirectListing", true);
        if (skuCount == 72) {
            var measurements = com.yingdao.aicommerce.product.application.ProductPrintProductionService.sizeMeasurements(capture, json);
            request.put("listingTemplateSnapshot", Map.of("description", "Stretch fabric.\n\nSize measurements\n" + String.join("\n", measurements)));
        }
        request.put("skuStocks", matrix.stocks(12));
        request.put("printListingProfile", new com.yingdao.aicommerce.product.application.ProductPrintListingProfile(
                "TIKTOK_SHOP", "PH", capture.getTitle(), new BigDecimal("259.00"), 12, "601302", "", "", List.of()));
        if (useAiTitle) {
            request.remove("categoryId");
            when(client.apiPost(eq("/product/202309/categories/recommend"), eq(connection), eq(Map.of()), anyMap()))
                    .thenReturn(Map.of("data", Map.of("leaf_category_id", "601302")));
            when(client.apiGet("/product/202309/categories", "access-token", "shop-cipher",
                    Map.of("locale", "en-US", "category_version", "v2"))).thenReturn(Map.of("data", Map.of("categories",
                    List.of(Map.of("id", "600063", "local_name", "Chopsticks", "is_leaf", true, "parent_id", "0",
                                    "permission_statuses", List.of("AVAILABLE")),
                            Map.of("id", "601302", "local_name", "Women's T-shirts", "is_leaf", true,
                                    "parent_id", "0", "permission_statuses", List.of("AVAILABLE"))))));
        }
        if (skuCount == 60) {
            var profile = json.convertValue(request.get("printListingProfile"),
                    new tools.jackson.core.type.TypeReference<Map<String,Object>>() {});
            profile.put("fixedAttributes", Map.of("neckline", "Crew Neck"));
            request.put("printListingProfile", profile);
        }
        if (usePeer) {
            var history = mock(TikTokPrintCategoryEvidence.class);
            org.springframework.test.util.ReflectionTestUtils.setField(provider, "printCategoryEvidence", history);
            when(client.apiPost(eq("/product/202309/categories/recommend"), eq(connection), eq(Map.of()), anyMap()))
                    .thenReturn(Map.of("data", Map.of("leaf_category_id", "600063")));
            when(client.apiGet(eq("/product/202309/categories/600063/attributes"), anyString(), anyString(), anyMap()))
                    .thenReturn(Map.of("data", Map.of("attributes", List.of())));
            when(history.find(capture, connection, "shop-local", "v2", request))
                    .thenReturn(new TikTokPrintCategoryEvidence.Peer("601302", "99"));
            when(client.apiGet("/product/202309/products/99", "access-token", "shop-cipher", Map.of()))
                    .thenReturn(Map.of("data", Map.of("id", "99", "category_chains",
                            List.of(Map.of("id", "601302", "is_leaf", true)))));
        }
        var boundary = mock(ProductPublishingProvider.ExternalCreateBoundary.class);

        var result = provider.publish(capture, "TIKTOK_SHOP", "shop-local", request, boundary);
        if (useAiTitle) {
            verify(client).apiPost(eq("/product/202309/categories/recommend"), eq(connection), eq(Map.of()),
                    org.mockito.ArgumentMatchers.argThat(body -> "Women Printed Short Sleeve Crew Neck Tee".equals(body.get("product_title"))
                            && "v2".equals(body.get("category_version"))));
            assertThat(result.providerResponse()).containsEntry("categorySource",
                    usePeer ? "TIKTOK_VERIFIED_PRINT_PEER" : "TIKTOK_RECOMMEND_CATEGORY");
            if (usePeer) assertThat(result.providerResponse()).containsEntry("categoryEvidenceProductId", "99")
                    .containsEntry("recommendedCategoryId", "600063");
        } else {
            verify(client, org.mockito.Mockito.never()).apiPost(eq("/product/202309/categories/recommend"), any(), anyMap(), anyMap());
        }

        @SuppressWarnings("unchecked") ArgumentCaptor<Map<String, Object>> created = ArgumentCaptor.forClass(Map.class);
        verify(client, times(1)).apiPost(eq("/product/202309/products"), eq(connection), eq(Map.of()), created.capture());
        @SuppressWarnings("unchecked") ArgumentCaptor<Map<String, Object>> check = ArgumentCaptor.forClass(Map.class);
        verify(client).apiPost(eq("/product/202309/products/listing_check"), eq(connection), eq(Map.of()), check.capture());
        assertThat(check.getValue().get("skus")).isEqualTo(created.getValue().get("skus"));
        assertThat(check.getValue().get("category_id")).isEqualTo(created.getValue().get("category_id"));
        assertThat(check.getValue().get("product_attributes")).isEqualTo(created.getValue().get("product_attributes"));
        verify(boundary, times(1)).enter();
        assertThat(created.getValue()).containsEntry("category_id", "601302").containsEntry("save_mode", "LISTING").containsEntry("title",
                useAiTitle ? "Women Printed Short Sleeve Crew Neck Tee" : capture.getTitle());
        if (skuCount == 60) {
            assertThat(created.getValue()).containsEntry("product_attributes",
                    List.of(Map.of("id", "neck-id", "values", List.of(Map.of("id", "crew-id")))));
        }
        if (!useAiTitle) verifyNoInteractions(titles);
        if (skuCount == 72) {
            String html = (String) created.getValue().get("description");
            assertThat(html).contains("Stretch fabric.", "Stretch Tee · Small  Chest 66 cm / Length 48 cm / Shoulder 28 cm / Sleeve 28 cm",
                    "Crew Neck Tee · Extra Extra Extra Large  Chest 76 cm / Length 58 cm / Shoulder 33 cm / Sleeve 33 cm")
                    .doesNotContain("弹力短袖", "圆领t恤");
            assertThat(html.split(" cm / Length ", -1)).hasSize(13);
        }
        assertThat(remote.get().stream().map(sku -> sku.get("seller_sku")).toList())
                .containsExactlyElementsOf(matrix.sellerSkus());
        var photosByOption = new java.util.LinkedHashMap<String, Object>();
        for (var sku : remote.get()) {
            var sales = json.convertValue(sku.get("sales_attributes"), new tools.jackson.core.type.TypeReference<List<Map<String,Object>>>() {});
            assertThat(sales.stream().map(a -> a.get("name")).toList())
                    .containsExactly(skuCount >= 60 ? "Style" : "Color", "Size");
            var option = String.valueOf(sales.getFirst().get("value_name"));
            if (skuCount == 72) {
                String[] parts = sku.get("seller_sku").toString().split("-");
                String garment = Map.of("A10", "Stretch Tee", "A55", "Crew Neck Tee").get(parts[0]);
                String color = Map.of("APR","Apricot","BK","Black","GY","Gray","PK","Pink","RD","Red","WH","White").get(parts[1]);
                assertThat(option).isEqualTo(garment + " - " + color);
                assertThat(sales.get(1)).containsEntry("value_name", parts[2]);
            }
            Object photo = sales.getFirst().get("sku_img");
            assertThat(photo).isNotNull();
            assertThat(photosByOption.computeIfAbsent(option, ignored -> photo)).isEqualTo(photo);
            var price = (Map<?, ?>) sku.get("price");
            assertThat((String) price.get("amount")).isEqualTo("259.00");
            assertThat(price.get("currency")).isEqualTo("PHP");
            assertThat(sku.get("inventory")).isEqualTo(List.of(Map.of("warehouse_id", "warehouse-1", "quantity", 12)));
        }
        assertThat(new java.util.HashSet<>(photosByOption.values())).hasSize(skuCount / matrix.sizesPerColor());
        assertThat(result.providerResponse()).containsEntry("skuCount", skuCount).containsEntry("attributeImageCount", (long) skuCount / matrix.sizesPerColor())
                .containsEntry("verification", "CONFIRMED_BY_GET_PRODUCT");
        assertThat(((Map<?, ?>) result.providerResponse().get("remoteSkuIds")).size()).isEqualTo(skuCount);
    }

    @Test
    void selectedSizeChartReachesInjectedBuilderAndBothOfficialProductRequests() {
        verifyConfirmedDraftFlow("LOCAL", null, false, false, true);
    }
    @Test void explicitMerchantStyleReachesListingCheckCreateAndReadback() {
        verifyConfirmedDraftFlow("LOCAL", null, false, false, false, true);
    }
    @Test
    void missingWarehouseAutomaticallyReadsDestinationWarehouseAndPreservesDraftCreateBoundary() {
        verifyConfirmedDraftFlow("LOCAL", null, false, true);
        verifyConfirmedDraftFlow("CROSS_BORDER", List.of("LOCAL_REPLICATION"), false, true);
    }

    @Test
    void verifiedCrossBorderReplicationKeepsTheSameDraftCreateAndReadbackFlow() {
        for (Object methods : List.of("LOCAL_REPLICATION", List.of("LOCAL_REPLICATION"))) {
            verifyConfirmedDraftFlow("CROSS_BORDER", methods);
        }
    }

    private void verifyConfirmedDraftFlow(String sellerType, Object listingMethods) {
        verifyConfirmedDraftFlow(sellerType, listingMethods, false);
    }

    private void verifyConfirmedDraftFlow(String sellerType, Object listingMethods, boolean styled) {
        verifyConfirmedDraftFlow(sellerType, listingMethods, styled, false);
    }
    private void verifyConfirmedDraftFlow(String sellerType, Object listingMethods, boolean styled, boolean automaticWarehouse) {
        verifyConfirmedDraftFlow(sellerType, listingMethods, styled, automaticWarehouse, false);
    }
    private void verifyConfirmedDraftFlow(String sellerType, Object listingMethods, boolean styled,
                                         boolean automaticWarehouse, boolean selectedChart) {
        verifyConfirmedDraftFlow(sellerType, listingMethods, styled, automaticWarehouse, selectedChart, false);
    }
    private void verifyConfirmedDraftFlow(String sellerType, Object listingMethods, boolean styled,
                                         boolean automaticWarehouse, boolean selectedChart, boolean customSku) {
        String redCode=customSku?"RD-A01-S-1234ABCD":"RED-S",blueCode=customSku?"BL-A01-M-1234ABCD":"BLUE-M";
        ShopAuthorizationService authorizationService = mock(ShopAuthorizationService.class);
        TikTokShopOfficialClient client = mock(TikTokShopOfficialClient.class);
        ProductCaptureSkuMapper skuMapper = mock(ProductCaptureSkuMapper.class);
        ProductCaptureImageMapper imageMapper = mock(ProductCaptureImageMapper.class);
        MarketplaceImageDownloader downloader = mock(MarketplaceImageDownloader.class);
        var chartBuilder = selectedChart ? mock(TikTokProductSizeChart.class) : null;
        TikTokShopOfficialPublishingProvider provider;
        if (selectedChart) {
            var videos = mock(TikTokProductVideoUploader.class);
            when(videos.upload(any(), any(), any())).thenReturn(TikTokProductVideoUploader.UploadedVideo.none());
            provider = new TikTokShopOfficialPublishingProvider(authorizationService, client, skuMapper,
                    imageMapper, downloader, new ObjectMapper(), videos,
                    new TikTokProductDescription(client, downloader), chartBuilder);
            when(chartBuilder.prepare(any(), any(), any(), any(), any())).thenReturn(
                    new TikTokProductSizeChart.PreparedSizeChart(
                            Map.of("image", Map.of("uri", "selected-chart-uri")), null, "SELECTED_IMAGE"));
        } else {
            provider = provider(authorizationService, client, skuMapper, imageMapper, downloader);
        }
        MarketplaceAccess.Connection connection = connection(sellerType, "PH");
        ProductCapture capture = capture();
        List<ProductCaptureSku> skus = List.of(
                sku("red-s", "RED-S", "Red / S", "19.90", "https://source.example/red.jpg",
                        "{\"Color\":\"Red\",\"Size\":\"S\"}", 0),
                sku("blue-m", "BLUE-M", "Blue / M", "21.90", "https://source.example/blue.jpg",
                        "{\"Color\":\"Blue\",\"Size\":\"M\"}", 1));
        if (customSku) {
            var naming=mock(com.yingdao.aicommerce.product.application.ProductPublicationSkuNaming.class);
            org.springframework.test.util.ReflectionTestUtils.setField(provider,"publicationSkuNaming",naming);
            when(naming.apply(eq(capture),eq(skus),anyMap())).thenReturn(List.of(
                    skus.get(0).forPublication(redCode),skus.get(1).forPublication(blueCode)));
        }
        ProductCaptureImage red = image(capture.getId(), "https://source.example/red.jpg", "MAIN", 0,
                "/api/v1/product-watermark/assets/red-processed");
        ProductCaptureImage blue = image(capture.getId(), "https://source.example/blue.jpg", "VARIANT", 1,
                "https://processed.example/blue.jpg");
        var styles = mock(com.yingdao.aicommerce.product.application.ProductMainImageAssets.class);
        var styleImage = image(capture.getId(), "https://style.example/original.png", "MAIN", 0,
                "https://main-image-style.invalid/style-job");
        if (styled) {
            org.springframework.test.util.ReflectionTestUtils.setField(provider,"mainImageAssets",styles);
            when(styles.gallery(eq(capture),anyMap())).thenReturn(List.of(styleImage));
        }
        ProductPublishingProvider.ExternalCreateBoundary createBoundary =
                mock(ProductPublishingProvider.ExternalCreateBoundary.class);

        when(authorizationService.connectionForPublishing(
                capture.getOrganizationId(), "shop-local", MarketplacePlatform.TIKTOK_SHOP))
                .thenReturn(connection);
        when(skuMapper.selectList(any())).thenReturn(skus);
        when(imageMapper.selectList(any())).thenReturn(List.of(red, blue));
        when(downloader.downloadProductImage(anyString(), any(ProductCaptureImage.class))).thenReturn(
                new MarketplaceImageDownloader.ImageBinary(new byte[]{1, 2, 3}, "image/jpeg", ".jpg"));
        when(client.apiVersion()).thenReturn("202309");
        when(client.apiGet("/product/202507/global_listing_rules", "access-token", "shop-cipher", Map.of()))
                .thenReturn(Map.of("data", listingMethods == null ? Map.of() : Map.of("listing_methods", listingMethods,
                                "inventory_rules", List.of(Map.of("local_warehouse_id", "warehouse-1", "allocation_mode", "MANUAL"))),
                        "request_id", "rules-request"));
        when(client.apiGet("/product/202309/categories", "access-token", "shop-cipher",
                Map.of("locale", "en-US", "category_version", "v2"))).thenReturn(Map.of("data", Map.of(
                        "categories", List.of(Map.of("id", "601302", "is_leaf", true, "parent_id", "0",
                                "permission_statuses", List.of("AVAILABLE"))))));
        when(client.apiGet(eq("/product/202309/categories/601302/attributes"), eq("access-token"),
                eq("shop-cipher"), eq(Map.of("locale", "en-US", "category_version", "v2"))))
                .thenReturn(Map.of("data", Map.of("attributes", List.of())));
        when(client.apiMultipart(anyString(), eq(connection), any(), anyString(), anyString(),
                any(byte[].class), any())).thenReturn(
                        uploadResponse("main-uri"),
                        uploadResponse("attribute-red-uri"),
                        uploadResponse("attribute-blue-uri"));
        when(client.apiPost(eq("/product/202309/products/listing_check"), eq(connection),
                any(), any())).thenReturn(Map.of(
                        "data", Map.of("check_result", "PASS", "fail_reasons", List.of()),
                        "request_id", "listing-check-request"));
        when(client.apiPost(eq("/product/202309/products"), eq(connection), any(), any()))
                .thenReturn(Map.of(
                        "data", Map.of(
                                "product_id", "product-1",
                                "skus", List.of(
                                        Map.of("id", "remote-red", "seller_sku", redCode),
                                        Map.of("id", "remote-blue", "seller_sku", blueCode))),
                        "request_id", "create-request"));
        when(client.apiGet(eq("/product/202309/products/product-1"), eq("access-token"),
                eq("shop-cipher"), eq(Map.of("return_draft_version", true))))
                .thenReturn(Map.of(
                        "data", Map.of(
                                "id", "product-1",
                                "status", "DRAFT",
                                "skus", List.of(
                                        remoteSku("remote-blue", blueCode, "Blue", "M",
                                                "attribute-blue-uri"),
                                        remoteSku("remote-red", redCode, "Red", "S",
                                                "attribute-red-uri"))),
                        "request_id", "readback-request"));

        var request = new LinkedHashMap<>(publishRequest());
        if(customSku)request.put("merchantStyleCode","A01");
        if (selectedChart) request.put("sizeChartImageKey", "a".repeat(64) + "/" + "b".repeat(64));
        if (automaticWarehouse) {
            request.remove("warehouseId");
            when(client.apiGet("/logistics/202309/warehouses", "access-token", "shop-cipher", Map.of()))
                    .thenReturn(Map.of("data",Map.of("warehouses",List.of(
                            Map.of("id","return","type","RETURN_WAREHOUSE","effect_status","ENABLED","is_default",true),
                            Map.of("id","warehouse-1","type","SALES_WAREHOUSE","effect_status","ENABLED","sub_type","CB_OVERSEA_WAREHOUSE","is_default",false)))));
        }
        if (styled) request.put("mainImageStyleTemplateId","12345678-1234-1234-1234-123456789012");
        ProductPublishingProvider.PublishResult result = provider.publish(
                capture, "TIKTOK_SHOP", "shop-local", request, createBoundary);

        @SuppressWarnings("rawtypes")
        ArgumentCaptor<Map> listingPayload = ArgumentCaptor.forClass(Map.class);
        @SuppressWarnings("rawtypes")
        ArgumentCaptor<Map> createPayload = ArgumentCaptor.forClass(Map.class);
        InOrder ordered = inOrder(client, styles, createBoundary);
        if ("CROSS_BORDER".equals(sellerType)) {
            ordered.verify(client).apiGet("/product/202507/global_listing_rules", "access-token", "shop-cipher", Map.of());
            assertThat(result.providerResponse()).containsEntry("listingMethod", "LOCAL_REPLICATION")
                    .containsEntry("listingRulesRequestId", "rules-request")
                    .containsEntry("inventoryAllocationMode", "MANUAL")
                    .containsEntry("inventoryWarehouseId", "warehouse-1")
                    .containsEntry("inventoryRules", List.of(Map.of("local_warehouse_id", "warehouse-1", "allocation_mode", "MANUAL")));
        } else {
            verify(client, org.mockito.Mockito.never()).apiGet(eq("/product/202507/global_listing_rules"), anyString(), anyString(), any());
            verify(client, org.mockito.Mockito.never()).apiGet(eq("/product/202309/categories"), anyString(), anyString(), any());
            assertThat(result.providerResponse()).containsEntry("listingMethod", "LOCAL");
        }
        ordered.verify(client).apiPost(eq("/product/202309/products/listing_check"), eq(connection),
                eq(Map.of()), listingPayload.capture());
        if (styled) ordered.verify(styles).verifyCurrentGallery(eq(capture),anyMap(),eq(List.of(styleImage)));
        ordered.verify(createBoundary).enter();
        ordered.verify(client).apiPost(eq("/product/202309/products"), eq(connection),
                eq(Map.of()), createPayload.capture());
        ordered.verify(client).apiGet(eq("/product/202309/products/product-1"), eq("access-token"),
                eq("shop-cipher"), eq(Map.of("return_draft_version", true)));
        verify(client, times(1)).apiPost(eq("/product/202309/products"), eq(connection), any(), any());
        verify(createBoundary, times(1)).enter();

        Map<String, Object> expectedListingPayload = new LinkedHashMap<>(createPayload.getValue());
        expectedListingPayload.keySet().removeAll(
                List.of("save_mode", "category_version", "is_not_for_sale", "idempotency_key"));
        assertThat(listingPayload.getValue()).isEqualTo(expectedListingPayload);
        assertThat(createPayload.getValue())
                .containsEntry("save_mode", "AS_DRAFT")
                .containsEntry("category_version", "v2")
                .containsEntry("idempotency_key", "publish-key");
        if (selectedChart) {
            verify(chartBuilder).prepare(eq(capture), eq(List.of(red, blue)), eq(connection), any(), eq(request));
            assertThat(createPayload.getValue()).containsEntry("size_chart",
                    Map.of("image", Map.of("uri", "selected-chart-uri")));
            assertThat(result.providerResponse()).containsEntry("sizeChartSourceType", "SELECTED_IMAGE");
        }
        verify(downloader, org.mockito.Mockito.times(styled ? 1 : 2)).downloadProductImage(eq(red.getProcessedUrl()), eq(red));
        if (styled) verify(downloader).downloadProductImage(eq(styleImage.getProcessedUrl()),eq(styleImage));
        verify(downloader).downloadProductImage(eq(blue.getProcessedUrl()), eq(blue));
        verify(downloader, org.mockito.Mockito.never()).download(anyString());
        assertThat(result.externalId()).isEqualTo("product-1");
        assertThat(result.providerResponse())
                .containsEntry("inventoryWarehouseId","warehouse-1")
                .containsEntry("verification", "CONFIRMED_BY_GET_PRODUCT")
                .containsEntry("remoteStatus", "DRAFT")
                .containsEntry("listingCheckRequestId", "listing-check-request")
                .containsEntry("readbackRequestId", "readback-request");
        assertThat(result.providerResponse().get("remoteSkuIds")).isEqualTo(Map.of(
                redCode, "remote-red", blueCode, "remote-blue"));
    }

    @Test
    void listingCheckFailsClosedForFailedResultOrBlockerWarning() {
        TikTokShopOfficialPublishingProvider provider = provider(
                mock(ShopAuthorizationService.class), mock(TikTokShopOfficialClient.class),
                mock(ProductCaptureSkuMapper.class), mock(ProductCaptureImageMapper.class),
                mock(MarketplaceImageDownloader.class));

        assertThatThrownBy(() -> provider.verifyListingCheck(Map.of(
                "data", Map.of(
                        "check_result", "FAILED",
                        "fail_reasons", List.of(Map.of(
                                "code", 12052700,
                                "message", "Product title invalid"))))))
                .hasMessageContaining("预检未通过")
                .hasMessageContaining("12052700")
                .hasMessageContaining("Product title invalid");

        assertThatThrownBy(() -> provider.verifyListingCheck(Map.of(
                "data", Map.of(
                        "check_result", "PASS",
                        "warnings", Map.of("message", "Product will not be sent for review")))))
                .hasMessageContaining("预检未通过")
                .hasMessageContaining("will not be sent for review");

        assertThatThrownBy(() -> provider.verifyListingCheck(Map.of("data", Map.of())))
                .hasMessageContaining("check_result=缺失");
    }

    @Test
    void createCriticalWarningsAreRedactedAndCannotBeReportedAsSuccess() {
        TikTokShopOfficialPublishingProvider provider = provider(
                mock(ShopAuthorizationService.class), mock(TikTokShopOfficialClient.class),
                mock(ProductCaptureSkuMapper.class), mock(ProductCaptureImageMapper.class),
                mock(MarketplaceImageDownloader.class));

        assertThatThrownBy(() -> provider.rejectCreateWarnings("product-1", Map.of(
                "data", Map.of("warnings", List.of(Map.of(
                        "message", "Brand was cleared\naccess_token=very-secret-token"))))))
                .hasMessageContaining("product_id=product-1")
                .hasMessageContaining("critical warning")
                .hasMessageContaining("Brand was cleared")
                .hasMessageContaining("access_token=REDACTED")
                .hasMessageContaining("不会把本次发布标记为成功")
                .satisfies(exception -> assertThat(exception.getMessage())
                        .doesNotContain("very-secret-token"));
    }

    @Test
    void getProductMismatchIsAnExplicitFailedVerificationAndNeverAClaimOfSuccess() {
        TikTokShopOfficialPublishingProvider provider = provider(
                mock(ShopAuthorizationService.class), mock(TikTokShopOfficialClient.class),
                mock(ProductCaptureSkuMapper.class), mock(ProductCaptureImageMapper.class),
                mock(MarketplaceImageDownloader.class));
        Map<String, Object> createPayload = Map.of("skus", List.of(
                Map.of("seller_sku", "RED-S", "sales_attributes", List.of(
                        Map.of("name", "Color", "value_name", "Red"))),
                Map.of("seller_sku", "BLUE-M", "sales_attributes", List.of(
                        Map.of("name", "Color", "value_name", "Blue")))));

        assertThatThrownBy(() -> provider.verifyReadback(
                "product-1", createPayload, Map.of("data", Map.of("product_id", "product-1")),
                Map.of("data", Map.of(
                        "id", "product-1",
                        "skus", List.of(Map.of("id", "remote-red", "seller_sku", "RED-S"))))))
                .hasMessageContaining("product_id=product-1")
                .hasMessageContaining("SKU 数量不一致")
                .hasMessageContaining("远端商品可能已经存在")
                .hasMessageContaining("禁止盲目重试");
    }

    @Test
    void getProductAllowsOnlySubmittedStatusesAndRejectsEveryOtherRemoteState() {
        TikTokShopOfficialPublishingProvider provider = provider(
                mock(ShopAuthorizationService.class), mock(TikTokShopOfficialClient.class),
                mock(ProductCaptureSkuMapper.class), mock(ProductCaptureImageMapper.class),
                mock(MarketplaceImageDownloader.class));
        Map<String, Object> createPayload = Map.of("skus", List.of(
                Map.of("seller_sku", "RED-S")));
        Map<String, Object> createResponse = Map.of("data", Map.of(
                "product_id", "product-1",
                "skus", List.of(Map.of("id", "remote-red", "seller_sku", "RED-S"))));

        for (String status : List.of("DRAFT", "draft")) {
            TikTokShopOfficialPublishingProvider.ReadbackVerification verification =
                    provider.verifyReadback("product-1", createPayload, createResponse,
                            Map.of("data", Map.of(
                                    "id", "product-1",
                                    "status", status,
                                    "skus", List.of(Map.of(
                                            "id", "remote-red", "seller_sku", "RED-S")))));
            assertThat(verification.status()).isEqualTo(status);
        }

        for (String status : List.of(
                "FAILED", "REJECTED", "REJECT", "DELETED", "PENDING", "ACTIVATE", "FROZEN",
                "SELLER_DEACTIVATED", "PLATFORM_DEACTIVATED", "UNKNOWN", "failed")) {
            assertThatThrownBy(() -> provider.verifyReadback(
                    "product-1", createPayload, createResponse,
                    Map.of("data", Map.of(
                            "id", "product-1",
                            "status", status,
                            "skus", List.of(Map.of(
                                    "id", "remote-red", "seller_sku", "RED-S"))))))
                    .hasMessageContaining("product_id=product-1")
                    .hasMessageContaining("status=" + status)
                    .hasMessageContaining("人工核查")
                    .hasMessageContaining("禁止盲目重试");
        }
    }

    @Test
    void directListingReadbackAcceptsPlatformReviewOrActiveButNeverDraft() {
        var provider = provider(mock(ShopAuthorizationService.class), mock(TikTokShopOfficialClient.class),
                mock(ProductCaptureSkuMapper.class), mock(ProductCaptureImageMapper.class),
                mock(MarketplaceImageDownloader.class));
        var payload = Map.<String, Object>of("save_mode", "LISTING",
                "skus", List.of(Map.of("seller_sku", "A01-RD-S-1234ABCD")));
        var sku = Map.of("id", "sku-1", "seller_sku", "A01-RD-S-1234ABCD");
        for (String status : List.of("PENDING", "ACTIVATE")) {
            assertThat(provider.verifyReadback("product-1", payload, Map.of(),
                    Map.of("data", Map.of("id", "product-1", "status", status, "skus", List.of(sku)))).status()).isEqualTo(status);
        }
        assertThatThrownBy(() -> provider.verifyReadback("product-1", payload, Map.of(),
                Map.of("data", Map.of("id", "product-1", "status", "DRAFT", "skus", List.of(sku)))))
                .hasMessageContaining("DRAFT");
    }

    @Test
    void getProductRetriesNotFoundOrNotYetConsistentWithoutSleepingInTheTest() {
        TikTokShopOfficialClient client = mock(TikTokShopOfficialClient.class);
        TikTokShopOfficialPublishingProvider provider = provider(
                mock(ShopAuthorizationService.class), client,
                mock(ProductCaptureSkuMapper.class), mock(ProductCaptureImageMapper.class),
                mock(MarketplaceImageDownloader.class));
        MarketplaceAccess.Connection connection = connection("LOCAL", "PH");
        Map<String, Object> createPayload = Map.of("save_mode", "AS_DRAFT", "skus", List.of(
                Map.of("seller_sku", "RED-S")));
        Map<String, Object> createResponse = Map.of("data", Map.of(
                "product_id", "product-1",
                "skus", List.of(Map.of("id", "remote-red", "seller_sku", "RED-S"))));
        Map<String, Object> inconsistent = Map.of("data", Map.of(
                "id", "product-1", "skus", List.of()));
        Map<String, Object> consistent = Map.of("data", Map.of(
                "id", "product-1", "status", "DRAFT",
                "skus", List.of(Map.of("id", "remote-red", "seller_sku", "RED-S"))));
        when(client.apiGet("/product/202309/products/product-1", "access-token",
                "shop-cipher", Map.of("return_draft_version", true)))
                .thenThrow(new MarketplaceApiException(
                        "TikTok Shop 官方接口失败（错误码 12052032）：The product does not exist"))
                .thenReturn(inconsistent, consistent);
        List<Long> delays = new ArrayList<>();

        TikTokShopOfficialPublishingProvider.ReadbackResult result = provider.readbackWithRetry(
                connection, "/product/202309/products", "product-1",
                createPayload, createResponse, millis -> delays.add(millis));

        assertThat(result.verification().status()).isEqualTo("DRAFT");
        assertThat(delays).containsExactly(1000L, 2000L);
        verify(client, times(3)).apiGet(
                "/product/202309/products/product-1", "access-token", "shop-cipher", Map.of("return_draft_version", true));

        TikTokShopOfficialClient forbiddenClient = mock(TikTokShopOfficialClient.class);
        TikTokShopOfficialPublishingProvider forbiddenProvider = provider(
                mock(ShopAuthorizationService.class), forbiddenClient,
                mock(ProductCaptureSkuMapper.class), mock(ProductCaptureImageMapper.class),
                mock(MarketplaceImageDownloader.class));
        when(forbiddenClient.apiGet(anyString(), anyString(), anyString(), any()))
                .thenThrow(new MarketplaceApiException("TikTok Shop API forbidden"));
        List<Long> forbiddenDelays = new ArrayList<>();

        assertThatThrownBy(() -> forbiddenProvider.readbackWithRetry(
                connection, "/product/202309/products", "product-1",
                createPayload, createResponse, millis -> forbiddenDelays.add(millis)))
                .hasMessageContaining("官方 Get Product 请求失败")
                .hasMessageContaining("禁止盲目重试");
        assertThat(forbiddenDelays).isEmpty();
        verify(forbiddenClient, times(1)).apiGet(anyString(), anyString(), anyString(), any());
    }

    @Test
    void interruptedGetProductNetworkReadsHaveBoundedRetriesWithoutRecreatingProduct() {
        TikTokShopOfficialClient client = mock(TikTokShopOfficialClient.class);
        TikTokShopOfficialPublishingProvider provider = provider(
                mock(ShopAuthorizationService.class), client,
                mock(ProductCaptureSkuMapper.class), mock(ProductCaptureImageMapper.class),
                mock(MarketplaceImageDownloader.class));
        when(client.apiGet(anyString(), anyString(), anyString(), any()))
                .thenThrow(new MarketplaceApiException("connection reset", new java.net.SocketException("socket closed")));
        List<Long> delays = new ArrayList<>();
        assertThatThrownBy(() -> provider.readbackWithRetry(connection("LOCAL", "MY"),
                "/product/202309/products", "already-created", Map.of(), Map.of(), delays::add))
                .hasMessageContaining("共尝试 6 次")
                .hasMessageContaining("already-created")
                .hasMessageContaining("禁止盲目重试");
        assertThat(delays).containsExactly(1000L, 2000L, 4000L, 8000L, 15000L);
        verify(client, times(6)).apiGet(anyString(), anyString(), anyString(), any());
        verify(client, org.mockito.Mockito.never()).apiPost(anyString(), any(), any(), any());
    }

    @Test
    void stockOverridesRejectFractionsInvalidValuesAndUnknownSkuKeys() {
        TikTokShopOfficialPublishingProvider provider = provider(
                mock(ShopAuthorizationService.class), mock(TikTokShopOfficialClient.class),
                mock(ProductCaptureSkuMapper.class), mock(ProductCaptureImageMapper.class),
                mock(MarketplaceImageDownloader.class));
        ProductCapture capture = capture();
        List<ProductCaptureSku> skus = List.of(
                sku("red-s", "RED-S", "Red / S", "19.90", null,
                        "{\"Color\":\"Red\"}", 0));

        assertThatThrownBy(() -> provider.requiredStock(Map.of("publishStock", 1.5)))
                .hasMessageContaining("0 到 99999 的整数");
        assertThat(provider.requiredStock(Map.of("publishStock", 0))).isZero();
        assertThat(provider.requiredStock(Map.of("publishStock", 99_999))).isEqualTo(99_999);
        assertThatThrownBy(() -> provider.requiredStock(Map.of("publishStock", 100_000)))
                .hasMessageContaining("0 到 99999 的整数");
        assertThatThrownBy(() -> provider.buildSkus(
                capture, skus, Map.of("skuStocks", Map.of("red-s", "2.25")),
                "warehouse-1", 3, Map.of()))
                .hasMessageContaining("red-s")
                .hasMessageContaining("整数");
        assertThatThrownBy(() -> provider.buildSkus(
                capture, skus, Map.of("skuStocks", Map.of("missing-sku", 2)),
                "warehouse-1", 3, Map.of()))
                .hasMessageContaining("未知 skuKey")
                .hasMessageContaining("missing-sku");

        List<Map<String, Object>> zeroStock = provider.buildSkus(
                capture, skus, Map.of("skuStocks", Map.of("red-s", 0)),
                "warehouse-1", 3, Map.of());
        assertThat((List<?>) zeroStock.getFirst().get("inventory"))
                .isEqualTo(List.of(Map.of("warehouse_id", "warehouse-1")));
        List<Map<String, Object>> maximumStock = provider.buildSkus(
                capture, skus, Map.of("skuStocks", Map.of("red-s", 99_999)),
                "warehouse-1", 3, Map.of());
        assertThat((List<?>) maximumStock.getFirst().get("inventory"))
                .isEqualTo(List.of(Map.of(
                        "warehouse_id", "warehouse-1", "quantity", 99_999)));
        assertThatThrownBy(() -> provider.buildSkus(
                capture, skus, Map.of("skuStocks", Map.of("red-s", 100_000)),
                "warehouse-1", 3, Map.of()))
                .hasMessageContaining("red-s")
                .hasMessageContaining("0 到 99999");
    }

    @Test
    void crossBorderSellerWithoutConfirmedReplicationIsBlockedBeforeAnyMediaOrProductApiCall() {
        ShopAuthorizationService authorizationService = mock(ShopAuthorizationService.class);
        TikTokShopOfficialClient client = mock(TikTokShopOfficialClient.class);
        ProductCaptureSkuMapper skuMapper = mock(ProductCaptureSkuMapper.class);
        ProductCaptureImageMapper imageMapper = mock(ProductCaptureImageMapper.class);
        MarketplaceImageDownloader downloader = mock(MarketplaceImageDownloader.class);
        TikTokShopOfficialPublishingProvider provider = provider(
                authorizationService, client, skuMapper, imageMapper, downloader);
        ProductCapture capture = capture();
        when(authorizationService.connectionForPublishing(
                capture.getOrganizationId(), "shop-global", MarketplacePlatform.TIKTOK_SHOP))
                .thenReturn(connection("CROSS_BORDER", "PH"));
        when(client.apiGet("/product/202507/global_listing_rules", "access-token", "shop-cipher", Map.of()))
                .thenReturn(Map.of("data", Map.of("listing_methods", "GLOBAL_PUBLISHING")));

        assertThatThrownBy(() -> provider.publish(
                capture, "TIKTOK_SHOP", "shop-global", Map.of("listingMethod", "LOCAL_REPLICATION", "canCreateDraft", true)))
                .hasMessageContaining("跨境刊登模式未就绪")
                .hasMessageContaining("LOCAL_REPLICATION")
                .hasMessageContaining("已退役");
        verify(client).apiGet("/product/202507/global_listing_rules", "access-token", "shop-cipher", Map.of());
        org.mockito.Mockito.verifyNoMoreInteractions(client);
        verifyNoInteractions(skuMapper, imageMapper, downloader);
    }

    @Test
    void crossBorderWarehouseMismatchOrUnopenedCategoryStopsBeforeMediaAndCreation() {
        for (boolean wrongWarehouse : List.of(true, false)) {
            var authorization = mock(ShopAuthorizationService.class);
            var client = mock(TikTokShopOfficialClient.class);
            var skus = mock(ProductCaptureSkuMapper.class);
            var images = mock(ProductCaptureImageMapper.class);
            var downloader = mock(MarketplaceImageDownloader.class);
            var provider = provider(authorization, client, skus, images, downloader);
            var capture = capture();
            when(authorization.connectionForPublishing(capture.getOrganizationId(), "shop-global", MarketplacePlatform.TIKTOK_SHOP))
                    .thenReturn(connection("CROSS_BORDER", "MY"));
            when(skus.selectList(any())).thenReturn(List.of());
            when(images.selectList(any())).thenReturn(List.of());
            when(client.apiVersion()).thenReturn("202309");
            when(client.apiGet("/product/202507/global_listing_rules", "access-token", "shop-cipher", Map.of()))
                    .thenReturn(Map.of("data", Map.of("listing_methods", List.of("LOCAL_REPLICATION"), "inventory_rules",
                            List.of(Map.of("local_warehouse_id", wrongWarehouse ? "another-warehouse" : "warehouse-1",
                                    "allocation_mode", "MANUAL")))));
            when(client.apiGet("/product/202309/categories", "access-token", "shop-cipher",
                    Map.of("locale", "en-US", "category_version", "v2"))).thenReturn(Map.of("data", Map.of("categories",
                            List.of(Map.of("id", "601302", "is_leaf", true, "parent_id", "0", "local_name", "Women's T-shirts",
                                    "permission_statuses", List.of("NON_MAIN_CATEGORY"))))));
            var boundary = mock(ProductPublishingProvider.ExternalCreateBoundary.class);
            assertThatThrownBy(() -> provider.publish(capture, "TIKTOK_SHOP", "shop-global", publishRequest(), boundary))
                    .hasMessageContaining(wrongWarehouse ? "所选发货仓库" : "请切换已开通该类目的店铺");
            verify(client, org.mockito.Mockito.never()).apiPost(anyString(), any(), anyMap(), anyMap());
            verify(client, org.mockito.Mockito.never()).apiMultipart(anyString(), any(), anyMap(), anyString(), anyString(), any(), anyMap());
            verifyNoInteractions(downloader, boundary);
            if (wrongWarehouse) verify(client, org.mockito.Mockito.never()).apiGet(eq("/product/202309/categories"), anyString(), anyString(), anyMap());
        }
    }

    @Test
    void crossBorderCategoryRequiresPermissionForTheLeafAndEveryReturnedAncestor() {
        for (Object parentPermission : java.util.Arrays.asList(List.of("AVAILABLE"), List.of("NON_MAIN_CATEGORY"),
                List.of("AVAILABLE", "INVITE_ONLY"), List.of(), null)) {
            var client = mock(TikTokShopOfficialClient.class);
            when(client.apiVersion()).thenReturn("202309");
            var parent = new LinkedHashMap<String, Object>();
            parent.put("id", "parent"); parent.put("parent_id", "0"); parent.put("is_leaf", false);
            parent.put("permission_statuses", parentPermission);
            when(client.apiGet("/product/202309/categories", "access-token", "shop-cipher",
                    Map.of("locale", "en-US", "category_version", "v2"))).thenReturn(Map.of("data", Map.of("categories",
                            List.of(Map.of("id", "601302", "is_leaf", true, "parent_id", "parent",
                                    "permission_statuses", List.of("AVAILABLE")), parent))));
            var provider = provider(mock(ShopAuthorizationService.class), client, mock(ProductCaptureSkuMapper.class),
                    mock(ProductCaptureImageMapper.class), mock(MarketplaceImageDownloader.class));
            if (List.of("AVAILABLE").equals(parentPermission)) {
                provider.requireAvailableCategory(connection("CROSS_BORDER", "MY"), "601302", "v2");
            } else {
                assertThatThrownBy(() -> provider.requireAvailableCategory(connection("CROSS_BORDER", "MY"), "601302", "v2"))
                        .hasMessageContaining("发布权限");
            }
        }
    }

    @Test
    void recommendationUsesSourceContextAndRequiresAnExplicitLeafFromTikTok() {
        var client = mock(TikTokShopOfficialClient.class);
        var provider = provider(mock(ShopAuthorizationService.class), client, mock(ProductCaptureSkuMapper.class),
                mock(ProductCaptureImageMapper.class), mock(MarketplaceImageDownloader.class));
        var connection = connection("CROSS_BORDER", "PH");
        var title = "Women's short sleeve stretch T-shirt";
        var productType = "Short sleeve cotton tee";
        when(client.apiVersion()).thenReturn("202309");
        when(client.apiPost("/product/202309/categories/recommend", connection, Map.of(), Map.of(
                "product_title", title, "category_version", "v2", "origin_platform_product_type", productType)))
                .thenReturn(Map.of("data", Map.of("categories", List.of(Map.of("id", "601152")))));
        assertThatThrownBy(() -> provider.recommendCategory(connection, title, productType, "v2"))
                .hasMessageContaining("未能根据商品名称匹配官方叶子类目");
        verify(client).apiPost("/product/202309/categories/recommend", connection, Map.of(), Map.of(
                "product_title", title, "category_version", "v2", "origin_platform_product_type", productType));
    }

    @Test
    void philippinesRecommendationUsesTheActualSourceTitleWhenTheEnteredTitleIsAStyleCode() {
        var client = mock(TikTokShopOfficialClient.class);
        var provider = provider(mock(ShopAuthorizationService.class), client, mock(ProductCaptureSkuMapper.class),
                mock(ProductCaptureImageMapper.class), mock(MarketplaceImageDownloader.class));
        var connection = connection("CROSS_BORDER", "PH");
        var source = "Women's short sleeve stretch T-shirt";
        when(client.apiVersion()).thenReturn("202309");
        when(client.apiPost("/product/202309/categories/recommend", connection, Map.of(),
                Map.of("category_version", "v2", "product_title", source)))
                .thenReturn(Map.of("data", Map.of("leaf_category_id", "601302")));
        assertThat(provider.recommendCategory(connection, "A10", source, "v2")).isEqualTo("601302");
        assertThatThrownBy(() -> provider.recommendCategory(connection, "A10", "", "v2"))
                .hasMessageContaining("完整商品标题");
    }

    private TikTokShopOfficialPublishingProvider provider(
            ShopAuthorizationService authorizationService,
            TikTokShopOfficialClient client,
            ProductCaptureSkuMapper skuMapper,
            ProductCaptureImageMapper imageMapper,
            MarketplaceImageDownloader downloader) {
        TikTokProductVideoUploader videoUploader = mock(TikTokProductVideoUploader.class);
        when(videoUploader.upload(any(), any(), any())).thenReturn(TikTokProductVideoUploader.UploadedVideo.none());
        return new TikTokShopOfficialPublishingProvider(
                authorizationService, client, skuMapper, imageMapper, downloader, new ObjectMapper(), videoUploader, new TikTokProductDescription(client, downloader));
    }

    private ProductCapture capture() {
        return capture("capture-key");
    }

    private ProductCapture capture(String key) {
        return new ProductCapture(
                "org-1", "user-1", key, "fingerprint", "SHOPEE",
                "https://shopee.ph/item-i.1.2", "source-shop", "2", "Summer shirt",
                "Comfortable summer shirt", "Shirts", "", "PHP",
                new BigDecimal("19.90"), new BigDecimal("21.90"), "{}", "{}");
    }

    private ProductCaptureSku sku(String key, String sellerSku, String variation,
                                  String price, String imageUrl, String attributes, int order) {
        return new ProductCaptureSku("org-1", "capture-1", key, null, sellerSku,
                variation, new BigDecimal(price), null, null, imageUrl,
                "MODEL", attributes, "{}", order);
    }

    private ProductCaptureImage image(String captureId, String originalUrl, String role, int order, String processedUrl) {
        ProductCaptureImage image = new ProductCaptureImage(
                "org-1", captureId, originalUrl, role, null, order, "image/jpeg", "{}");
        image.processed(processedUrl);
        return image;
    }

    private MarketplaceAccess.Connection connection(String sellerType, String region) {
        Shop shop = new Shop("org-1", MarketplacePlatform.TIKTOK_SHOP, "external-shop",
                "merchant-1", "shop-cipher", sellerType, "Demo", region, "[]");
        MarketplaceAccess.TokenSet tokens = new MarketplaceAccess.TokenSet(
                "access-token", "refresh-token", Instant.now().plusSeconds(3600), null, List.of());
        return new MarketplaceAccess.Connection(shop, tokens);
    }

    private Map<String, Object> publishRequest() {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("publishStock", 5);
        request.put("categoryId", "601302");
        request.put("warehouseId", "warehouse-1");
        request.put("weightGrams", "500");
        request.put("packageLengthCm", "10");
        request.put("packageWidthCm", "20");
        request.put("packageHeightCm", "30");
        request.put("idempotencyKey", "publish-key");
        return request;
    }

    private Map<String, Object> uploadResponse(String uri) {
        return Map.of("data", Map.of("uri", uri));
    }

    private Map<String, Object> remoteSku(String id, String sellerSku, String color,
                                          String size, String imageUri) {
        return Map.of(
                "id", id,
                "seller_sku", sellerSku,
                "sales_attributes", List.of(
                        Map.of("id", "generated-color-id", "name", "Color",
                                "value_id", "generated-" + color, "value_name", color,
                                "sku_img", Map.of("uri", imageUri)),
                        Map.of("id", "generated-size-id", "name", "Size",
                                "value_id", "generated-" + size, "value_name", size)));
    }
}
