package com.yingdao.aicommerce.product.application;

import java.awt.image.BufferedImage;
import java.util.Arrays;

/**
 * Some image providers render a transparency grid into RGB. Only the outside canvas can be removed.
 */
final class ProductFlatlayBackground {
    private ProductFlatlayBackground() {}

    static BufferedImage isolate(byte[] original, BufferedImage image, int[] pixels) {
        int w = image.getWidth(), h = image.getHeight();
        if (pixels.length > 4_194_304) throw uncertain();
        int[] tones = borderQuartiles(pixels, w, h);
        if (tones[0] >= 245) {
            return CommerceMockupComposer.decode(
                    CommerceArtworkMatte.prepareWhiteGarment(original).png());
        }
        int split = (tones[0] + tones[1]) / 2;
        if (tones[0] < 160 || tones[1] < 234 || tones[1] - tones[0] < 16) throw uncertain();
        int cell = checkerCell(pixels, w, h, split);
        if (cell == 0) throw uncertain();

        // A white fabric can match an individual light square. Require nearby evidence of BOTH
        // grid tones before crossing a pixel. Flood only from outside so enclosed ink stays intact.
        byte[] candidate = new byte[pixels.length];
        int[] dark = new int[(w + 1) * (h + 1)], light = new int[dark.length];
        for (int y = 0; y < h; y++) {
            int rowDark = 0, rowLight = 0;
            for (int x = 0; x < w; x++) {
                int index = y * w + x, level = pixels[index] >> 8 & 255;
                if (neutral(pixels[index], 16) && level >= tones[0] - 25) {
                    candidate[index] = 1;
                    if (level < split - 3) rowDark++;
                    if (level > split + 3) rowLight++;
                }
                int prefix = (y + 1) * (w + 1) + x + 1;
                dark[prefix] = dark[prefix - w - 1] + rowDark;
                light[prefix] = light[prefix - w - 1] + rowLight;
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int index = y * w + x;
                if (candidate[index] == 0) continue;
                int x0 = Math.max(0, x - cell),
                        x1 = Math.min(w, x + cell + 1),
                        y0 = Math.max(0, y - cell),
                        y1 = Math.min(h, y + cell + 1);
                int min = Math.max(1, (x1 - x0) * (y1 - y0) / 7);
                if (sum(dark, w + 1, x0, y0, x1, y1) < min
                        || sum(light, w + 1, x0, y0, x1, y1) < min) candidate[index] = 0;
            }
        }
        int[] queue = new int[pixels.length];
        int tail = 0;
        for (int x = 0; x < w; x++) {
            tail = enqueue(x, candidate, queue, tail);
            tail = enqueue((h - 1) * w + x, candidate, queue, tail);
        }
        for (int y = 0; y < h; y++) {
            tail = enqueue(y * w, candidate, queue, tail);
            tail = enqueue(y * w + w - 1, candidate, queue, tail);
        }
        for (int head = 0; head < tail; head++) {
            int i = queue[head], x = i % w;
            pixels[i] = 0;
            if (x > 0) tail = enqueue(i - 1, candidate, queue, tail);
            if (x + 1 < w) tail = enqueue(i + 1, candidate, queue, tail);
            if (i >= w) tail = enqueue(i - w, candidate, queue, tail);
            if (i + w < pixels.length) tail = enqueue(i + w, candidate, queue, tail);
        }
        removeGridSpecks(pixels, w, candidate, queue);
        var cutout = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        cutout.setRGB(0, 0, w, h, pixels, 0, w);
        return cutout;
    }

    /**
     * Compression noise can leave tiny gray islands well outside the shirt. A second object fails
     * closed.
     */
    private static void removeGridSpecks(int[] pixels, int width, byte[] unvisited, int[] queue) {
        for (int i = 0; i < pixels.length; i++)
            unvisited[i] = (byte) (pixels[i] >>> 24 == 0 ? 0 : 1);
        int garmentCount = 0, discarded = 0;
        for (int start = 0; start < pixels.length; start++) {
            if (unvisited[start] == 0) continue;
            int tail = enqueue(start, unvisited, queue, 0), gray = 0;
            for (int head = 0; head < tail; head++) {
                int i = queue[head], x = i % width;
                if (neutral(pixels[i], 20) && (pixels[i] >> 8 & 255) > 140) gray++;
                if (x > 0) tail = enqueue(i - 1, unvisited, queue, tail);
                if (x + 1 < width) tail = enqueue(i + 1, unvisited, queue, tail);
                if (i >= width) tail = enqueue(i - width, unvisited, queue, tail);
                if (i + width < pixels.length) tail = enqueue(i + width, unvisited, queue, tail);
            }
            if (tail >= pixels.length / 20) {
                garmentCount++;
            } else {
                if (tail > Math.max(12, pixels.length / 1500) || gray < tail * .95)
                    throw uncertain();
                discarded += tail;
                for (int head = 0; head < tail; head++) pixels[queue[head]] = 0;
            }
        }
        if (garmentCount != 1 || discarded > pixels.length / 100) throw uncertain();
    }

    private static int enqueue(int i, byte[] candidate, int[] queue, int tail) {
        if (candidate[i] == 1) {
            candidate[i] = 0;
            queue[tail++] = i;
        }
        return tail;
    }

    private static int sum(int[] prefix, int stride, int x0, int y0, int x1, int y1) {
        return prefix[y1 * stride + x1]
                - prefix[y1 * stride + x0]
                - prefix[y0 * stride + x1]
                + prefix[y0 * stride + x0];
    }

    private static int[] borderQuartiles(int[] pixels, int w, int h) {
        int[] border = new int[2 * w + 2 * h];
        int count = 0;
        for (int x = 0; x < w; x++) {
            border[count++] = pixels[x];
            border[count++] = pixels[(h - 1) * w + x];
        }
        for (int y = 0; y < h; y++) {
            border[count++] = pixels[y * w];
            border[count++] = pixels[y * w + w - 1];
        }
        for (int i = 0; i < count; i++) {
            if (!neutral(border[i], 10) || border[i] >>> 24 < 250) throw uncertain();
            border[i] = border[i] >> 8 & 255;
        }
        Arrays.sort(border);
        return new int[] {border[count / 4], border[3 * count / 4]};
    }

    private static boolean neutral(int p, int tolerance) {
        int r = p >> 16 & 255, g = p >> 8 & 255, b = p & 255;
        return Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b)) <= tolerance;
    }

    /**
     * Real checker squares invert across either axis and repeat on the diagonal, in every corner.
     */
    private static int checkerCell(int[] p, int w, int h, int split) {
        int patch = Math.min(100, Math.min(w, h) / 7);
        int best = 0;
        double bestScore = .73;
        for (int cell = 2; cell <= Math.min(40, patch / 2); cell++) {
            double leastScore = 1;
            for (int y0 : new int[] {0, h - patch})
                for (int x0 : new int[] {0, w - patch}) {
                    int matches = 0, count = 0;
                    for (int y = y0; y < y0 + patch - cell; y += 2)
                        for (int x = x0; x < x0 + patch - cell; x += 2) {
                            int i = y * w + x;
                            boolean bit = (p[i] >> 8 & 255) > split;
                            if (bit != ((p[i + cell] >> 8 & 255) > split)) matches++;
                            if (bit != ((p[i + cell * w] >> 8 & 255) > split)) matches++;
                            if (bit == ((p[i + cell * w + cell] >> 8 & 255) > split)) matches++;
                            count += 3;
                        }
                    leastScore = Math.min(leastScore, (double) matches / count);
                }
            if (leastScore > bestScore) {
                bestScore = leastScore;
                best = cell;
            }
        }
        return best;
    }

    private static IllegalArgumentException uncertain() {
        return new IllegalArgumentException("规格图缺少可信的透明、纯白或灰白棋盘背景");
    }
}
