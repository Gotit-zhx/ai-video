package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.product.config.ProductPublishWorkflowConfig;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.product.domain.ProductPublishWorkflow;
import com.yingdao.aicommerce.product.mapper.ProductCaptureImageMapper;
import com.yingdao.aicommerce.saas.application.ModelConfigService;
import com.yingdao.aicommerce.shop.infrastructure.MarketplaceImageDownloader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalMatchers.aryEq;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProductMainImageStyleServiceTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final ProductCaptureImageMapper images = mock(ProductCaptureImageMapper.class);
    private final CommerceImageArchive archive = mock(CommerceImageArchive.class);
    private final MarketplaceImageDownloader downloader = mock(MarketplaceImageDownloader.class);
    private final CommerceDesignImageGateway gateway = mock(CommerceDesignImageGateway.class);
    private final ModelConfigService models = mock(ModelConfigService.class);
    private final ProductMainImageTemplateService templates = mock(ProductMainImageTemplateService.class);
    private final ObjectMapper json = new ObjectMapper();
    private final ProductCapture capture = mock(ProductCapture.class);
    private final ProductPublishWorkflow workflow = mock(ProductPublishWorkflow.class);
    private final ProductMainImageStyleService service = imageService(Runnable::run);
    private final String templateId = "12345678-1234-1234-1234-123456789012";
    private Map<String,Object> slot;
    private Map<String,Object> job;

    @BeforeEach void setup() {
        when(workflow.getId()).thenReturn("workflow");
        when(workflow.getOrganizationId()).thenReturn("org");
        when(capture.getOrganizationId()).thenReturn("org");
        when(capture.getId()).thenReturn("capture");
        when(capture.getTitle()).thenReturn("Target");
        when(workflow.getRequestJson()).thenReturn(json.writeValueAsString(Map.of(ProductMainImageStylePolicy.TEMPLATE,templateId)));
        slot = new LinkedHashMap<>(Map.of("imageId","image","storageKey","reference","width",1024,"height",1024,"analysis",ProductMainImageStylePolicyTest.analysis()));
        when(templates.current(templateId,"org")).thenAnswer(invocation -> Map.of("name","Live template","images",List.of(slot)));
        job = new LinkedHashMap<>(Map.of("id","12345678-aaaa-bbbb-cccc-123456789012","sort_order",0,"status","READY",
                "template_fingerprint",ProductMainImageStylePolicy.fingerprint(slot,json),"attempt_count",0,"source_key","source","reference_key","reference","storage_key","output"));
        job.put("model_config_id","model");job.put("prompt","Prompt");job.put("size","1024x1024");
        when(db.queryForList(anyString(),eq("workflow"),eq("org"))).thenAnswer(invocation -> List.of(job));
        when(archive.read(anyString(),anyString())).thenReturn(new CommerceDesignImageGateway.Reference("image/png","aW1hZ2U="));
    }

    @Test void optOutMakesNoGenerationStorageOrTemplateCalls() {
        when(workflow.getRequestJson()).thenReturn("{}");
        assertTrue(service.ensureReady(workflow,capture));
        assertNull(service.progress(workflow));
        verifyNoInteractions(db,images,archive,downloader,gateway,models,templates);
    }
    @Test void completedSlotsAreReusedWithoutAnotherPaidCall() {
        assertTrue(service.ensureReady(workflow,capture));
        assertEquals(1,service.progress(workflow).processedImages());
        verifyNoInteractions(gateway,models,downloader);
    }
    @Test void removalOfEarlierImageReusesMovedResultAndResumesItsOriginalOperation() {
        var deleted = new LinkedHashMap<>(slot);
        deleted.put("imageId", "other-image-with-identical-bytes");
        var oldJob = new LinkedHashMap<>(job);
        oldJob.put("id", "removed-result");
        oldJob.put("template_fingerprint", ProductMainImageStylePolicy.fingerprint(deleted, json));
        job.put("sort_order", 1);
        when(db.queryForList(anyString(), eq("workflow"), eq("org"))).thenReturn(List.of(oldJob, job));
        assertTrue(service.ensureReady(workflow, capture));
        assertEquals(List.of("/api/v1/product-main-image-results/" + job.get("id")), service.progress(workflow).imageUrls());

        job.put("status", "SUBMITTING");
        job.put("updated_at", java.sql.Timestamp.from(java.time.Instant.now()));
        when(gateway.operation((String) job.get("id"))).thenReturn(new CommerceDesignImageGateway.Operation("RUNNING", true, 0, null, null));
        assertFalse(service.ensureReady(workflow, capture));
        verify(gateway).operation((String) job.get("id"));
        verify(db, never()).update(contains("INSERT"), any(Object[].class));
        verifyNoMoreInteractions(gateway);
    }
    @Test void listedPrintStartsOneCompositionAndReusesItsArchivedImageForAnotherShop() {
        String direct = json.writeValueAsString(Map.of("executionMode", "LIVE", "printDirectListing", true));
        when(workflow.getCaptureId()).thenReturn("capture");
        when(workflow.getRequestJson()).thenReturn(direct);
        String id = ProductMainImageStyleService.printCompositionId("org", "capture");
        String size = ProductMainImageStyleService.PRINT_COMPOSITION;
        job.put("id", id); job.put("size", size); job.put("status", "PREPARED");
        when(db.queryForList(anyString(), eq(id), eq("org"), eq("capture"), eq(size))).thenReturn(List.of(job));
        var model = new ModelConfigService.RuntimeModelConnection("model", "https://model.example",
                "gpt-image-2.6", "OPENAI_COMPATIBLE", "CUSTOM", "test");
        when(models.capturePrintConnectionById("org", "model")).thenReturn(Optional.of(model));
        when(db.update(contains("SET status='SUBMITTING'"), eq(model.id()), eq(id), eq(0))).thenReturn(1);

        assertFalse(service.ensureReady(workflow, capture));
        verify(gateway).generatePrintListingMockup(eq("Prompt"), eq(id), eq(model),
                eq(new CommerceDesignImageGateway.Reference("image/png", "aW1hZ2U=")));
        job.put("status", "READY");

        var other = mock(ProductPublishWorkflow.class);
        when(other.getId()).thenReturn("other-shop-workflow");
        when(other.getOrganizationId()).thenReturn("org");
        when(other.getCaptureId()).thenReturn("capture");
        when(other.getRequestJson()).thenReturn(direct);
        assertTrue(service.ensureReady(other, capture));
        assertEquals(List.of("/api/v1/product-main-image-results/" + id), service.progress(other).imageUrls());
        verifyNoMoreInteractions(gateway);
    }

    @Test void printListingStartsTwentyPaidCallsTogetherAndSharesTheBatchAcrossShops() throws Exception {
        int expectedConcurrency = 20;
        String[] statuses = new String[expectedConcurrency + 1];
        Arrays.fill(statuses, "PREPARED");
        var rows = printPlanRows(statuses);
        var model = new ModelConfigService.RuntimeModelConnection("model", "https://model.example",
                "gpt-image-2.6", "OPENAI_COMPATIBLE", "CUSTOM", "test");
        when(models.capturePrintConnectionById("org", "model")).thenReturn(Optional.of(model));
        when(db.update(contains("SET status='SUBMITTING'"), eq(model.id()), anyString(), eq(0))).thenReturn(1);
        var busy = new CountDownLatch(expectedConcurrency);
        var finish = new CountDownLatch(1);
        var response = new CommerceDesignImageGateway.Response(null,
                new CommerceDesignImageGateway.PendingResult("https://result.example/image.png", "image/png", "model", "edit", null));
        when(gateway.generatePrintListingMockup(anyString(), anyString(), eq(model), any())).thenAnswer(invocation -> {
            busy.countDown();
            assertTrue(finish.await(10, TimeUnit.SECONDS));
            return response;
        });

        var executor = new ProductPublishWorkflowConfig().productPrintImageExecutor();
        try (var workflowExecutor = Executors.newSingleThreadExecutor()) {
            var parallel = imageService(executor);
            var firstShop = workflowExecutor.submit(() -> parallel.ensureReady(workflow, capture));
            try {
                assertTrue(busy.await(5, TimeUnit.SECONDS), "All twenty image calls should start before any returns");
                var otherShop = mock(ProductPublishWorkflow.class);
                String request = workflow.getRequestJson();
                when(otherShop.getRequestJson()).thenReturn(request);
                when(otherShop.getOrganizationId()).thenReturn("org");
                when(otherShop.getCaptureId()).thenReturn("capture");
                assertFalse(parallel.ensureReady(otherShop, capture), "A second shop must reuse the active jobs");
                verify(gateway, never()).generatePrintListingMockup(anyString(), eq((String) rows.getLast().get("id")), eq(model), any());
                assertFalse(firstShop.isDone());
            } finally {
                finish.countDown();
            }
            assertFalse(firstShop.get(3, TimeUnit.SECONDS));
            verify(gateway, times(expectedConcurrency)).generatePrintListingMockup(anyString(), anyString(), eq(model), any());
            verify(db, times(expectedConcurrency)).update(contains("SET status='RESULT_RECEIVED'"), anyString(), anyString(), eq(0));

            rows.subList(0, expectedConcurrency).forEach(row -> row.put("status", "READY"));
            assertFalse(parallel.ensureReady(workflow, capture));
            verify(gateway).generatePrintListingMockup(anyString(), eq((String) rows.getLast().get("id")), eq(model), any());
        } finally {
            executor.shutdown();
        }
    }

    @Test void printListingRecoversAnExistingFullBatchBeforePreparingMorePaidCalls() {
        String[] statuses = new String[21];
        Arrays.fill(statuses, "SUBMITTING");
        statuses[0] = "PREPARED";
        var rows = printPlanRows(statuses);
        assertFalse(service.ensureReady(workflow, capture));
        for (var row : rows.subList(1, rows.size())) verify(gateway).operation((String) row.get("id"));
        verify(gateway, never()).generatePrintListingMockup(anyString(), anyString(), any(), any());
    }

    private ProductMainImageStyleService imageService(Executor executor) {
        return new ProductMainImageStyleService(db, images, archive, downloader, gateway, models, json, templates, executor);
    }

    private List<Map<String, Object>> printPlanRows(String... statuses) {
        var slots = new ArrayList<ProductPrintImagePlan.Slot>();
        var rows = new ArrayList<Map<String, Object>>();
        when(workflow.getCaptureId()).thenReturn("capture");
        for (int index = 0; index < statuses.length; index++) {
            var slot = new ProductPrintImagePlan.Slot("图 " + (index + 1), List.of(), "Prompt", ProductPrintImagePlan.MOCKUP, null);
            slots.add(slot);
            var row = new LinkedHashMap<>(job);
            row.put("id", slot.jobId("org", "capture", index, json));
            row.put("size", slot.size());
            row.put("status", statuses[index]);
            rows.add(row);
        }
        when(workflow.getRequestJson()).thenReturn(json.writeValueAsString(Map.of("executionMode", "LIVE",
                "printDirectListing", true, ProductPrintImagePlan.SNAPSHOT, new ProductPrintImagePlan("并发测试", slots))));
        when(db.queryForList(contains("AND id IN"), any(Object[].class))).thenReturn(rows);
        return rows;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void theTwoColorCallsReceiveOnlyTheirOwnFaceAndCompletedFaceIsReused(boolean hasPrintMaster) {
        var pair = new ProductPrintImagePlan.Slot("颜色 · 红", List.of(), "面料改为红色",
                ProductPrintImagePlan.PAIRED_COLOR, "back-print-png", "front-plain-png",
                hasPrintMaster ? new ProductPrintImagePlan.Artwork(null, "back-master") : null);
        var plan = new ProductPrintImagePlan("仅背印", List.of(pair));
        var work = plan.work();
        var rows = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < work.slots().size(); i++) {
            var slot = work.slots().get(i);
            var row = new LinkedHashMap<>(job);
            row.put("id", slot.jobId("org", "capture", i, json));
            row.put("status", "PREPARED");
            row.put("model_config_id", "image-26");
            row.put("size", slot.size());
            row.put("prompt", slot.prompt());
            row.put("source_key", slot.sourceKey());
            row.put("reference_key", slot.referenceKey());
            rows.add(row);
        }
        when(workflow.getCaptureId()).thenReturn("capture");
        when(workflow.getRequestJson()).thenReturn(json.writeValueAsString(Map.of("printDirectListing", true, "executionMode", "LIVE",
                ProductPrintImagePlan.SNAPSHOT, plan)));
        when(db.queryForList(contains("AND id IN"), any(Object[].class))).thenReturn(rows);
        var model = image26();
        when(models.capturePrintConnectionById("org", model.id())).thenReturn(Optional.of(model));
        when(db.update(contains("SET status='SUBMITTING'"), eq(model.id()), anyString(), eq(0))).thenReturn(1);
        var front = new CommerceDesignImageGateway.Reference("image/png", "ZnJvbnQ=");
        var back = new CommerceDesignImageGateway.Reference("image/png", "YmFjaw==");
        when(archive.read("org", "front-plain-png")).thenReturn(front);
        when(archive.read("org", "back-print-png")).thenReturn(back);
        var master = new CommerceDesignImageGateway.Reference("image/png", "YXJ0d29yaw==");
        when(archive.read("org", "back-master")).thenReturn(master);
        assertFalse(service.ensureReady(workflow, capture));
        verify(gateway).generateSkuFlatlay(work.slots().get(1).prompt(), (String) rows.get(1).get("id"), model, front);
        if (hasPrintMaster) {
            verify(gateway).generateSkuFlatlay(work.slots().get(2).prompt(), (String) rows.get(2).get("id"), model, List.of(back, master));
        } else {
            verify(gateway).generateSkuFlatlay(work.slots().get(2).prompt(), (String) rows.get(2).get("id"), model, back);
        }
        verifyNoMoreInteractions(gateway);
        rows.get(1).put("status", "READY");
        rows.get(2).put("status", "SUBMITTING");
        rows.get(2).put("updated_at", java.sql.Timestamp.from(java.time.Instant.now()));
        assertFalse(service.ensureReady(workflow, capture));
        verify(gateway).operation((String) rows.get(2).get("id"));
        verifyNoMoreInteractions(gateway);
        assertEquals(1, service.progress(workflow).images().size());
        assertEquals("GENERATING", service.progress(workflow).images().getFirst().stage());
    }

    @Test void finishedFacesAreJoinedLeftThenRightAndExposeOneColorResultAcrossRetries() throws Exception {
        var pair = new ProductPrintImagePlan.Slot("颜色 · 蓝", List.of(), "目标布色蓝",
                ProductPrintImagePlan.PAIRED_COLOR, "back", "front");
        var plan = new ProductPrintImagePlan("双面", List.of(pair));
        var work = plan.work();
        var rows = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < work.slots().size(); i++) {
            var slot = work.slots().get(i);
            var row = new LinkedHashMap<>(job);
            row.put("id", slot.jobId("org", "capture", i, json));
            row.put("status", i == 0 ? "PREPARED" : "READY");
            row.put("size", slot.size());
            row.put("storage_key", slot.sourceKey());
            rows.add(row);
        }
        when(workflow.getCaptureId()).thenReturn("capture");
        when(workflow.getRequestJson()).thenReturn(json.writeValueAsString(Map.of("printDirectListing", true, "executionMode", "LIVE",
                ProductPrintImagePlan.SNAPSHOT, plan)));
        when(db.queryForList(contains("AND id IN"), any(Object[].class))).thenReturn(rows);
        for (int i = 0; i < 2; i++) {
            byte[] png = ProductPrintFaceSheetTest.shirt(i == 0 ? 1 : 2, i != 0, java.awt.Color.RED);
            when(archive.read("org", i == 0 ? "front" : "back")).thenReturn(new CommerceDesignImageGateway.Reference(
                    "image/png", Base64.getEncoder().encodeToString(png)));
        }
        when(archive.store(eq("org"), any(byte[].class))).thenAnswer(call -> {
            var combined = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(call.getArgument(1, byte[].class)));
            assertEquals(combined.getWidth(), combined.getHeight());
            assertEquals(java.awt.Color.RED.getRGB(), combined.getRGB(combined.getWidth()/4, combined.getHeight()/2));
            assertEquals(java.awt.Color.WHITE.getRGB(), combined.getRGB(3*combined.getWidth()/4, combined.getHeight()/2));
            assertEquals(java.awt.Color.RED.getRGB(), combined.getRGB(3*combined.getWidth()/4, combined.getHeight()*3/5));
            return new CommerceImageArchive.Archived("both", "hash", "image/png", 100);
        });
        when(db.update(contains("SET status='READY',storage_key="), eq("both"), eq(rows.getFirst().get("id")), eq("org"), anyString()))
                .thenAnswer(call -> { rows.getFirst().put("status", "READY"); return 1; });
        assertFalse(service.ensureReady(workflow, capture));
        assertEquals(1, service.progress(workflow).totalImages());
        assertEquals(1, service.progress(workflow).imageUrls().size());
        assertTrue(service.ensureReady(workflow, capture));
        verify(archive, times(1)).store(eq("org"), any(byte[].class));
        verifyNoInteractions(gateway);

        rows.getFirst().put("status","FAILED");
        rows.getFirst().put("error_message","正反面规格图未通过平铺检查：规格图缺少单件衣服的透明背景");
        assertFalse(service.ensureReady(workflow,capture));
        verify(db).update(contains("SET status='READY',storage_key="), eq("both"), eq(rows.getFirst().get("id")), eq("org"), eq("FAILED"));
        verifyNoInteractions(gateway);
        rows.getFirst().put("status", "PREPARED");
        rows.get(1).put("source_key", "front");
        var rejection = assertThrows(com.yingdao.aicommerce.common.exception.BusinessException.class,
                () -> service.ensureReady(workflow, capture));
        assertTrue(rejection.getMessage().contains("原样返回"));
        verify(db).update(contains("SET status='FAILED'"), contains("原样返回"), eq(rows.getFirst().get("id")));
        rows.get(1).put("source_key", "confirmed-front");
        rows.get(2).put("size", ProductPrintImagePlan.FLATLAY_ART);
        rows.get(2).put("reference_key", rows.get(2).get("storage_key"));
        var artworkEcho = assertThrows(com.yingdao.aicommerce.common.exception.BusinessException.class,
                () -> service.ensureReady(workflow, capture));
        assertTrue(artworkEcho.getMessage().contains("原样返回了印花原稿"));
        verify(db).update(contains("SET status='FAILED'"), contains("原样返回了印花原稿"), eq(rows.getFirst().get("id")));
        verify(archive, times(2)).store(eq("org"), any(byte[].class));
        verifyNoInteractions(gateway);
    }

    @Test void plainBackPosterSubmitsOnlyTheBlankGarmentAndBackTemplateToTheImageModel() {
        var back = new ProductPrintImagePlan.Slot("主图 3", List.of(), ProductMainImageStylePolicy.blankBackPrompt(Map.of()),
                "PRINT_BACK_1024x1024", "plain-back-original", "frozen-clean-A10");
        var plan = new ProductPrintImagePlan("SWEET A10", List.of(back));
        when(workflow.getCaptureId()).thenReturn("capture");
        when(workflow.getRequestJson()).thenReturn(json.writeValueAsString(Map.of("executionMode", "LIVE",
                "printDirectListing", true, ProductPrintImagePlan.SNAPSHOT, plan)));
        var rows = new ArrayList<Map<String,Object>>();
        var model = image26();
        when(models.requireCapturePrintConnection("org")).thenReturn(model);
        when(models.capturePrintConnectionById("org", model.id())).thenReturn(Optional.of(model));
        var clean = new CommerceDesignImageGateway.Reference("image/png", "Y2xlYW4=");
        var rear = new CommerceDesignImageGateway.Reference("image/png", "YmFjaw==");
        when(archive.read("org", back.sourceKey())).thenReturn(clean);
        when(archive.read("org", back.referenceKey())).thenReturn(rear);
        when(db.queryForList(contains("AND id IN"), any(Object[].class))).thenReturn(rows);
        when(db.update(contains("INSERT IGNORE INTO product_main_image_jobs"), any(Object[].class))).thenAnswer(call -> {
            assertEquals(back.sourceKey(), call.getArgument(6, String.class));
            assertEquals(back.referenceKey(), call.getArgument(7, String.class));
            assertEquals("PREPARED", call.getArgument(12, String.class));
            rows.add(Map.of("id", plan.jobId(capture, 0, json), "status", "PREPARED", "attempt_count", 0,
                    "source_key", back.sourceKey(), "reference_key", back.referenceKey(), "size", back.size(),
                    "prompt", back.prompt(), "model_config_id", model.id()));
            return 1;
        });
        when(db.update(contains("status='SUBMITTING'"), any(Object[].class))).thenReturn(1);
        assertFalse(service.ensureReady(workflow, capture));
        verify(gateway).generateMainImagePoster(back.prompt(), plan.jobId(capture, 0, json), model,
                List.of(clean, rear), "1024x1024");
        verifyNoInteractions(images, downloader);
    }

    @Test void originalOnlyTemplateCopiesArchivedReferenceWithoutProductSourceOrAnyModel() {
        slot.put("analysis", ProductMainImageStylePolicyTest.originalAnalysis());
        var persisted = new ArrayList<Map<String,Object>>();
        when(db.queryForList(anyString(),eq("workflow"),eq("org"))).thenReturn(persisted);
        stubOriginalInsert(persisted);
        assertTrue(service.ensureReady(workflow,capture));
        assertTrue(service.ensureReady(workflow,capture));
        assertEquals(1, persisted.size());
        assertEquals("reference", persisted.getFirst().get("storage_key"));
        assertEquals("", persisted.getFirst().get("model_config_id"));
        assertEquals(1, service.progress(workflow).processedImages());
        verify(db, times(1)).update(contains("'ORIGINAL'"), any(Object[].class));
        verify(archive).read("org","reference");
        verifyNoInteractions(images,downloader,gateway,models);
    }
    @Test void mixedTemplateKeepsOriginalAndGeneratedImagesInTheirSlotsWithoutRegeneratingReadyWork() {
        var generatedSlot = new LinkedHashMap<>(slot);
        generatedSlot.put("imageId","generated-image");
        job.put("sort_order",1);
        job.put("template_fingerprint",ProductMainImageStylePolicy.fingerprint(generatedSlot,json));
        slot.put("analysis", ProductMainImageStylePolicyTest.originalAnalysis());
        when(templates.current(templateId,"org")).thenReturn(Map.of("name","Mixed","images",List.of(slot,generatedSlot)));
        var persisted = new ArrayList<>(List.of(job));
        when(db.queryForList(anyString(),eq("workflow"),eq("org"))).thenReturn(persisted);
        stubOriginalInsert(persisted);
        assertTrue(service.ensureReady(workflow,capture));
        var progress = service.progress(workflow);
        assertEquals(2,progress.totalImages());
        assertEquals(2,progress.processedImages());
        assertEquals("/api/v1/product-main-image-results/"+persisted.getFirst().get("id"),progress.imageUrls().getFirst());
        assertEquals("/api/v1/product-main-image-results/"+job.get("id"),progress.imageUrls().getLast());
        verifyNoInteractions(images,downloader,gateway,models);
    }
    @Test void changingAnOriginalSlotToGeneratedDoesNotReuseItsEmptyModelId() {
        var originalSlot = new LinkedHashMap<>(slot);
        originalSlot.put("analysis",ProductMainImageStylePolicyTest.originalAnalysis());
        job.put("model_config_id","");
        job.put("template_fingerprint",ProductMainImageStylePolicy.fingerprint(originalSlot,json));
        when(models.requireCapturePrintConnection("org")).thenThrow(
                new com.yingdao.aicommerce.common.exception.BusinessException(
                        org.springframework.http.HttpStatus.CONFLICT, "未配置 GPT Image 2.6"));
        assertThrows(com.yingdao.aicommerce.common.exception.BusinessException.class,()->service.ensureReady(workflow,capture));
        verify(models).requireCapturePrintConnection("org");
        verifyNoInteractions(gateway);
    }
    @Test void editingTheCurrentPromptInvalidatesTheOldCompletedOutput() {
        var image26 = image26();
        when(models.requireCapturePrintConnection("org")).thenReturn(image26);
        var changed = ProductMainImageStylePolicyTest.analysis();
        changed.put("prompt","New current layout with {{product}}");
        slot.put("analysis",changed);
        assertEquals(0,service.progress(workflow).processedImages());
        assertThrows(com.yingdao.aicommerce.common.exception.BusinessException.class, () -> service.ensureReady(workflow,capture));
        var arguments = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(db).update(contains("INSERT IGNORE INTO product_main_image_jobs"), arguments.capture());
        assertEquals("source", arguments.getValue()[5]);
        assertEquals(image26.id(), arguments.getValue()[9]);
        verifyNoInteractions(gateway, images, downloader);
    }
    @Test void uncertainSubmissionReadsOriginalOperationAndNeverRegenerates() {
        job.put("status","SUBMITTING");
        job.put("updated_at",java.sql.Timestamp.from(java.time.Instant.now()));
        when(gateway.operation((String)job.get("id"))).thenReturn(new CommerceDesignImageGateway.Operation("RUNNING",true,0,null,null));
        assertFalse(service.ensureReady(workflow,capture));
        verify(gateway).operation((String)job.get("id"));
        verifyNoMoreInteractions(gateway);
    }
    @Test void cachedProviderResponseRecoversWithTheOriginalOperationAndReferences() {
        job.put("status","SUBMITTING");
        var model = configuredModel();
        var response = new CommerceDesignImageGateway.Response(null,
                new CommerceDesignImageGateway.PendingResult("https://result.invalid/image.png","image/png","model","edit",null));
        when(gateway.operation((String)job.get("id"))).thenReturn(new CommerceDesignImageGateway.Operation(
                "RECOVERABLE",false,0,null,Map.of("savedResponseAvailable",true)));
        when(db.update(contains("recovery_count=recovery_count+1"),eq(job.get("id")),eq(0),eq(0))).thenReturn(1);
        when(gateway.generateMainImagePoster(eq("Prompt"),eq((String)job.get("id")),eq(model),anyList(),eq("1024x1024"))).thenReturn(response);
        assertFalse(service.ensureReady(workflow,capture));
        verify(gateway).generateMainImagePoster(eq("Prompt"),eq((String)job.get("id")),eq(model),argThat(refs -> refs.size()==2),eq("1024x1024"));
        verify(db).update(contains("SET status='RESULT_RECEIVED'"),eq(json.writeValueAsString(response)),eq(job.get("id")),eq(0));
        verify(archive).read("org","source");verify(archive).read("org","reference");
    }
    @Test void recoveryWithoutCachedResponseNeverSubmitsAgain() {
        job.put("status","SUBMITTING");
        when(gateway.operation((String)job.get("id"))).thenReturn(new CommerceDesignImageGateway.Operation(
                "RECOVERABLE",false,0,null,Map.of("savedResponseAvailable",false)));
        assertFalse(service.ensureReady(workflow,capture));
        verify(gateway).operation((String)job.get("id"));
        verifyNoMoreInteractions(gateway);
        verifyNoInteractions(models,archive);
    }
    @Test void savedResponseRecoveryIsBoundedAcrossWorkerClaims() {
        job.put("status","SUBMITTING");job.put("recovery_count",3);
        when(gateway.operation((String)job.get("id"))).thenReturn(new CommerceDesignImageGateway.Operation(
                "RECOVERABLE",false,0,null,Map.of("savedResponseAvailable",true)));
        assertThrows(com.yingdao.aicommerce.common.exception.BusinessException.class,()->service.ensureReady(workflow,capture));
        verify(db).update(contains("SET status='FAILED'"),contains("连续3次"),eq(job.get("id")));
        verify(gateway).operation((String)job.get("id"));
        verifyNoMoreInteractions(gateway);
    }
    @Test void preparedLegacyPosterUsesImage26AndReturnsToQueueWhenConfirmedUnsent() {
        job.put("status","PREPARED");
        var image26 = image26();
        when(models.requireCapturePrintConnection("org")).thenReturn(image26);
        when(db.update(contains("SET status='SUBMITTING'"),eq(image26.id()),eq(job.get("id")),eq(0))).thenReturn(1);
        when(gateway.generateMainImagePoster(anyString(),anyString(),any(),anyList(),anyString()))
                .thenThrow(new ImageGenerationNotSentException(new IllegalStateException("pool busy")));
        var failure = assertThrows(com.yingdao.aicommerce.common.exception.BusinessException.class,
                ()->service.ensureReady(workflow,capture));
        assertEquals(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,failure.getStatus());
        verify(gateway).generateMainImagePoster(eq("Prompt"),eq((String)job.get("id")),eq(image26),anyList(),eq("1024x1024"));
        verify(models,never()).commerceMockupConnectionById(anyString(),anyString());
        verify(db).update(contains("SET status='PREPARED'"),eq(job.get("id")),eq(0));
    }
    @Test void savedOutputBecomesReadyWithoutVisualReviewOrAnotherModelCall() {
        job.put("status","RESULT_RECEIVED");
        assertFalse(service.ensureReady(workflow,capture));
        verify(db).update(contains("SET status='READY',review_json=NULL"),eq(job.get("id")),eq(0),eq("output"));
        verify(archive).read("org","output");
        verifyNoMoreInteractions(archive);
        verifyNoInteractions(gateway,models,downloader);
        verify(db,never()).update(contains("history_json"),any(Object[].class));
    }
    @Test void legacyFailedReviewDoesNotGateSavedOutputOrScheduleCorrection() {
        job.put("status","RESULT_RECEIVED");
        job.put("review_json","{\"textSafe\":false,\"reason\":\"Reference size values\"}");
        assertFalse(service.ensureReady(workflow,capture));
        verify(db).update(contains("SET status='READY',review_json=NULL"),eq(job.get("id")),eq(0),eq("output"));
        verify(db,never()).update(contains("SET status='PREPARED'"),any(Object[].class));
        verify(db,never()).update(contains("SET status='FAILED'"),any(Object[].class));
        verifyNoInteractions(gateway,models,downloader);
    }
    @Test void alreadyGeneratedLegacyCorrectionFinishesWithoutAnotherReviewOrRedraw() {
        job.put("status","RESULT_RECEIVED");job.put("attempt_count",1);
        job.put("review_json","{\"textSafe\":false,\"reason\":\"Reference size values\"}");
        job.put("history_json","{\"result\":\"previous paid output\"}");
        assertFalse(service.ensureReady(workflow,capture));
        verify(db).update(contains("SET status='READY',review_json=NULL"),eq(job.get("id")),eq(1),eq("output"));
        verify(db,never()).update(contains("history_json"),any(Object[].class));
        verifyNoInteractions(gateway,models,downloader);
    }
    @Test void missingArchivedOutputDoesNotBecomeReadyOrTriggerGeneration() {
        job.put("status","RESULT_RECEIVED");
        when(archive.read("org","output")).thenThrow(new IllegalStateException("Missing file"));
        assertThrows(IllegalStateException.class,()->service.ensureReady(workflow,capture));
        verify(db,never()).update(contains("SET status='READY'"),any(Object[].class));
        verifyNoInteractions(gateway,models,downloader);
    }
    @Test void inlineOutputIsStoredByteForByteAndReadyInTheSameWorkerClaim() throws Exception {
        byte[] bytes = outputImage();
        job.put("status","RESULT_RECEIVED");job.remove("storage_key");
        job.put("result_json",json.writeValueAsString(new CommerceDesignImageGateway.Response(
                new CommerceDesignImageGateway.Artifact(Base64.getEncoder().encodeToString(bytes),"image/png","model","edit","unchanged"),
                null)));
        when(archive.store(eq("org"),any(byte[].class))).thenReturn(new CommerceImageArchive.Archived("saved","hash","image/png",bytes.length));
        assertFalse(service.ensureReady(workflow,capture));
        verify(archive).store(eq("org"),aryEq(bytes));
        var order=inOrder(db);
        order.verify(db).update(contains("SET storage_key=?"),eq("saved"),eq(job.get("id")),eq(0));
        order.verify(db).update(contains("SET status='READY',review_json=NULL"),eq(job.get("id")),eq(0),eq("saved"));
        verifyNoInteractions(gateway,models,downloader);
    }
    @Test void downloadedOutputIsReturnedWithoutEditingOrAdditionalModelCalls() throws Exception {
        byte[] bytes=outputImage();
        job.put("status","RESULT_RECEIVED");job.remove("storage_key");
        job.put("result_json",json.writeValueAsString(new CommerceDesignImageGateway.Response(null,
                new CommerceDesignImageGateway.PendingResult("https://result.invalid/image.png","image/png","model","edit","unchanged"))));
        when(downloader.download("https://result.invalid/image.png"))
                .thenReturn(new MarketplaceImageDownloader.ImageBinary(bytes,"image/png","png"));
        when(archive.store(eq("org"),any(byte[].class))).thenReturn(new CommerceImageArchive.Archived("saved","hash","image/png",bytes.length));
        assertFalse(service.ensureReady(workflow,capture));
        verify(archive).store(eq("org"),aryEq(bytes));
        verify(db).update(contains("SET status='READY',review_json=NULL"),eq(job.get("id")),eq(0),eq("saved"));
        verifyNoInteractions(gateway,models);
    }
    @Test void unreadableImageBytesStillCannotBeMarkedReady() {
        job.put("status","RESULT_RECEIVED");job.remove("storage_key");
        job.put("result_json",json.writeValueAsString(new CommerceDesignImageGateway.Response(
                new CommerceDesignImageGateway.Artifact("aW1hZ2U=","image/png","model","edit",null),null)));
        assertThrows(com.yingdao.aicommerce.common.exception.BusinessException.class,()->service.ensureReady(workflow,capture));
        verify(db).update(contains("SET status='FAILED'"),contains("无法解码"),eq(job.get("id")));
        verify(db,never()).update(contains("SET status='READY'"),any(Object[].class));
        verifyNoInteractions(archive,gateway,models,downloader);
    }
    @Test void progressIncludesEverySlotInOrderAndDoesNotCallModels() {
        var second = new LinkedHashMap<>(slot);
        second.put("imageId", "second");
        when(templates.current(templateId,"org")).thenReturn(Map.of("name","Two","images",List.of(slot,second)));
        job.put("status","SUBMITTING");
        job.put("updated_at",java.sql.Timestamp.from(java.time.Instant.now().minusSeconds(42)));
        var progress = service.progress(workflow);
        assertEquals(2,progress.totalImages());
        assertEquals(0,progress.processedImages());
        assertTrue(progress.imageUrls().isEmpty());
        assertEquals("GENERATING",progress.images().getFirst().stage());
        assertTrue(progress.images().getFirst().elapsedSeconds() >= 42);
        assertNull(progress.images().getFirst().imageUrl());
        assertEquals(1,progress.images().getLast().index());
        assertEquals("WAITING",progress.images().getLast().stage());
        assertNull(progress.images().getLast().elapsedSeconds());
        verifyNoInteractions(gateway,models,archive,downloader);
        verify(db,never()).update(anyString(),any(Object[].class));
    }
    @Test void progressKeepsOriginalsAndSavesReceivedOutputWithoutReviewStages() {
        slot.put("analysis",ProductMainImageStylePolicyTest.originalAnalysis());
        job.put("template_fingerprint",ProductMainImageStylePolicy.fingerprint(slot,json));
        assertEquals("PRESERVED",service.progress(workflow).images().getFirst().stage());
        assertEquals("PRESERVE_ORIGINAL",service.progress(workflow).images().getFirst().mode());
        slot.put("analysis",ProductMainImageStylePolicyTest.analysis());
        job.put("template_fingerprint",ProductMainImageStylePolicy.fingerprint(slot,json));
        job.put("status","PREPARED");job.put("attempt_count",1);
        assertEquals("QUEUED",service.progress(workflow).images().getFirst().stage());
        job.put("status","RESULT_RECEIVED");
        assertEquals("SAVING",service.progress(workflow).images().getFirst().stage());
        job.put("review_json","{\"progress\":{\"stage\":\"MODEL_STREAMING\",\"elapsedSeconds\":12,\"outputCharacters\":345},\"secret\":\"not exposed\"}");
        var image=service.progress(workflow).images().getFirst();
        assertEquals("SAVING",image.stage());
        assertNull(image.elapsedSeconds());
        assertEquals(0,image.outputCharacters());
        assertFalse(json.writeValueAsString(image).contains("secret"));
        job.remove("review_json");job.remove("storage_key");
        assertEquals("SAVING",service.progress(workflow).images().getFirst().stage());
    }
    @Test void terminalWorkflowStopsUnfinishedProgressWithoutHidingReadyImages() {
        when(workflow.getStatus()).thenReturn("FAILED");
        when(workflow.getErrorMessage()).thenReturn("Review timed out");
        assertEquals("READY",service.progress(workflow).images().getFirst().stage());
        job.put("status","RESULT_RECEIVED");
        var image=service.progress(workflow).images().getFirst();
        assertEquals("STOPPED",image.stage());
        assertEquals("Review timed out",image.errorMessage());
        assertNull(image.imageUrl());
        job.put("status","FAILED");job.put("error_message","Wrong product");
        assertEquals("FAILED",service.progress(workflow).images().getFirst().stage());
        assertEquals("Wrong product",service.progress(workflow).images().getFirst().errorMessage());
    }
    @Test void changedTemplateNeverShowsStaleSlotProgressOrOutput() {
        slot.put("imageId","changed-image");
        var image=service.progress(workflow).images().getFirst();
        assertEquals("WAITING",image.stage());
        assertNull(image.imageUrl());
        assertEquals(0,service.progress(workflow).processedImages());
    }
    private static byte[] outputImage() throws Exception {
        var output=new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(128,128,java.awt.image.BufferedImage.TYPE_INT_RGB),"png",output);
        return output.toByteArray();
    }
    private ModelConfigService.RuntimeModelConnection configuredModel() {
        var model = new ModelConfigService.RuntimeModelConnection("model","https://unit.invalid","image-model","OPENAI_COMPATIBLE","CUSTOM","test-only");
        when(models.commerceMockupConnectionById("org","model")).thenReturn(Optional.of(model));
        return model;
    }
    private static ModelConfigService.RuntimeModelConnection image26() {
        return new ModelConfigService.RuntimeModelConnection("image-26","https://unit.invalid",
                "gpt-image-2.6","OPENAI_COMPATIBLE","CUSTOM","test-only");
    }
    private void stubOriginalInsert(List<Map<String,Object>> persisted) {
        when(db.update(contains("'ORIGINAL'"),any(Object[].class))).thenAnswer(call -> {
            var original = new LinkedHashMap<String,Object>();
            original.put("id",call.getArgument(1)); original.put("sort_order",call.getArgument(5));
            original.put("source_key",call.getArgument(6)); original.put("reference_key",call.getArgument(7));
            original.put("template_fingerprint",call.getArgument(8)); original.put("storage_key",call.getArgument(9));
            original.put("review_json",call.getArgument(10)); original.put("status","READY"); original.put("model_config_id","");
            persisted.addFirst(original);
            return 1;
        });
    }
}
