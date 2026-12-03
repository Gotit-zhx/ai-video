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

    /** Raw layout sheet used as reference for poster jobs and by saved legacy work. */
    static byte[] compose(byte[] front, byte[] back) {
        return compose(CommerceMockupComposer.decode(front), CommerceMockupComposer.decode(back), false);
    }

    /** SKU layouts always use isolated model outputs, with a common garment height and white gutters. */
    static byte[] composeGarments(byte[] front, byte[] back) {
        var left = croppedGarment(front);
        var right = croppedGarment(back);
        if (!matchingSilhouettes(left, right))
            throw new IllegalArgumentException("正背面衣物轮廓不一致，请检查是否含模特或场景");
        return compose(left, right, true);
    }

    private static BufferedImage croppedGarment(byte[] bytes) {
        var image = CommerceMockupComposer.decode(bytes);
        if (image.getWidth() > 4096 || image.getHeight() > 4096 || (long)image.getWidth()*image.getHeight()>12_000_000)
            throw new IllegalArgumentException("规格图尺寸过大");
        int width = image.getWidth(), height = image.getHeight();
        int[] pixels = image.getRGB(0, 0, width, height, null, 0, width);
        boolean bakedBackground = !image.getColorModel().hasAlpha() || !CommerceArtworkMatte.trustworthyAlphaCanvas(pixels,width,height);
        if (bakedBackground) {
            if (image.getColorModel().hasAlpha()) {
                for (int pixel : pixels) if ((pixel >>> 24) != 255)
                    throw new IllegalArgumentException("规格图透明边缘不完整");
            }
            image=ProductFlatlayBackground.isolate(bytes,image,pixels);
            image.getRGB(0,0,width,height,pixels,0,width);
            if (!CommerceArtworkMatte.trustworthyAlphaCanvas(pixels,width,height))
                throw new IllegalArgumentException("规格图无法分离出完整的衣物");
        }
        int left = width, top = height, right = -1, bottom = -1;
        for (int i = 0; i < pixels.length; i++) {
            if ((pixels[i] >>> 24) <= 16) continue;
            int x = i % width, y = i / width;
            left = Math.min(left, x); right = Math.max(right, x);
            top = Math.min(top, y); bottom = Math.max(bottom, y);
        }
        if (right <= left || bottom <= top)
            throw new IllegalArgumentException("规格图中找不到完整的衣物");
        var crop = image.getSubimage(left, top, right - left + 1, bottom - top + 1);
        // Flat solid backboards can themselves have transparent outer padding. A garment leaves
        // clear space in the corners of its bounding box (at its shoulders, sleeves or hem).
        if (opaqueCorners(crop)) throw new IllegalArgumentException("规格图仍含矩形底板");
        if (hasFullFigure(crop)) throw new IllegalArgumentException("规格图含头部和双腿，请使用单件平铺衣物");
        if (bakedBackground && hasHeadAndNeck(crop))
            throw new IllegalArgumentException("规格图含人物头颈轮廓，请使用单件平铺衣物");
        return crop;
    }

    // Detect a distinct narrow head, broad shoulders and two separated legs on the same cutout.
    // Combining the cues lets a tall collar or a split hem appear on a garment by itself.
    private static boolean hasFullFigure(BufferedImage crop) {
        return hasNarrowHead(crop, 3) && hasNarrowHead(crop, 6)
                && occupied(crop, 10, 20) && occupied(crop, 53, 20)
                && hasSeparatedLegs(crop, 57) && hasSeparatedLegs(crop, 60);
    }

    private static boolean hasNarrowHead(BufferedImage crop, int y) {
        int span = centeredSpan(crop, y);
        return span > 0 && span <= 25;
    }

    // A bust can lack legs. A protruding head that tapers to a much narrower neck before
    // broad shoulders is distinct from a regular turtleneck that widens towards the body.
    private static boolean hasHeadAndNeck(BufferedImage crop) {
        int headWidth = 0;
        int narrowRows = 0;
        for (int y = 2; y <= 24; y++) {
            int width = centeredSpan(crop, y);
            if (narrowRows >= 2 && width > Math.max(34, headWidth * 2)) return true;
            if (width > 0 && width <= 25) {
                if (headWidth >= 8 && width <= headWidth * .65) narrowRows++;
                else if (width >= headWidth) { headWidth = width; narrowRows = 0; }
            }
        }
        return false;
    }

    private static int centeredSpan(BufferedImage crop, int y) {
        if (!occupied(crop, 32, y)) return 0;
        int left = 64, right = -1;
        for (int x = 0; x < 64; x++) {
            if (occupied(crop, x, y)) {
                left = Math.min(left, x);
                right = x;
            }
        }
        return right-left+1;
    }

    private static boolean hasSeparatedLegs(BufferedImage crop, int y) {
        int leftLeg = 0, rightLeg = 0;
        for (int x = 0; x < 30; x++) {
            if (occupied(crop, x, y)) leftLeg++;
            if (occupied(crop, 63 - x, y)) rightLeg++;
        }
        for (int x = 30; x <= 33; x++) if (occupied(crop, x, y)) return false;
        return leftLeg >= 4 && rightLeg >= 4;
    }

    private static boolean opaqueCorners(BufferedImage crop) {
        int width = crop.getWidth(), height = crop.getHeight();
        int dx = Math.max(1, width / 24), dy = Math.max(1, height / 24);
        long opaque = 0;
        for (int y = 0; y < dy; y++) {
            for (int x = 0; x < dx; x++) {
                if ((crop.getRGB(x, y) >>> 24) > 224) opaque++;
                if ((crop.getRGB(width - 1 - x, y) >>> 24) > 224) opaque++;
                if ((crop.getRGB(x, height - 1 - y) >>> 24) > 224) opaque++;
                if ((crop.getRGB(width - 1 - x, height - 1 - y) >>> 24) > 224) opaque++;
            }
        }
        return opaque >= 4L * dx * dy * .98;
    }

    /** A flat-laid garment has comparable front/back proportions even with different prints or padding. */
    private static boolean matchingSilhouettes(BufferedImage front, BufferedImage back) {
        double ratio = ((double) front.getWidth() / front.getHeight()) / ((double) back.getWidth() / back.getHeight());
        if (ratio > 1.4 || ratio < 1 / 1.4) return false;
        int intersection = 0, union = 0;
        for (int y = 0; y < 64; y++) {
            for (int x = 0; x < 64; x++) {
                boolean left = occupied(front, x, y), right = occupied(back, x, y);
                if (left || right) union++;
                if (left && right) intersection++;
            }
        }
        return union > 0 && intersection >= union * .65;
    }

    private static boolean occupied(BufferedImage image, int x, int y) {
        return (image.getRGB((2 * x + 1) * image.getWidth() / 128, (2 * y + 1) * image.getHeight() / 128) >>> 24) > 96;
    }

    private static byte[] compose(BufferedImage front, BufferedImage back, boolean alignGarments) {
        var sheet = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_RGB);
        var graphics = sheet.createGraphics();
        try {
            graphics.setColor(Color.WHITE);
            graphics.fillRect(0, 0, SIZE, SIZE);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            int panel = SIZE / 2;
            if (alignGarments) {
                int margin = SIZE / 40;
                double widestRatio = Math.max((double) front.getWidth() / front.getHeight(), (double) back.getWidth() / back.getHeight());
                int height = (int) Math.min(SIZE - 2 * margin, (panel - 2 * margin) / widestRatio);
                int y = (SIZE - height) / 2;
                CommerceMockupComposer.contain(graphics, front, margin, y, panel - 2 * margin, height);
                CommerceMockupComposer.contain(graphics, back, panel + margin, y, panel - 2 * margin, height);
            } else {
                CommerceMockupComposer.contain(graphics, front, 0, 0, panel, SIZE);
                CommerceMockupComposer.contain(graphics, back, panel, 0, panel, SIZE);
            }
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
