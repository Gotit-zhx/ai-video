package com.yingdao.aicommerce.product.application;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.ops.MaintenanceGate;
import com.yingdao.aicommerce.product.config.ProductPublishWorkflowConfig;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import com.yingdao.aicommerce.product.domain.ProductPublishWorkflow;
import com.yingdao.aicommerce.product.mapper.ProductCaptureImageMapper;
import com.yingdao.aicommerce.saas.application.ModelConfigService;
import com.yingdao.aicommerce.shop.infrastructure.MarketplaceImageDownloader;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** Each slot and paid attempt is durable; original capture images are never mutated. */
@Service
public class ProductMainImageStyleService {
    static final String PRINT_COMPOSITION = ProductPrintImagePlan.MOCKUP;
    static final String PRINT_COMPOSITION_PROMPT =
            "把这张已排版的商品参考图合成为一张干净的电商主图。参考图中的商品是唯一主体，保持品类、剪裁、颜色、角度、画幅和背景。严格保留现有印花的文字、图案、配色、尺寸、位置和朝向，让印花沿衣物自然光影贴合材质。输出一张完整的成品商品图，禁止添加其他颜色、文字、水印、道具或多视图。";
    private final JdbcTemplate db;
    private final ProductCaptureImageMapper images;
    private final CommerceImageArchive archive;
    private final MarketplaceImageDownloader downloader;
    private final CommerceDesignImageGateway gateway;
    private final ModelConfigService models;
    private final ObjectMapper json;
    private final ProductMainImageTemplateService templates;
    private final Executor printImageExecutor;
    private final Set<String> activePrintJobs = ConcurrentHashMap.newKeySet();

    public record Progress(String templateName, int totalImages, int processedImages, List<String> imageUrls,
                           List<ImageProgress> images) {}
    public record ImageProgress(int index, String status, String stage, String mode, int attempt,
                                Long elapsedSeconds, int outputCharacters, String errorMessage, String imageUrl, String label) {}

    public ProductMainImageStyleService(JdbcTemplate db, ProductCaptureImageMapper images, CommerceImageArchive archive,
            MarketplaceImageDownloader downloader, CommerceDesignImageGateway gateway,
            ModelConfigService models, ObjectMapper json, ProductMainImageTemplateService templates,
            @Qualifier("productPrintImageExecutor") Executor printImageExecutor) {
        this.db = db; this.images = images; this.archive = archive; this.downloader = downloader;
        this.gateway = gateway; this.models = models; this.json = json; this.templates = templates;
        this.printImageExecutor = printImageExecutor;
    }

    public boolean selected(ProductPublishWorkflow workflow) {
        var request = request(workflow);
        return ProductMainImageStylePolicy.templateId(request) != null || directPrint(request);
    }

    public Progress progress(ProductPublishWorkflow workflow) {
        if (!selected(workflow)) return null;
        if (directPrint(request(workflow))) {
            var plan = ProductPrintImagePlan.read(request(workflow), json);
            if (plan != null) {
                var work = plan.work();
                var jobs = printJobs(workflow, work, false);
                var visible = new ArrayList<>(jobs.subList(0, plan.slots().size()));
                for (var pair : work.pairs()) {
                    var current = visible.get(pair.output());
                    if (current != null && "READY".equals(current.get("status"))) continue;
                    var front = jobs.get(pair.front());
                    var back = jobs.get(pair.back());
                    var face = java.util.stream.Stream.of(front, back).filter(Objects::nonNull)
                            .filter(row -> !"READY".equals(row.get("status")))
                            .min(Comparator.comparingInt(row -> switch (Objects.toString(row.get("status"))) {
                                case "FAILED" -> 0;
                                case "SUBMITTING", "RESULT_RECEIVED" -> 1;
                                default -> 2;
                            })).orElse(null);
                    if (face != null) visible.set(pair.output(), face);
                }
                var images = new ArrayList<ImageProgress>();
                for (int index = 0; index < plan.slots().size(); index++) {
                    var slot = plan.slots().get(index);
                    images.add(imageProgress(index, visible.get(index), slot.original(), workflow, slot.label()));
                }
                var urls = images.stream().map(ImageProgress::imageUrl).filter(Objects::nonNull).toList();
                return new Progress(plan.name(), images.size(), urls.size(), urls, List.copyOf(images));
            }
            var image = imageProgress(0, printJob(workflow), false, workflow, null);
            var urls = image.imageUrl() == null ? List.<String>of() : List.of(image.imageUrl());
            return new Progress("GPT Image 2.6 合成", 1, urls.size(), urls, List.of(image));
        }
        Map<String, Object> template;
        try { template = current(workflow); }
        catch (BusinessException unavailable) { return new Progress("模板不可用", 0, 0, List.of(), List.of()); }
        var slots = slots(template);
        var jobs = currentJobs(workflow, slots);
        var progress = new ArrayList<ImageProgress>();
        for (int index = 0; index < slots.size(); index++) {
            int position = index;
            var job = jobs.stream().filter(row -> ((Number) row.get("sort_order")).intValue() == position).findFirst().orElse(null);
            var analysis = json.convertValue(slots.get(index).get("analysis"), new TypeReference<Map<String, Object>>() {});
            progress.add(imageProgress(index, job, ProductMainImageStylePolicy.preservesOriginal(analysis), workflow, null));
        }
        var ready = progress.stream().filter(image -> "READY".equals(image.status())).toList();
        return new Progress(Objects.toString(template.get("name"), ""), slots.size(), ready.size(),
                ready.stream().map(ImageProgress::imageUrl).toList(), List.copyOf(progress));
    }

    private ImageProgress imageProgress(int index, Map<String, Object> job, boolean original, ProductPublishWorkflow workflow, String label) {
        String status = job == null ? "WAITING" : Objects.toString(job.get("status"), "WAITING");
        int attempt = job == null ? 0 : boundedNumber(job.get("attempt_count"), 1);
        String stage = switch (status) {
            case "PREPARED" -> "QUEUED";
            case "SUBMITTING" -> "GENERATING";
            case "RESULT_RECEIVED" -> "SAVING";
            case "READY" -> original ? "PRESERVED" : "READY";
            case "FAILED" -> "FAILED";
            default -> "WAITING";
        };
        Long elapsed = null;
        if ("SUBMITTING".equals(status)) {
            Instant updated = jobInstant(job.get("updated_at"));
            if (updated != null) elapsed = Math.max(0, java.time.Duration.between(updated, Instant.now()).getSeconds());
        }
        String error = job == null ? null : (String) job.get("error_message");
        if ("FAILED".equals(workflow.getStatus()) && !"READY".equals(status)) {
            stage = "FAILED".equals(status) ? "FAILED" : "STOPPED";
            if (error == null && Set.of("SUBMITTING", "RESULT_RECEIVED", "FAILED").contains(status)) error = workflow.getErrorMessage();
        }
        return new ImageProgress(index, status, stage, original ? ProductMainImageStylePolicy.PRESERVE_ORIGINAL : "REPLACE_PRODUCT",
                attempt, elapsed, 0, error, "READY".equals(status) ? "/api/v1/product-main-image-results/" + job.get("id") : null, label);
    }

    /** Release the workflow claim between bounded batches of durable image jobs. */
    public boolean ensureReady(ProductPublishWorkflow workflow, ProductCapture capture) {
        if (!selected(workflow)) return true;
        if (directPrint(request(workflow))) {
            var plan = ProductPrintImagePlan.read(request(workflow), json);
            if (plan != null) {
                var work = plan.work();
                var jobs = printJobs(workflow, work, true);
                if (jobs.contains(null)) {
                    preparePrintPlan(workflow, capture, work, jobs);
                    jobs = printJobs(workflow, work, true);
                }
                if (jobs.contains(null)) throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "图片合成任务尚未完整保存");
                boolean joined = false;
                for (var pair : work.pairs()) {
                    var output = jobs.get(pair.output());
                    boolean facesReady = "READY".equals(jobs.get(pair.front()).get("status"))
                            && "READY".equals(jobs.get(pair.back()).get("status"));
                    if ("FAILED".equals(output.get("status")) && !(facesReady && oldBackdropRejection(output)))
                        throw conflict((String)output.get("error_message"));
                    if (!"READY".equals(output.get("status")) && facesReady) {
                        finishColorPair(workflow.getOrganizationId(), output, jobs.get(pair.front()), jobs.get(pair.back()));
                        joined = true;
                    }
                }
                boolean allGenerated = processPrintJobs(workflow, jobs.stream()
                        .filter(job -> !ProductPrintImagePlan.colorPair(job.get("size"))).toList());
                return allGenerated && !joined;
            }
            var job = printJob(workflow);
            if (job == null) {
                preparePrint(workflow, capture);
                job = printJob(workflow);
            }
            if (job == null) throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "图片合成任务尚未保存");
            return "READY".equals(job.get("status")) || processJob(workflow, job);
        }
        var slots = slots(current(workflow));
        prepare(workflow, capture, slots);
        var currentJobs = currentJobs(workflow, slots);
        if (currentJobs.size() != slots.size()) throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "风格主图任务尚未完整保存");
        var pending = currentJobs.stream().filter(job -> !"READY".equals(job.get("status"))).findFirst();
        if (pending.isEmpty()) return true;
        return processJob(workflow, pending.get());
    }

    // Both paid faces already exist. Only the previous compositor's unsupported-background
    // outcomes are safe to revisit when the same frozen plan is explicitly retried.
    private static boolean oldBackdropRejection(Map<String,Object> output) {
        return ProductPrintImagePlan.PAIRED_COLOR.equals(output.get("size")) && Set.of(
                "正反面规格图未通过平铺检查：规格图缺少单件衣服的透明背景",
                "正反面规格图未通过平铺检查：规格图含不透明背景或衣物边缘不完整"
        ).contains(Objects.toString(output.get("error_message"), ""));
    }

    private void finishColorPair(String org, Map<String, Object> output, Map<String, Object> front, Map<String, Object> back) {
        byte[] left = Base64.getDecoder().decode(archive.read(org, (String) front.get("storage_key")).dataBase64());
        byte[] right = Base64.getDecoder().decode(archive.read(org, (String) back.get("storage_key")).dataBase64());
        byte[] sheet;
        if (ProductPrintImagePlan.PAIRED_COLOR.equals(output.get("size"))) {
            try {
                if (Objects.equals(front.get("storage_key"), front.get("source_key"))
                        || Objects.equals(back.get("storage_key"), back.get("source_key")))
                    throw new IllegalArgumentException("图片模型原样返回了排版参考图");
                for (var face : List.of(front, back)) {
                    if (ProductPrintImagePlan.FLATLAY_ART.equals(face.get("size"))
                            && Objects.equals(face.get("storage_key"), face.get("reference_key")))
                        throw new IllegalArgumentException("图片模型原样返回了印花原稿");
                }
                sheet = ProductPrintFaceSheet.composeGarments(left, right);
            } catch (IllegalArgumentException invalid) {
                String reason = "正反面规格图未通过平铺检查：" + invalid.getMessage();
                fail((String)output.get("id"), reason);
                throw conflict(reason);
            }
        } else {
            sheet = ProductPrintFaceSheet.compose(left, right);
        }
        var combined = archive.store(org, sheet);
        db.update("""
                UPDATE product_main_image_jobs SET status='READY',storage_key=?,error_message=NULL,updated_at=NOW(6)
                WHERE id=? AND organization_id=? AND status=?
                """, combined.storageKey(), output.get("id"), org, output.get("status"));
    }

    private boolean processPrintJobs(ProductPublishWorkflow workflow, List<Map<String, Object>> jobs) {
        var pending = jobs.stream().filter(job -> !"READY".equals(job.get("status"))).toList();
        if (pending.isEmpty()) return true;
        for (var job : pending) {
            if ("FAILED".equals(job.get("status")))
                throw conflict(Objects.toString(job.get("error_message"), "风格主图生成失败"));
        }

        // Reserve this batch's capacity for unresolved model calls before starting another paid slot.
        var batch = pending.stream().sorted(Comparator.comparingInt(job -> switch ((String) job.get("status")) {
            case "SUBMITTING" -> 0;
            case "RESULT_RECEIVED" -> 1;
            default -> 2;
        })).limit(ProductPublishWorkflowConfig.PRINT_IMAGE_CONCURRENCY).toList();
        var started = new ArrayList<CompletableFuture<Void>>();
        for (var job : batch) {
            if (MaintenanceGate.instance().closed()) break;
            String id = (String) job.get("id");
            // Shop workflows can share the same image plan and its job IDs.
            if (!activePrintJobs.add(id)) continue;
            try {
                started.add(CompletableFuture.runAsync(() -> {
                    try { processJob(workflow, job); }
                    finally { activePrintJobs.remove(id); }
                }, printImageExecutor));
            } catch (RejectedExecutionException busy) {
                activePrintJobs.remove(id);
                break;
            }
        }
        try {
            CompletableFuture.allOf(started.toArray(CompletableFuture<?>[]::new)).join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            throw failure;
        }
        return false;
    }

    private boolean processJob(ProductPublishWorkflow workflow, Map<String, Object> job) {
        String id = (String) job.get("id"), org = workflow.getOrganizationId();
        String status = (String) job.get("status");
        int attempt = ((Number) job.get("attempt_count")).intValue();
        String attemptId = id + (attempt == 0 ? "" : "_r" + attempt);
        if ("FAILED".equals(status)) throw conflict(Objects.toString(job.get("error_message"), "风格主图生成失败"));
        if ("PREPARED".equals(status)) {
            boolean print = Objects.toString(job.get("size"), "").startsWith(ProductPrintImagePlan.POSTER_PREFIX);
            var model = print ? jobModel(org, job) : models.requireCapturePrintConnection(org);
            var references = jobReferences(org, job);
            if (db.update("""
                    UPDATE product_main_image_jobs SET status='SUBMITTING',model_config_id=?,updated_at=NOW(6)
                    WHERE id=? AND status='PREPARED' AND attempt_count=?
                    """, model.id(), id, attempt) != 1) return false;
            try {
                var result = generate(job, attemptId, model, references);
                if (result == null) return false;
                received(id, attempt, result);
            } catch (CommerceImageRejectedException rejected) {
                String message = "图片模型拒绝本次生成：" + rejected.getMessage();
                fail(id, message);
                throw conflict(message);
            } catch (ImageGenerationNotSentException notSent) {
                db.update("UPDATE product_main_image_jobs SET status='PREPARED',updated_at=NOW(6) WHERE id=? AND status='SUBMITTING' AND attempt_count=?", id, attempt);
                throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, notSent.getMessage());
            } catch (RuntimeException uncertain) {
                // The next claim reads the original runtime operation. Never submit a new paid call on timeout.
                return false;
            }
            return false;
        }
        if ("SUBMITTING".equals(status)) {
            var operation = gateway.operation(attemptId);
            if (operation != null && "COMPLETED".equals(operation.status()) && operation.response() != null) {
                received(id, attempt, operation.response());
            } else if (operation != null && "RECOVERABLE".equals(operation.status()) && operation.error() != null
                    && Boolean.TRUE.equals(operation.error().get("savedResponseAvailable"))) {
                recoverSavedResponse(job, org, attemptId, attempt);
            } else if (operation != null && "FAILED".equals(operation.status())) {
                fail(id, "图片服务确认风格主图生成失败，尚未上传");
                throw conflict("图片服务确认风格主图生成失败，尚未上传");
            } else if (expired(job)) {
                fail(id, "风格主图结果超过30分钟未确认，已停止重复调用，请核查模型任务");
                throw conflict("风格主图结果超过30分钟未确认，已停止重复调用");
            }
            return false;
        }
        if (!"RESULT_RECEIVED".equals(status)) throw conflict("风格主图任务状态无效");
        String storageKey = (String) job.get("storage_key");
        if (storageKey == null) {
            var result = json.readValue((String) job.get("result_json"), CommerceDesignImageGateway.Response.class);
            byte[] bytes;
            if (result.artifact() != null && result.artifact().dataBase64() != null) {
                if (result.artifact().dataBase64().length() > 11_184_812) throw conflict("风格主图超过8MiB");
                bytes = Base64.getDecoder().decode(result.artifact().dataBase64());
            } else if (result.result() != null && result.result().url() != null) {
                bytes = downloader.download(result.result().url()).bytes();
            } else {
                fail(id, "图片模型没有返回可用图片");
                throw conflict("图片模型没有返回可用图片");
            }
            try { ProductMainImageTemplateService.dimensions(bytes); }
            catch (Exception invalid) { fail(id, "模型返回的主图无法解码"); throw conflict("模型返回的主图无法解码"); }
            storageKey = archive.store(org, bytes).storageKey();
            db.update("UPDATE product_main_image_jobs SET storage_key=?,updated_at=NOW(6) WHERE id=? AND attempt_count=? AND status='RESULT_RECEIVED'", storageKey, id, attempt);
        } else {
            // A saved result can resume without another model call or another download.
            archive.read(org, storageKey);
        }
        // Return the model's archived bytes as-is. No AI review or automatic redraw.
        db.update("""
                UPDATE product_main_image_jobs SET status='READY',review_json=NULL,error_message=NULL,updated_at=NOW(6)
                WHERE id=? AND status='RESULT_RECEIVED' AND attempt_count=? AND storage_key=?
                """, id, attempt, storageKey);
        return false;
    }

    private void recoverSavedResponse(Map<String, Object> job, String org, String attemptId, int attempt) {
        String id = (String) job.get("id");
        int count = ((Number) job.getOrDefault("recovery_count", 0)).intValue();
        if (count >= 3) {
            fail(id, "原风格主图结果恢复连续3次失败，已保留原任务，未重复生图");
            throw conflict("原风格主图结果恢复连续3次失败，已保留原任务，未重复生图");
        }
        var model = jobModel(org, job);
        var references = jobReferences(org, job);
        if (db.update("""
                UPDATE product_main_image_jobs SET recovery_count=recovery_count+1,updated_at=NOW(6)
                WHERE id=? AND status='SUBMITTING' AND attempt_count=? AND recovery_count=?
                """, id, attempt, count) != 1) return;
        // Only a confirmed cached response permits replay. The same operation ID retains its input fingerprint.
        try {
            var result = generate(job, attemptId, model, references);
            if (result == null) throw new IllegalStateException("原图片结果暂不可读");
            received(id, attempt, result);
        } catch (RuntimeException failure) {
            throw new BusinessException(HttpStatus.BAD_GATEWAY, "原风格主图结果已缓存，正在恢复读取（" + (count + 1) + "/3）");
        }
    }

    private static boolean directPrint(Map<String, Object> request) {
        return ProductPrintProductionService.directListing(request) && "LIVE".equals(request.get("executionMode"));
    }

    static String printCompositionId(String organization, String capture) {
        return UUID.nameUUIDFromBytes((PRINT_COMPOSITION + ":" + organization + ":" + capture)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    private Map<String, Object> printJob(ProductPublishWorkflow workflow) {
        var rows = db.queryForList("SELECT * FROM product_main_image_jobs WHERE id=? AND organization_id=? AND capture_id=? AND size=?",
                printCompositionId(workflow.getOrganizationId(), workflow.getCaptureId()),
                workflow.getOrganizationId(), workflow.getCaptureId(), PRINT_COMPOSITION);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private List<Map<String, Object>> printJobs(ProductPublishWorkflow workflow, ProductPrintImagePlan.Work work, boolean processing) {
        var ids = new ArrayList<String>();
        for (int index = 0; index < work.slots().size(); index++) {
            ids.add(work.slots().get(index).jobId(workflow.getOrganizationId(), workflow.getCaptureId(), index, json));
        }
        var parameters = new ArrayList<Object>();
        parameters.add(workflow.getOrganizationId());
        parameters.add(workflow.getCaptureId());
        parameters.addAll(ids);
        var rows = db.queryForList("SELECT id,sort_order,source_key,reference_key,prompt,size,model_config_id,"
                + "attempt_count,recovery_count,status,storage_key,error_message,updated_at"
                + (processing ? ",CASE WHEN status='RESULT_RECEIVED' AND storage_key IS NULL THEN result_json END AS result_json" : "")
                + " FROM product_main_image_jobs WHERE organization_id=? AND capture_id=? AND id IN ("
                + String.join(",", Collections.nCopies(ids.size(), "?")) + ")", parameters.toArray());
        var byId = new HashMap<Object, Map<String, Object>>();
        rows.forEach(row -> byId.put(row.get("id"), row));
        return ids.stream().map(byId::get).toList();
    }

    private void preparePrintPlan(ProductPublishWorkflow workflow, ProductCapture capture, ProductPrintImagePlan.Work work,
                                  List<Map<String, Object>> jobs) {
        String org = workflow.getOrganizationId();
        boolean generate = work.slots().stream().anyMatch(slot -> !slot.original());
        var compositions = ProductPrintProductionService.PrintComposition.read(capture, json);
        var sideLayouts = ProductPrintProductionService.PrintSideLayout.read(capture, json);
        boolean needsComposition = !compositions.isEmpty() || !sideLayouts.isEmpty()
                || work.slots().stream().anyMatch(slot -> !slot.original() && !slot.blankBack());
        String source = needsComposition ? printGuide(workflow, capture, compositions) : null;
        var sources = compositions.stream().map(ProductPrintProductionService.PrintComposition::storageKey)
                .collect(java.util.stream.Collectors.toSet());
        for (var layout : sideLayouts) {
            if (layout.backResultId() == null) continue;
            boolean matches = compositions.isEmpty() ? Objects.equals(source, layout.pairedStorageKey())
                    : compositions.stream().anyMatch(comp -> comp.style().id().equals(layout.variantId())
                            && comp.storageKey().equals(layout.pairedStorageKey()));
            if (!matches) throw conflict("正反面排版与当前商品不一致，请重新套版");
            sources.add(layout.frontStorageKey());
            sources.add(layout.backStorageKey());
            sources.add(layout.pairedStorageKey());
        }
        String modelId = generate ? models.requireCapturePrintConnection(org).id() : "";
        for (int index = 0; index < work.slots().size(); index++) {
            if (jobs.get(index) != null) continue;
            var slot = work.slots().get(index);
            String garment = source;
            if (slot.blankBack()) {
                // Both inputs are immutable, organization-scoped originals. Never send the composed front to this job.
                garment = slot.sourceKey();
                archive.read(org, garment);
            } else if (slot.sourceKey() != null) {
                if (!sources.contains(slot.sourceKey())) throw conflict("上架图片与已确认的版型不一致，请重新套版");
                garment = slot.sourceKey();
            }
            String reference = slot.referenceKey() == null ? garment : slot.referenceKey();
            if (ProductPrintImagePlan.colorPair(slot.size()) && sideLayouts.stream().noneMatch(
                    side -> Objects.equals(side.frontStorageKey(), slot.sourceKey()) && Objects.equals(side.backStorageKey(), reference)))
                throw conflict("规格图正反面与已确认的版型不一致，请重新套版");
            if (slot.original()) archive.read(org, reference);
            db.update("""
                    INSERT IGNORE INTO product_main_image_jobs(id,organization_id,workflow_id,capture_id,sort_order,
                    source_key,reference_key,prompt,size,model_config_id,template_fingerprint,status,storage_key,updated_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,NOW(6))
                    """, slot.jobId(org, capture.getId(), index, json), org, workflow.getId(), capture.getId(), index,
                    slot.original() ? reference : garment, reference, slot.prompt(), slot.size(),
                    slot.original() ? "" : modelId, slot.fingerprint(json), slot.original() ? "READY" : "PREPARED",
                    slot.original() ? reference : null);
        }
    }

    private String printGuide(ProductPublishWorkflow workflow, ProductCapture capture,
                              List<ProductPrintProductionService.PrintComposition> compositions) {
        String org = workflow.getOrganizationId();
        if (!org.equals(capture.getOrganizationId()) || ProductPrintProductionService.templateId(capture, json).isEmpty())
            throw conflict("当前商品没有已确认的印花套版");
        var mains = images.selectList(new LambdaQueryWrapper<ProductCaptureImage>()
                .eq(ProductCaptureImage::getOrganizationId, org).eq(ProductCaptureImage::getCaptureId, capture.getId())
                .eq(ProductCaptureImage::getRoleName, "MAIN").orderByAsc(ProductCaptureImage::getSortOrder));
        if (mains.isEmpty()) throw conflict("商品缺少已确认的排版图");
        if (!compositions.isEmpty() && mains.size() != compositions.size()) throw conflict("商品排版图数量已变化，请重新套版");
        String source = null;
        int count = compositions.isEmpty() ? 1 : compositions.size();
        for (int i = 0; i < count; i++) {
            var main = mains.get(i);
            var data = json.readTree(Objects.toString(main.getSourceJson(), "{}"));
            String key = data.path("commerceStorageKey").asText("");
            if (!key.matches("[a-f0-9]{64}/[a-f0-9]{64}") || !(CommercePublicationDrafts.PREFIX + key).equals(main.getProcessedUrl()))
                throw conflict("商品的排版图已变化，请回到采集链接重新排版");
            if (!compositions.isEmpty()) {
                var comp = compositions.get(i);
                if (!comp.storageKey().equals(key) || !comp.style().id().equals(data.path("printVariantId").asText("")))
                    throw conflict("商品排版图与已确认的版型不一致，请重新套版");
            }
            if (i == 0) source = key;
        }
        return source;
    }

    private void preparePrint(ProductPublishWorkflow workflow, ProductCapture capture) {
        String org = workflow.getOrganizationId();
        String source = printGuide(workflow, capture, List.of());
        var model = models.requireCapturePrintConnection(org);
        db.update("""
                INSERT IGNORE INTO product_main_image_jobs(id,organization_id,workflow_id,capture_id,sort_order,
                source_key,reference_key,prompt,size,model_config_id,template_fingerprint,status,updated_at)
                VALUES(?,?,?,?,0,?,?,?,?,?,?,'PREPARED',NOW(6))
                """, printCompositionId(org, capture.getId()), org, workflow.getId(), capture.getId(), source,
                source, PRINT_COMPOSITION_PROMPT, PRINT_COMPOSITION, model.id(),
                CommerceImageArchive.sha(PRINT_COMPOSITION_PROMPT.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    private ModelConfigService.RuntimeModelConnection jobModel(String org, Map<String, Object> job) {
        String id = (String) job.get("model_config_id");
        return (Objects.toString(job.get("size"), "").startsWith(ProductPrintImagePlan.POSTER_PREFIX)
                ? models.capturePrintConnectionById(org, id) : models.commerceMockupConnectionById(org, id))
                .orElseThrow(() -> conflict("原图片模型已停用，请恢复模型配置后重试"));
    }

    private List<CommerceDesignImageGateway.Reference> jobReferences(String org, Map<String, Object> job) {
        var source = archive.read(org, (String) job.get("source_key"));
        return PRINT_COMPOSITION.equals(job.get("size")) || ProductPrintImagePlan.FLATLAY_FACE.equals(job.get("size")) ? List.of(source)
                : List.of(source, archive.read(org, (String) job.get("reference_key")));
    }

    private CommerceDesignImageGateway.Response generate(Map<String, Object> job, String attemptId,
            ModelConfigService.RuntimeModelConnection model, List<CommerceDesignImageGateway.Reference> references) {
        String prompt = (String) job.get("prompt");
        String size = (String) job.get("size");
        if (ProductPrintImagePlan.FLATLAY_ART.equals(size)) return gateway.generateSkuFlatlay(prompt, attemptId, model, references);
        if (ProductPrintImagePlan.FLATLAY_FACE.equals(size)) return gateway.generateSkuFlatlay(prompt, attemptId, model, references.getFirst());
        if (PRINT_COMPOSITION.equals(size)) return gateway.generatePrintListingMockup(prompt, attemptId, model, references.getFirst());
        if (size.startsWith(ProductPrintImagePlan.POSTER_PREFIX)) {
            ModelConfigService.requireCapturePrintModel(model);
            size = size.substring(size.startsWith(ProductPrintImagePlan.BLANK_BACK_PREFIX)
                    ? ProductPrintImagePlan.BLANK_BACK_PREFIX.length() : ProductPrintImagePlan.POSTER_PREFIX.length());
        }
        return gateway.generateMainImagePoster(prompt, attemptId, model, references, size);
    }

    private void prepare(ProductPublishWorkflow workflow, ProductCapture capture, List<Map<String, Object>> slots) {
        var existing = jobs(workflow);
        var current = currentJobs(workflow, slots);
        if (current.size() == slots.size()) return;
        String org = workflow.getOrganizationId();
        var generated = existing.stream().filter(job -> job.get("model_config_id") instanceof String id && !id.isBlank()).findFirst();
        String sourceKey = generated.map(job -> (String) job.get("source_key")).orElse(null);
        String modelId = null;
        for (int index = 0; index < slots.size(); index++) {
            var slot = slots.get(index);
            String fingerprint = ProductMainImageStylePolicy.fingerprint(slot, json);
            int slotIndex = index;
            if (current.stream().anyMatch(job -> ((Number) job.get("sort_order")).intValue() == slotIndex
                    && fingerprint.equals(job.get("template_fingerprint")))) continue;
            var analysis = json.convertValue(slot.get("analysis"), new TypeReference<Map<String, Object>>() {});
            ProductMainImageStylePolicy.validateAnalysis(analysis);
            if (ProductMainImageStylePolicy.preservesOriginal(analysis)) {
                String referenceKey = (String) slot.get("storageKey");
                archive.read(org, referenceKey);
                // Preserve the archived bytes and slot order; no model or generated-image review is involved.
                db.update("""
                        INSERT IGNORE INTO product_main_image_jobs(id,organization_id,workflow_id,capture_id,sort_order,
                        source_key,reference_key,prompt,size,model_config_id,template_fingerprint,status,storage_key,review_json,updated_at)
                        VALUES(?,?,?,?,?,?,?,'','ORIGINAL','',?,'READY',?,?,NOW(6))
                        """, UUID.randomUUID().toString(), org, workflow.getId(), capture.getId(), index,
                        referenceKey, referenceKey, fingerprint, referenceKey,
                        json.writeValueAsString(Map.of("mode", ProductMainImageStylePolicy.PRESERVE_ORIGINAL)));
                continue;
            }
            if (modelId == null) {
                modelId = models.requireCapturePrintConnection(org).id();
            }
            if (sourceKey == null) {
                var source = images.selectList(new LambdaQueryWrapper<ProductCaptureImage>()
                        .eq(ProductCaptureImage::getOrganizationId, org).eq(ProductCaptureImage::getCaptureId, capture.getId())
                        .orderByAsc(ProductCaptureImage::getSortOrder)).stream()
                        .filter(image -> !Set.of("DETAIL", "VARIANT", "SIZE_CHART").contains(Objects.toString(image.getRoleName(), "")))
                        .findFirst().orElseThrow(() -> conflict("商品缺少可供风格生成的主体图片"));
                String url = source.getProcessedUrl() == null ? source.getOriginalUrl() : source.getProcessedUrl();
                if (url == null || url.contains("dry-run")) url = source.getOriginalUrl();
                sourceKey = archive.store(org, downloader.downloadProductImage(url, source).bytes()).storageKey();
            }
            String prompt = ProductMainImageStylePolicy.prompt(Objects.toString(capture.getTitle(), ""), analysis);
            db.update("""
                    INSERT IGNORE INTO product_main_image_jobs(id,organization_id,workflow_id,capture_id,sort_order,
                    source_key,reference_key,prompt,size,model_config_id,template_fingerprint,status,updated_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,'PREPARED',NOW(6))
                    """, UUID.randomUUID().toString(), org, workflow.getId(), capture.getId(), index, sourceKey, slot.get("storageKey"),
                    prompt, ProductMainImageStylePolicy.size(((Number) slot.get("width")).intValue(), ((Number) slot.get("height")).intValue()), modelId,
                    fingerprint);
        }
    }
    private void received(String id, int attempt, CommerceDesignImageGateway.Response result) {
        db.update("UPDATE product_main_image_jobs SET status='RESULT_RECEIVED',result_json=?,updated_at=NOW(6) WHERE id=? AND attempt_count=? AND status='SUBMITTING'",
                json.writeValueAsString(result), id, attempt);
    }
    private static int boundedNumber(Object value, int maximum) {
        return value instanceof Number number ? (int) Math.max(0, Math.min(maximum, number.longValue())) : 0;
    }
    private static Instant jobInstant(Object value) {
        return value instanceof java.sql.Timestamp timestamp ? timestamp.toInstant()
                : value instanceof java.time.LocalDateTime date ? date.atZone(java.time.ZoneId.systemDefault()).toInstant()
                : value instanceof Instant instant ? instant : null;
    }
    private void fail(String id, String reason) {
        db.update("UPDATE product_main_image_jobs SET status='FAILED',error_message=?,updated_at=NOW(6) WHERE id=? AND status<>'READY'",
                reason.substring(0, Math.min(1000, reason.length())), id);
    }
    private boolean expired(Map<String, Object> job) {
        Instant instant = jobInstant(job.get("updated_at"));
        return instant != null && instant.plusSeconds(1800).isBefore(Instant.now());
    }
    private Map<String, Object> current(ProductPublishWorkflow workflow) {
        return templates.current(ProductMainImageStylePolicy.templateId(request(workflow)), workflow.getOrganizationId());
    }
    private List<Map<String, Object>> slots(Map<String, Object> template) {
        var value = template.get("images");
        if (!(value instanceof List<?> list) || list.isEmpty() || list.size() > ProductMainImageStylePolicy.MAX_IMAGES)
            throw conflict("主图模板图集数量无效");
        return json.convertValue(value, new TypeReference<List<Map<String, Object>>>() {});
    }
    private List<Map<String, Object>> jobs(ProductPublishWorkflow workflow) {
        return db.queryForList("SELECT * FROM product_main_image_jobs WHERE workflow_id=? AND organization_id=? ORDER BY sort_order",
                workflow.getId(), workflow.getOrganizationId());
    }
    private List<Map<String, Object>> currentJobs(ProductPublishWorkflow workflow, List<Map<String, Object>> slots) {
        return ProductMainImageAssets.jobsInCurrentOrder(slots, jobs(workflow), json);
    }
    private Map<String, Object> request(ProductPublishWorkflow workflow) {
        return json.readValue(workflow.getRequestJson(), new TypeReference<Map<String, Object>>() {});
    }
    private static BusinessException conflict(String message) { return new BusinessException(HttpStatus.CONFLICT, message); }
}
