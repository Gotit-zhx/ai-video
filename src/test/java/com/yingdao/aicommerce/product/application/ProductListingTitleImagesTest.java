package com.yingdao.aicommerce.product.application;

import com.yingdao.aicommerce.common.exception.BusinessException;
import com.yingdao.aicommerce.product.domain.ProductCapture;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import com.yingdao.aicommerce.shop.infrastructure.MarketplaceImageDownloader;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProductListingTitleImagesTest {
    private final ObjectMapper json = new ObjectMapper();
    static byte[] png() throws Exception {
        var output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(80,40,BufferedImage.TYPE_INT_RGB),"png",output);
        return output.toByteArray();
    }
    @Test void mainComesFirstWithRealPixelsAndChartsAreExcluded() throws Exception {
        var downloader=mock(MarketplaceImageDownloader.class);
        when(downloader.download(anyString())).thenReturn(new MarketplaceImageDownloader.ImageBinary(png(),"image/png",".png"));
        var images=new ProductListingTitleImages(downloader, json);
        var photos=images.captured(List.of(Map.of("url","gallery","role","GALLERY"),
                Map.of("url","chart","role","SIZE_CHART"),Map.of("url","main","role","MAIN"),
                Map.of("url","gallery","role","GALLERY"),Map.of("url","sku","role","VARIANT"),
                Map.of("url","detail","role","DETAIL"),Map.of("url","extra","role","DETAIL")));
        assertEquals(4,photos.size());
        assertEquals("MAIN",photos.getFirst().get("role"));
        var decoded=ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode((String)photos.getFirst().get("data"))));
        assertEquals(80,decoded.getWidth());assertEquals(40,decoded.getHeight());
        assertEquals("image/jpeg",photos.getFirst().get("mimeType"));
        verify(downloader,never()).download("chart");verify(downloader,never()).download("extra");
        verify(downloader,times(1)).download("gallery");
    }
    @Test void mainFailureDoesNotSilentlyTurnIntoTextOnlyTitleGeneration() throws Exception {
        var downloader=mock(MarketplaceImageDownloader.class);
        when(downloader.download("main")).thenThrow(new IllegalStateException("private transport detail"));
        when(downloader.download("gallery")).thenReturn(new MarketplaceImageDownloader.ImageBinary(png(),"image/png",".png"));
        var images=new ProductListingTitleImages(downloader, json);
        var failure=assertThrows(BusinessException.class,()->images.captured(
                List.of(Map.of("url","main","role","MAIN"),Map.of("url","gallery","role","GALLERY"))));
        assertFalse(failure.getMessage().contains("private transport"));
        assertThrows(BusinessException.class,()->images.captured(List.of(Map.of("url","chart","role","SIZE_CHART"))));
    }
    @Test void storedImagesMustBelongToTheCurrentTenantAndCapture() {
        var downloader=mock(MarketplaceImageDownloader.class);
        var images=new ProductListingTitleImages(downloader, json);
        var capture=mock(ProductCapture.class);
        when(capture.getOrganizationId()).thenReturn("org-a");when(capture.getId()).thenReturn("capture-a");
        var foreign=new ProductCaptureImage("org-b","capture-a","https://fixture.invalid/main","MAIN",null,0,null,null);
        assertThrows(BusinessException.class,()->images.stored(capture,List.of(foreign)));
        verifyNoInteractions(downloader);
    }

    @Test void multiStyleDraftReadsBothArchivedOriginalPhotosThroughTheirOwnedRows() throws Exception {
        var downloader = mock(MarketplaceImageDownloader.class);
        var capture = mock(ProductCapture.class);
        when(capture.getOrganizationId()).thenReturn("org");
        when(capture.getId()).thenReturn("draft");
        var images = new java.util.ArrayList<ProductCaptureImage>();
        for (int i = 0; i < 2; i++) {
            String key = "a".repeat(64) + "/" + String.valueOf(i).repeat(64);
            String url = CommercePublicationDrafts.PREFIX + key;
            String style = java.util.UUID.randomUUID().toString();
            var image = new ProductCaptureImage("org", "draft", url + "?original&variant=" + style,
                    "MAIN", "T-shirt", i, "image/png", json.writeValueAsString(
                            Map.of("commerceStorageKey", key, "printVariantId", style)));
            image.processed(url);
            images.add(image);
            when(downloader.downloadProductImage(url, image)).thenReturn(
                    new MarketplaceImageDownloader.ImageBinary(png(), "image/png", ".png"));
        }
        assertEquals(2, new ProductListingTitleImages(downloader, json).stored(capture, images).size());
        for (var image : images) verify(downloader).downloadProductImage(image.getProcessedUrl(), image);
        verifyNoMoreInteractions(downloader);
    }

    @Test void variantAliasRequiresAnExactVariantAndStorageKeyFromThatImage() {
        String key = "a".repeat(64) + "/" + "b".repeat(64);
        String url = CommercePublicationDrafts.PREFIX + key;
        String style = java.util.UUID.randomUUID().toString();
        String alias = url + "?original&variant=" + style;
        String metadata = json.writeValueAsString(Map.of("printVariantId", style, "commerceStorageKey", key));
        for (String[] invalid : List.of(
                new String[]{alias + "&other=1", metadata},
                new String[]{url + "?original&variant=" + java.util.UUID.randomUUID(), metadata},
                new String[]{alias, json.writeValueAsString(Map.of("printVariantId", style, "commerceStorageKey", "other"))},
                new String[]{alias, "{}"}, new String[]{alias, "invalid"})) {
            var image = new ProductCaptureImage("org", "draft", invalid[0], "MAIN", null, 0, "image/png", invalid[1]);
            image.processed(url);
            assertNull(CommercePublicationDrafts.archivedOriginalUrl(image, json));
        }
    }
}
