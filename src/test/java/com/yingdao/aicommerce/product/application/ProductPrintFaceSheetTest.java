package com.yingdao.aicommerce.product.application;

import org.junit.jupiter.api.Test;
import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;

class ProductPrintFaceSheetTest {
    static byte[] shirt(int scale, boolean backPrint, Color fabric) throws IOException {
        var image = new BufferedImage(180 * scale, 150 * scale, BufferedImage.TYPE_INT_ARGB);
        var g = image.createGraphics();
        try {
            g.translate(backPrint ? 28 : 10, backPrint ? 20 : 6);
            g.scale(scale, scale);
            g.setColor(fabric);
            g.fillPolygon(new int[]{10,30,44,55,69,87,79,67,67,30,30,18},
                    new int[]{30,10,14,14,10,30,41,34,93,93,34,41},12);
            if (backPrint) {
                g.setColor(Color.WHITE);
                g.fillRect(40,39,19,21);
            }
        } finally { g.dispose(); }
        return png(image);
    }

    private static byte[] png(BufferedImage image) throws IOException {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }

    @Test void independentlyPaddedProductCutoutsShareHeightCenterlineAndPureWhiteBackground() throws Exception {
        byte[] left = shirt(1, false, Color.BLACK), right = shirt(2, true, Color.BLACK);
        var sheet = ImageIO.read(new ByteArrayInputStream(ProductPrintFaceSheet.composeGarments(left,right)));
        int panel=sheet.getWidth()/2, h=sheet.getHeight();
        assertEquals(h, sheet.getWidth());
        assertEquals(Color.WHITE.getRGB(),sheet.getRGB(panel,h/2));
        int black=Color.BLACK.getRGB(), white=Color.WHITE.getRGB();
        assertEquals(black,sheet.getRGB(panel/2,h/2));
        assertEquals(white,sheet.getRGB(3*panel/2,h/2));
        int[] first={h,h}, last={-1,-1};
        for(int p=0; p<2; p++) {
            for(int y=0;y<h;y++) for(int x=p*panel; x<(p+1)*panel; x++) {
                if(sheet.getRGB(x,y)!=black) continue;
                first[p]=Math.min(first[p],y); last[p]=Math.max(last[p],y);
            }
        }
        assertTrue(last[0]-first[0] > h/3);
        assertTrue(Math.abs(first[0]-first[1]) < 8);
        assertTrue(Math.abs(last[0]-last[1]) < 8);
        assertEquals(white,sheet.getRGB(0,h/2));
        assertEquals(white,sheet.getRGB(h-1,h/2));
    }

    @Test void rejectsOpaqueScenesPaddedBackboardsAndIncompatibleBodyShapes() throws Exception {
        byte[] garment=shirt(1,false,Color.RED);
        var opaque=new BufferedImage(200,190,BufferedImage.TYPE_INT_RGB);
        var board=new BufferedImage(200,190,BufferedImage.TYPE_INT_ARGB);
        var g=board.createGraphics();
        g.setColor(Color.BLACK); g.fillRect(20,18,150,150); g.dispose();
        var figure=new BufferedImage(200,190,BufferedImage.TYPE_INT_ARGB);
        g=figure.createGraphics();
        g.setColor(Color.RED);g.fillOval(82,12,30,30);g.fillOval(68,39,55,137);g.dispose();
        for(byte[] invalid:new byte[][]{png(opaque),png(board),png(figure)})
            assertThrows(IllegalArgumentException.class,()->ProductPrintFaceSheet.composeGarments(garment,invalid));
    }

    @Test void rejectsMatchingFullFiguresAndAcceptsLongCollaredOrSplitHemGarments() throws Exception {
        var image = new BufferedImage(200, 300, BufferedImage.TYPE_INT_ARGB);
        var g = image.createGraphics();
        g.setColor(Color.BLACK);
        g.fillRoundRect(85, 10, 30, 45, 12, 12);
        g.fillRect(93, 48, 14, 30);
        g.fillRoundRect(35, 70, 130, 48, 18, 18);
        g.fillRect(60, 85, 80, 146);
        g.fillRect(63, 227, 30, 59);
        g.fillRect(106, 227, 30, 59);
        var fullFigure = png(image);
        var rejection = assertThrows(IllegalArgumentException.class,
                () -> ProductPrintFaceSheet.composeGarments(fullFigure, fullFigure));
        assertTrue(rejection.getMessage().contains("双腿"));

        // The narrow collar belongs to a single long garment with an uninterrupted hem.
        g.fillRect(63, 227, 73, 59);
        var longGarment = png(image);
        assertDoesNotThrow(() -> ProductPrintFaceSheet.composeGarments(longGarment, longGarment));
        // A split hem also works when the shoulders of the garment start at the neckline.
        g.fillRoundRect(56, 10, 88, 70, 14, 14);
        g.setComposite(java.awt.AlphaComposite.Clear);
        g.fillRect(93, 227, 13, 59);
        g.dispose();
        var splitHem = png(image);
        assertDoesNotThrow(() -> ProductPrintFaceSheet.composeGarments(splitHem, splitHem));
    }
}
