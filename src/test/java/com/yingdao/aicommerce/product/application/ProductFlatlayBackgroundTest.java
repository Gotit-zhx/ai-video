package com.yingdao.aicommerce.product.application;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;

import javax.imageio.ImageIO;

class ProductFlatlayBackgroundTest {
    private static BufferedImage flatShirt(Color fabric, boolean checker) {
        var image = new BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 256, 256);
            if (checker) {
                g.setColor(new Color(208, 208, 208));
                for (int y = 0; y < 256; y += 8)
                    for (int x = y % 16 == 0 ? 8 : 0; x < 256; x += 16) g.fillRect(x, y, 8, 8);
            }
            int[] x = {45, 82, 108, 142, 171, 210, 191, 168, 166, 88, 86, 64};
            int[] y = {83, 44, 55, 55, 44, 85, 110, 97, 212, 212, 97, 110};
            g.setColor(fabric);
            g.fillPolygon(x, y, x.length);
            g.setColor(Color.DARK_GRAY);
            g.drawPolygon(x, y, x.length);
            g.setColor(Color.BLACK);
            g.fillRect(115, 100, 26, 32);
            g.setColor(Color.WHITE);
            g.fillRect(120, 105, 14, 20);
            g.setColor(new Color(208, 208, 208));
            g.fillRect(122, 107, 6, 6);
        } finally {
            g.dispose();
        }
        return image;
    }

    private static byte[] png(BufferedImage image) throws Exception {
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(image, "png", bytes);
        return bytes.toByteArray();
    }

    private static BufferedImage isolate(BufferedImage image) throws Exception {
        return ProductFlatlayBackground.isolate(
                png(image), image, image.getRGB(0, 0, 256, 256, null, 0, 256));
    }

    @Test
    void neutralCanvasesPreserveWhiteAndBlackFabricAndEnclosedPrint() throws Exception {
        for (boolean checker : new boolean[] {false, true})
            for (Color fabric : new Color[] {Color.WHITE, Color.BLACK, Color.RED}) {
                var source = flatShirt(fabric, checker);
                var cutout = isolate(source);
                assertEquals(0, cutout.getRGB(30, 40) >>> 24);
                assertEquals(0, cutout.getRGB(220, 155) >>> 24);
                assertEquals(fabric.getRGB(), cutout.getRGB(138, 170));
                for (int y = 100; y <= 130; y++)
                    for (int x = 116; x <= 140; x++)
                        assertEquals(source.getRGB(x, y), cutout.getRGB(x, y));
                assertDoesNotThrow(
                        () -> ProductPrintFaceSheet.composeGarments(png(source), png(source)));
            }
    }

    @Test
    void exteriorNoiseCannotChangeBoundsAndSeparatedPropsAreRejected() throws Exception {
        var image = flatShirt(Color.RED, true);
        var g = image.createGraphics();
        g.setColor(new Color(161, 161, 161));
        g.fillRect(20, 29, 3, 3);
        assertEquals(0, isolate(image).getRGB(21, 30) >>> 24);
        g.setColor(Color.YELLOW);
        g.fillRect(15, 35, 16, 30);
        g.dispose();
        assertThrows(IllegalArgumentException.class, () -> isolate(image));
    }

    @Test
    void stripesBlackBoardsAndHumanCutoutsOnWhiteOrCheckerAreRejected() throws Exception {
        var striped = flatShirt(Color.RED, true);
        for (int y = 0; y < 256; y++)
            for (int x = 0; x < 256; x++)
                striped.setRGB(
                        x, y, x / 8 % 2 == 0 ? Color.WHITE.getRGB() : Color.LIGHT_GRAY.getRGB());
        assertThrows(IllegalArgumentException.class, () -> isolate(striped));
        for (boolean checker : new boolean[] {false, true}) {
            var scene = flatShirt(Color.RED, checker);
            var g = scene.createGraphics();
            g.setColor(Color.BLACK);
            g.fillRect(32, 32, 192, 192);
            g.dispose();
            byte[] board = png(scene);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> ProductPrintFaceSheet.composeGarments(board, board));
            var person = flatShirt(Color.BLACK, checker);
            g = person.createGraphics();
            g.setColor(new Color(195, 142, 110));
            g.fillRoundRect(116, 10, 23, 37, 8, 8);
            g.fillRect(122, 40, 12, 22);
            g.setColor(Color.BLACK);
            g.fillRect(90, 209, 22, 34);
            g.fillRect(140, 209, 22, 34);
            g.dispose();
            byte[] mannequin = png(person);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> ProductPrintFaceSheet.composeGarments(mannequin, mannequin));

            var bust = flatShirt(Color.RED, checker);
            g = bust.createGraphics();
            g.setColor(Color.GRAY);
            g.fillRoundRect(113, 6, 30, 30, 8, 8);
            g.fillRect(122, 32, 12, 30);
            g.dispose();
            byte[] halfFigure = png(bust);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> ProductPrintFaceSheet.composeGarments(halfFigure, halfFigure));
        }
    }
}
