package com.yingdao.aicommerce.product.application.provider;

import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.shop.application.MarketplaceAccess;
import com.yingdao.aicommerce.shop.domain.MarketplacePlatform;
import com.yingdao.aicommerce.shop.domain.Shop;
import com.yingdao.aicommerce.shop.infrastructure.TikTokShopOfficialClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TikTokPrintCategoryValidationTest {
    private final TikTokShopOfficialClient client = mock();
    private final TikTokPrintCategoryEvidence evidence = mock();
    private final ProductCapture capture = mock();
    private final MarketplaceAccess.Connection connection = new MarketplaceAccess.Connection(
            new Shop("org", MarketplacePlatform.TIKTOK_SHOP,"shop","seller","cipher","LOCAL","store","PH","[]"),
            new MarketplaceAccess.TokenSet("token","",null,null,List.of()));
    private final Map<String,Object> request = Map.of("printListingProfile",Map.of(
            "platform","TIKTOK_SHOP","region","PH","fixedAttributes",Map.of("fit","Loose-fitting")));
    private final TikTokShopOfficialPublishingProvider provider =
            new TikTokShopOfficialPublishingProvider(null,client,null,null,null,new ObjectMapper(),null,null);
    private final TikTokPrintCategoryEvidence.Peer peer = new TikTokPrintCategoryEvidence.Peer("20","99");

    @BeforeEach void setup() {
        ReflectionTestUtils.setField(provider,"printCategoryEvidence",evidence);
        when(client.apiVersion()).thenReturn("202309");
        when(capture.getNormalizedData()).thenReturn("{}");
        when(capture.getRawData()).thenReturn("{}");
    }

    private void attributes(String leaf, String field, String value) {
        var property = Map.of("id","123","name",field,"type","PRODUCT_PROPERTY",
                "values",List.of(Map.of("id","456","name",value)));
        when(client.apiGet("/product/202309/categories/"+leaf+"/attributes","token","cipher",
                Map.of("locale","en-US","category_version","v2")))
                .thenReturn(Map.of("data",Map.of("attributes",List.of(property))));
    }

    private TikTokShopOfficialPublishingProvider.CategoryAttributes resolve(boolean automatic) {
        return provider.resolveCategoryAttributes(connection,capture,"shop",request,List.of(),"10","v2",automatic);
    }

    private void confirmedPeer() {
        when(evidence.find(capture,connection,"shop","v2",request)).thenReturn(peer);
        when(client.apiGet("/product/202309/products/99","token","cipher",Map.of())).thenReturn(
                Map.of("data",Map.of("id","99","category_chains",
                        List.of(Map.of("id","2","is_leaf",false),Map.of("id","20","is_leaf",true)))));
    }

    private void permissions(String permission) {
        when(client.apiGet("/product/202309/categories","token","cipher",Map.of("locale","en-US","category_version","v2")))
                .thenReturn(Map.of("data",Map.of("categories",List.of(Map.of("id","20","is_leaf",true,"parent_id","0",
                        "permission_statuses",List.of(permission))))));
    }

    @Test void compatibleRecommendationWinsWithoutHistory() {
        attributes("10","Fit","Loose-fitting");
        assertThat(resolve(true).id()).isEqualTo("10");
        verifyNoInteractions(evidence);
    }

    @Test void unsupportedNamedPropertyAloneCanUseConfirmedPeerAfterFreshChecks() {
        attributes("10","Pattern","Plain");
        confirmedPeer();
        permissions("AVAILABLE");
        attributes("20","Fit","Loose-fitting");
        var result = resolve(true);
        assertThat(result.id()).isEqualTo("20");
        assertThat(result.peer()).isEqualTo(peer);
        assertThat(result.attributes()).containsExactly(Map.of("id","123","values",List.of(Map.of("id","456"))));
    }

    @Test void manualCategoryOrMissingEvidencePreservesTheOriginalMissingField() {
        attributes("10","Pattern","Plain");
        assertThatThrownBy(() -> resolve(false)).isInstanceOf(ListingFixedAttributes.MissingField.class).hasMessageContaining("包容度");
        verifyNoInteractions(evidence);
        assertThatThrownBy(() -> resolve(true)).isInstanceOf(ListingFixedAttributes.MissingField.class).hasMessageContaining("包容度");
    }

    @Test void unsupportedValueAndUpstreamErrorNeverConsultHistory() {
        attributes("10","Fit","Slim");
        assertThatThrownBy(() -> resolve(true)).hasMessageContaining("不接受模板").isNotInstanceOf(ListingFixedAttributes.MissingField.class);
        var failure = new IllegalStateException("upstream unavailable");
        when(client.apiGet("/product/202309/categories/10/attributes","token","cipher",Map.of("locale","en-US","category_version","v2")))
                .thenThrow(failure);
        assertThatThrownBy(() -> resolve(true)).isSameAs(failure);
        verifyNoInteractions(evidence);
    }

    @Test void categoryPermissionAndFixedAttributesRevalidateForPeer() {
        attributes("10","Season","Summer");
        confirmedPeer();
        permissions("UNAVAILABLE");
        assertThatThrownBy(() -> resolve(true)).hasMessageContaining("发布权限");
        permissions("AVAILABLE");
        attributes("20","Fit","Slim");
        assertThatThrownBy(() -> resolve(true)).hasMessageContaining("不接受模板");
    }

    @Test void officialGetProductFailureRemainsVisible() {
        attributes("10","Season","Summer");
        confirmedPeer();
        var failure = new IllegalStateException("expired access");
        when(client.apiGet("/product/202309/products/99","token","cipher",Map.of())).thenThrow(failure);
        assertThatThrownBy(() -> resolve(true)).isSameAs(failure);
    }

    @Test void productEvidenceRequiresTheCorrectProductAndExactlyItsOneActualLeaf() {
        for (var data : List.of(
                Map.of("id","other","category_chains",List.of(Map.of("id","20","is_leaf",true))),
                Map.of("id","99","recommended_categories",List.of(Map.of("id","20","is_leaf",true))),
                Map.of("id","99","category_chains",List.of(Map.of("id","20","is_leaf",false))),
                Map.of("id","99","category_chains",List.of(Map.of("id","20","is_leaf",true),Map.of("id","21","is_leaf",true))))) {
            assertThat(TikTokPrintCategoryEvidence.confirms(peer,Map.of("data",data))).isFalse();
        }
    }
}
