package com.yingdao.aicommerce.product.application.provider;

import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.shop.application.MarketplaceAccess;
import com.yingdao.aicommerce.shop.domain.MarketplacePlatform;
import com.yingdao.aicommerce.shop.domain.Shop;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named="CAPTURE_TEMPLATE_QA_JDBC",
        matches="jdbc:mysql://127\\.0\\.0\\.1:\\d+/capture_template_qa_[a-f0-9]+\\?.*")
class TikTokPrintCategoryEvidenceMySqlTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String,Object> raw = Map.of("printCaptureId","source","printProductionTemplateId","template",
            "printListingStyle",Map.of("id","a12"));
    private final Map<String,Object> profile = Map.of("platform","TIKTOK_SHOP","region","PH",
            "fixedAttributes",Map.of("fit","Loose-fitting","material","Cotton"));
    private final Map<String,Object> request = Map.of("printListingProfile",profile);
    private final MarketplaceAccess.Connection shop = new MarketplaceAccess.Connection(new Shop("org",
            MarketplacePlatform.TIKTOK_SHOP,"external","merchant","cipher","LOCAL","name","PH","[]"),null);

    private ProductCapture capture(Map<String,Object> data) {
        return new ProductCapture("org","user","print-production-1","fingerprint","UPLOAD","source","sourceShop","product",
                "title","","","",null,null,null,"{}",json.writeValueAsString(data));
    }

    @Test void queriesOnlyConsistentOfficialPublicationsWithMatchingTenantStoreSourceStyleGroupAndFixedAttributes() {
        var ds = new SingleConnectionDataSource(System.getenv("CAPTURE_TEMPLATE_QA_JDBC"),System.getenv("CAPTURE_TEMPLATE_QA_USER"),
                System.getenv("CAPTURE_TEMPLATE_QA_PASSWORD"),true);
        try {
            var db = new JdbcTemplate(ds);
            db.execute("""
                    CREATE TEMPORARY TABLE product_captures (id VARCHAR(64),organization_id VARCHAR(64),data_module VARCHAR(40),
                        idempotency_key VARCHAR(64), raw_data JSON)
                    """);
            db.execute("""
                    CREATE TEMPORARY TABLE product_publish_audits (organization_id VARCHAR(64),capture_id VARCHAR(64),
                        shop_id VARCHAR(64),destination_platform VARCHAR(24),provider VARCHAR(64),status VARCHAR(32),
                        dry_run BOOLEAN,external_id VARCHAR(64),request_json JSON,response_json JSON)
                    """);
            var service = new TikTokPrintCategoryEvidence(db,json);
            var current = capture(raw);
            var peer = capture(raw);
            db.update("INSERT INTO product_captures VALUES (?,?,?,?,?)",peer.getId(),"org","CAPTURE","print-production-peer",peer.getRawData());
            var receipt = Map.of("categoryId","601302","categoryVersion","v2","externalShopId","external","listingMode","DIRECT_LISTING",
                    "verification","CONFIRMED_BY_GET_PRODUCT","productId","100");
            db.update("INSERT INTO product_publish_audits VALUES (?,?,?,?,?,?,?,?,?,?)","org",peer.getId(),"shop","TIKTOK",
                    "TIKTOK_SHOP_OFFICIAL_202309","PUBLISHED",false,"100",json.writeValueAsString(request),json.writeValueAsString(receipt));
            var expected = new TikTokPrintCategoryEvidence.Peer("601302","100");
            assertThat(service.find(current,shop,"shop","v2",request)).isEqualTo(expected);
            assertThat(service.find(peer,shop,"shop","v2",request)).isNull();
            assertThat(service.find(current,shop,"otherShop","v2",request)).isNull();
            assertThat(service.find(current,shop,"shop","v1",request)).isNull();
            for (var entry : Map.of("printCaptureId","otherSource","printProductionTemplateId","otherTemplate",
                    "printListingStyle",Map.of("id","other")).entrySet()) {
                var changed = new HashMap<>(raw);
                changed.put(entry.getKey(),entry.getValue());
                assertThat(service.find(capture(changed),shop,"shop","v2",request)).isNull();
            }
            var changed = new HashMap<>(profile);
            changed.put("fixedAttributes",Map.of("fit","Slim","material","Cotton"));
            assertThat(service.find(current,shop,"shop","v2",Map.of("printListingProfile",changed))).isNull();
            for (var mutation : List.of("organization_id='otherOrg'","status='PENDING'","dry_run=TRUE",
                    "request_json=JSON_SET(request_json,'$.printListingProfile.region','MY')",
                    "response_json=JSON_SET(response_json,'$.externalShopId','otherShop')",
                    "response_json=JSON_SET(response_json,'$.verification','PENDING')")) {
                db.execute("START TRANSACTION");
                db.update("UPDATE product_publish_audits SET "+mutation);
                assertThat(service.find(current,shop,"shop","v2",request)).as(mutation).isNull();
                db.execute("ROLLBACK");
            }
            var multi = new HashMap<>(raw);
            var a = Map.of("style",Map.of("id","a12"));
            var b = Map.of("style",Map.of("id","a10"));
            multi.put("printCompositions",List.of(a,b));
            db.update("UPDATE product_captures SET raw_data=?",json.writeValueAsString(multi));
            assertThat(service.find(current,shop,"shop","v2",request)).isNull();
            multi.put("printCompositions",List.of(b,a));
            assertThat(service.find(capture(multi),shop,"shop","v2",request)).isEqualTo(expected);
            var different = new HashMap<>(receipt);
            different.put("categoryId","601301");different.put("productId","101");
            db.update("INSERT INTO product_publish_audits VALUES (?,?,?,?,?,?,?,?,?,?)","org",peer.getId(),"shop","TIKTOK",
                    "TIKTOK_SHOP_OFFICIAL_202309","PUBLISHED",false,"101",json.writeValueAsString(request),json.writeValueAsString(different));
            assertThat(service.find(capture(multi),shop,"shop","v2",request)).isNull();
        } finally {
            ds.destroy();
        }
    }
}
