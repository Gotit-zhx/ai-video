package com.yingdao.aicommerce.product.application.provider;

import com.yingdao.aicommerce.product.application.ProductPrintListingProfile;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.shop.application.MarketplaceAccess;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

@Component
class TikTokPrintCategoryEvidence {
    record Peer(String categoryId, String productId) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;

    TikTokPrintCategoryEvidence(JdbcTemplate db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    Peer find(ProductCapture capture, MarketplaceAccess.Connection connection, String shopId,
              String version, Map<String,Object> request) {
        if (capture.getIdempotencyKey() == null || !capture.getIdempotencyKey().startsWith("print-production-")
                || !(request.get("printListingProfile") instanceof Map<?,?> profile)
                || !"TIKTOK_SHOP".equals(profile.get("platform"))
                || !(profile.get("region") instanceof String region) || !region.equalsIgnoreCase(connection.shop().getRegion())
                || !(profile.get("fixedAttributes") instanceof Map<?,?> fixed) || fixed.isEmpty()) return null;

        if (capture.getRawData() == null) return null;
        var raw = json.readTree(capture.getRawData());
        String source = raw.path("printCaptureId").asString("");
        String template = raw.path("printProductionTemplateId").asString("");
        List<String> styles = styleIds(raw);
        if (source.isBlank() || template.isBlank() || styles.isEmpty()) return null;
        String group = json.writeValueAsString(styles);
        // Missing/malformed group members cannot match a complete group of distinct IDs.
        // GROUP BY covers every matching audit before LIMIT detects disagreement.
        var candidates = db.query("""
                SELECT a.response_json->>'$.categoryId' AS leaf, MAX(a.external_id) AS product_id
                  FROM product_publish_audits a
                  JOIN product_captures c ON c.organization_id=a.organization_id AND c.id=a.capture_id
                 WHERE a.organization_id=? AND a.shop_id=? AND c.id<>? AND c.data_module=?
                   AND c.idempotency_key LIKE 'print-production-%'
                   AND c.raw_data->>'$.printCaptureId'=? AND c.raw_data->>'$.printProductionTemplateId'=?
                   AND ((c.raw_data->'$.printCompositions' IS NULL
                         AND JSON_ARRAY(c.raw_data->>'$.printListingStyle.id')=CAST(? AS JSON))
                        OR (JSON_TYPE(c.raw_data->'$.printCompositions')='ARRAY'
                            AND JSON_LENGTH(c.raw_data->'$.printCompositions')=?
                            AND JSON_CONTAINS(c.raw_data->'$.printCompositions[*].style.id',CAST(? AS JSON))))
                   AND a.provider='TIKTOK_SHOP_OFFICIAL_202309' AND a.destination_platform IN ('TIKTOK','TIKTOK_SHOP')
                   AND a.status='PUBLISHED' AND a.dry_run=FALSE
                   AND a.request_json->>'$.printListingProfile.platform'='TIKTOK_SHOP'
                   AND a.request_json->>'$.printListingProfile.region'=?
                   AND a.request_json->'$.printListingProfile.fixedAttributes'=CAST(? AS JSON)
                   AND COALESCE(a.request_json->>'$.printListingProfile.fixedAttributes.material',
                                a.request_json->>'$.printListingProfile.material','')=?
                   AND a.response_json->>'$.listingMode'='DIRECT_LISTING'
                   AND a.response_json->>'$.verification'='CONFIRMED_BY_GET_PRODUCT'
                   AND a.response_json->>'$.externalShopId'=? AND a.response_json->>'$.categoryVersion'=?
                   AND a.external_id=a.response_json->>'$.productId' AND a.external_id REGEXP '^[0-9]+$'
                 GROUP BY leaf LIMIT 2
                """, (row,index) -> new Peer(row.getString("leaf"),row.getString("product_id")),
                capture.getOrganizationId(), shopId, capture.getId(), capture.getDataModule(), source, template,
                group, styles.size(), group, connection.shop().getRegion().toUpperCase(java.util.Locale.ROOT),
                json.writeValueAsString(fixed), ProductPrintListingProfile.material(request),
                connection.shop().getExternalShopId(), version);
        if (candidates.size() != 1) return null;
        var peer = candidates.getFirst();
        return peer.categoryId() != null && peer.categoryId().matches("[0-9]+") ? peer : null;
    }

    private static List<String> styleIds(JsonNode raw) {
        if (!raw.has("printCompositions")) {
            String id = raw.path("printListingStyle").path("id").asString("");
            return id.isBlank() ? List.of() : List.of(id);
        }
        var members = raw.path("printCompositions");
        if (!members.isArray()) return List.of();
        var ids = new LinkedHashSet<String>();
        for (var member : members) {
            String id = member.path("style").path("id").asString("");
            if (id.isBlank() || !ids.add(id)) return List.of();
        }
        return List.copyOf(ids);
    }

    static boolean confirms(Peer peer, Map<String,Object> response) {
        if (response == null || !(response.get("data") instanceof Map<?,?> data)
                || !peer.productId().equals(data.get("id"))
                || !(data.get("category_chains") instanceof List<?> chain)) return false;
        int leaves = 0;
        for (var node : chain) {
            if (!(node instanceof Map<?,?> category) || !(category.get("is_leaf") instanceof Boolean leaf)) return false;
            if (leaf) {
                if (!peer.categoryId().equals(category.get("id"))) return false;
                leaves++;
            }
        }
        return leaves == 1;
    }
}
