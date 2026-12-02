package com.yingdao.aicommerce.shop.infrastructure;
import com.yingdao.aicommerce.product.application.CommerceDesignImageGateway;
import com.yingdao.aicommerce.product.application.CommerceImageArchive;
import com.yingdao.aicommerce.product.application.CommercePublicationDrafts;
import com.yingdao.aicommerce.product.application.SafeProductImageUrl;
import com.yingdao.aicommerce.product.domain.ProductCaptureImage;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import static org.mockito.Mockito.*;

import java.net.*;
import static org.junit.jupiter.api.Assertions.*;
class MarketplaceImageDownloaderTest {
    @Test void confirmedPrintCompositionCanReadItsArchiveWithoutCommerceBatchMembership() throws Exception {
        String key = "a".repeat(64) + "/" + "b".repeat(64);
        String url = CommercePublicationDrafts.PREFIX + key;
        var image = new ProductCaptureImage("org", "draft", url + "?original", "MAIN", "T-shirt", 0,
                "image/png", "{\"commerceStorageKey\":\"" + key + "\"}");
        image.processed(url);
        var db = mock(JdbcTemplate.class);
        // This draft has a matching stored image, and belongs to neither legacy commerce table.
        when(db.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenReturn(0);
        when(db.queryForObject(contains("product_capture_images"), eq(Integer.class), any(Object[].class)))
                .thenReturn(1);
        var archive = mock(CommerceImageArchive.class);
        when(archive.read("org", key)).thenReturn(new CommerceDesignImageGateway.Reference("image/png", "AQID"));
        var downloader = new MarketplaceImageDownloader(new SafeProductImageUrl());
        try {
            ReflectionTestUtils.setField(downloader, "commerceDb", db);
            ReflectionTestUtils.setField(downloader, "commerceArchive", archive);
            assertArrayEquals(new byte[]{1, 2, 3}, downloader.downloadProductImage(url, image).bytes());
            verify(archive).read("org", key);
        } finally {
            downloader.close();
        }
    }

    @Test void rejectsNonPublicDestinations()throws Exception{
        for(String ip:new String[]{"127.0.0.1","10.1.2.3","100.64.0.1","169.254.169.254","192.168.0.1","198.18.0.1","192.0.2.1","203.0.113.1","::1","fc00::1","fe80::1","2001:db8::1"}){
            var address=InetAddress.getByName(ip);assertThrows(UnknownHostException.class,()->MarketplaceImageDownloader.publicAddresses(new InetAddress[]{address}),ip);
        }
    }
    @Test void mixedPublicAndPrivateAnswersRejected()throws Exception{var addresses=new InetAddress[]{InetAddress.getByName("8.8.8.8"),InetAddress.getByName("10.0.0.1")};assertThrows(UnknownHostException.class,()->MarketplaceImageDownloader.publicAddresses(addresses));}
    @Test void resolvedPublicAddressIsReturnedForConnection()throws Exception{var addresses=new InetAddress[]{InetAddress.getByName("8.8.8.8")};assertSame(addresses,MarketplaceImageDownloader.publicAddresses(addresses));}
    @Test void downloadErrorsIdentifyTheStageWithoutExposingSignedUrlsOrCauseSecrets(){
        var url=URI.create("https://imgen.x.ai/private/image.jpeg?token=signature-secret");
        var error=new UnknownHostException("failed URL with api-key-secret and signature-secret");
        String message=MarketplaceImageDownloader.failureMessage(url,error);
        assertTrue(message.contains("DNS"));assertTrue(message.contains("imgen.x.ai"));
        assertFalse(message.contains("signature-secret"));assertFalse(message.contains("api-key-secret"));assertFalse(message.contains("/private/"));
        assertTrue(MarketplaceImageDownloader.failureMessage(url,new SocketTimeoutException("secret")).contains("读取图片响应超时"));
        assertTrue(MarketplaceImageDownloader.failureMessage(url,new java.io.IOException("secret",new ConnectException("secret"))).contains("无法连接图片服务器"));
        assertTrue(MarketplaceImageDownloader.failureMessage(url,new javax.net.ssl.SSLHandshakeException("secret")).contains("TLS"));
    }
}
