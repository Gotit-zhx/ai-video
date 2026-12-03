package com.yingdao.aicommerce.product.application;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/** The confirmed front always occupies the left half, including for a back-only print. */
final class ProductPrintFaceSheet {
    private static final int SIZE = 1536;

    private ProductPrintFaceSheet() {}

    static byte[] compose(byte[] front, byte[] back) {
        var sheet = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
        var graphics = sheet.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, SIZE, SIZE);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            CommerceMockupComposer.contain(graphics, CommerceMockupComposer.decode(front), 0, 0, SIZE / 2, SIZE);
            CommerceMockupComposer.contain(graphics, CommerceMockupComposer.decode(back), SIZE / 2, 0, SIZE / 2, SIZE);
        } finally {
            graphics.dispose();
        }
        try (var bytes = new ByteArrayOutputStream()) {
            ImageIO.write(sheet, "png", bytes);
            return bytes.toByteArray();
        } catch (IOException error) {
            throw new IllegalStateException("正反面规格图合成失败", error);
        }
    }
}
