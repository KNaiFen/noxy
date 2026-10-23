package me.cortex.voxy.client.core.model;

import java.util.Arrays;

/** Bounded axis-aligned geometry extracted once from the existing bake depth. */
final class ModelFaceLayers {
    static int[] split(ColourDepthTextureData texture, int checkMode) {
        int[] pixels = new int[256];
        Arrays.fill(pixels, -1);
        long depths = 0;
        for (int i = 0; i < pixels.length; i++) {
            if (!TextureUtils.wasPixelWritten(texture, checkMode, i)) continue;
            int raw = texture.depth()[i] >>> 8;
            int depth = (int) Math.round(raw * (64.0 / 16777215.0));
            // A sloped or out-of-block model is not a set of discrete planes.
            if (depth > 62 || Math.abs(raw - depth * (16777215.0 / 64.0)) > 4) return null;
            pixels[i] = depth;
            depths |= 1L << depth;
        }
        int count = Long.bitCount(depths);
        if (count < 2 || count > 4) return null;

        int[] rectangles = new int[16];
        int size = 0;
        for (int i = 0; i < pixels.length; i++) {
            int depth = pixels[i];
            if (depth < 0) continue;
            if (size == rectangles.length) return null;
            int x = i & 15, y = i >>> 4, endX = x + 1, endY = y + 1;
            while (endX < 16 && pixels[y * 16 + endX] == depth) endX++;
            rows: while (endY < 16) {
                for (int xx = x; xx < endX; xx++) {
                    if (pixels[endY * 16 + xx] != depth) break rows;
                }
                endY++;
            }
            for (int yy = y; yy < endY; yy++) Arrays.fill(pixels, yy * 16 + x, yy * 16 + endX, -1);
            rectangles[size++] = x | ((endX - 1) << 4) | (y << 8) | ((endY - 1) << 12) | (depth << 16);
        }
        return Arrays.copyOf(rectangles, size);
    }
}
