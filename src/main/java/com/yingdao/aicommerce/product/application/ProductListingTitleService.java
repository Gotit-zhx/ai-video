package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.saas.application.ModelConfigService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;

@Service
public class ProductListingTitleService {
    private final ModelConfigService models;
    private final RestClient pi;
    private final ObjectMapper json;
    private final ProductListingTitleImages images;
    public ProductListingTitleService(ModelConfigService models, ObjectMapper json, ProductListingTitleImages images,
            @Value("${app.pi-runtime-url}") String url, @Value("${app.pi-runtime-token}") String token) {
        this.models = models; this.json = json; this.images = images;
        var factory = new JdkClientHttpRequestFactory();
        factory.setReadTimeout(Duration.ofSeconds(100));
        this.pi = RestClient.builder().baseUrl(url).defaultHeader("X-Internal-Token", token).requestFactory(factory).build();
    }
    public String generate(ProductCapture capture, List<ProductCaptureImage> capturedImages, String platform) {
        Map<String,Object> normalized;
        try { normalized = json.readValue(capture.getNormalizedData(), Map.class); }
        catch(Exception e) { normalized = Map.of(); }
        var facts = new LinkedHashMap<String,Object>(normalized);
        facts.put("categoryName", capture.getCategoryName());
        if (!facts.containsKey("listingTemplate") && !facts.containsKey("description")) facts.put("description", capture.getDescription());
        return request(capture.getOrganizationId(), facts, images.stored(capture,capturedImages), platform);
    }
    public String generatePrintTitle(ProductCapture capture, List<ProductCaptureImage> gallery, String platform) {
        var facts = new LinkedHashMap<String, Object>();
        facts.put("brandName", capture.getBrandName());
        facts.put("description", capture.getDescription());
        return request(capture.getOrganizationId(), facts, images.stored(capture, gallery), platform);
    }
    public String generate(String organizationId, Map<String,Object> collected, String platform) {
        return request(organizationId, collected, images.captured(collected.get("images")), platform);
    }
    private String request(String organizationId, Map<String,Object> collected, List<Map<String,Object>> photos, String platform) {
        var input = new LinkedHashMap<String, Object>();
        input.put("category", collected.get("categoryName"));
        input.put("platform", platform);
        input.put("brand", collected.get("brandName"));
        Object description = collected.containsKey("originalDescription") ? collected.get("originalDescription")
                : collected.containsKey("listingTemplate") ? "" : collected.get("description");
        input.put("description", description == null ? "" : String.valueOf(description).substring(0, Math.min(4000,String.valueOf(description).length())));
        Object attributes = collected.get("attributes");
        input.put("attributes", attributes == null ? Map.of() : attributes);
        if (collected.get("skus") instanceof List<?> skus) input.put("skuOptions", skus.stream()
                .filter(Map.class::isInstance).map(Map.class::cast)
                .map(sku -> sku.get("attributes") == null ? String.valueOf(sku.getOrDefault("name","")) : sku.get("attributes"))
                .distinct().limit(40).toList());
        try {
            var model = models.driverConnection(organizationId).orElseThrow(() ->
                    new BusinessException(HttpStatus.CONFLICT, "请先配置并启用驱动模型以生成商品标题"));
            PiResponse result = pi.post().uri("/v1/product-listing/title").contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("model", model.driverRequestModel(), "input", input, "images", photos)).retrieve().body(PiResponse.class);
            Object value = result == null || result.result() == null ? null : result.result().get("title");
            String title = value instanceof String text ? text.trim() : "";
            int length = title.codePointCount(0, title.length());
            if (length < 10 || length > 120 || title.matches("(?s).*[<>\\r\\n].*"))
                throw invalidTitle();
            return title;
        } catch (BusinessException e) {
            throw e;
        } catch (RestClientResponseException response) {
            throw responseFailure(response);
        } catch (ResourceAccessException unavailable) {
            throw new TransientTitleException(HttpStatus.SERVICE_UNAVAILABLE, "标题服务连接中断或超时，请稍后重试");
        } catch (RestClientException invalidResponse) {
            throw invalidTitle();
        } catch (RuntimeException unexpected) {
            throw new BusinessException(HttpStatus.UNPROCESSABLE_ENTITY, "商品标题生成失败，请重试");
        }
    }

    private BusinessException responseFailure(RestClientResponseException response) {
        String code = "";
        try {
            code = json.readTree(response.getResponseBodyAsByteArray()).path("failureCode").asText("");
        } catch (RuntimeException ignored) {
            // Older services and proxies may return unstructured errors.
        }
        return switch (code) {
            case "TITLE_INVALID_INPUT" -> new BusinessException(HttpStatus.UNPROCESSABLE_ENTITY, "请检查生成标题所用的商品资料和图片");
            case "TITLE_MODEL_CONFIGURATION" -> new BusinessException(HttpStatus.CONFLICT, "驱动模型配置无效，请检查后再生成标题");
            case "TITLE_MODEL_AUTHENTICATION" -> new BusinessException(HttpStatus.CONFLICT, "驱动模型认证失败，请检查模型凭据");
            case "TITLE_VISION_UNSUPPORTED" -> new BusinessException(HttpStatus.CONFLICT, "驱动模型不支持图片输入，请选择支持图片的模型");
            case "TITLE_CONTENT_REJECTED" -> new BusinessException(HttpStatus.UNPROCESSABLE_ENTITY, "模型拒绝生成标题，请核对商品资料和图片");
            case "TITLE_INVALID_RESULT" -> invalidTitle();
            case "TITLE_RATE_LIMITED" -> new TransientTitleException(HttpStatus.TOO_MANY_REQUESTS, "标题模型请求过于频繁，请稍后重试");
            case "TITLE_TIMEOUT" -> new TransientTitleException(HttpStatus.GATEWAY_TIMEOUT, "标题生成超时，请稍后重试");
            case "TITLE_SERVICE_UNAVAILABLE" -> new TransientTitleException(HttpStatus.SERVICE_UNAVAILABLE, "标题服务暂时不可用，请稍后重试");
            default -> switch (response.getStatusCode().value()) {
                case 401, 403 -> new BusinessException(HttpStatus.BAD_GATEWAY, "标题服务认证失败，请联系管理员");
                default -> response.getStatusCode().is5xxServerError()
                        ? new BusinessException(HttpStatus.BAD_GATEWAY, "标题服务未返回有效结果，请重试")
                        : new BusinessException(HttpStatus.UNPROCESSABLE_ENTITY, "商品标题生成失败，请重试");
            };
        };
    }

    private static BusinessException invalidTitle() {
        return new BusinessException(HttpStatus.UNPROCESSABLE_ENTITY, "模型返回的商品标题格式不正确，请重新生成");
    }

    static final class TransientTitleException extends BusinessException {
        TransientTitleException(HttpStatus status, String message) { super(status, message); }
    }

    public record PiResponse(Map<String, Object> result) {}
}
