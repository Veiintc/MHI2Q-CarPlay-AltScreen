package com.veintc.carplay.touchcursor;

/** Independent white cursor asset; no reference-firmware rendering dependencies. */
public final class WhiteDot {
    public static final int SIZE = 18;

    /** Prevent construction. Parameters: none. Returns: none. */
    private WhiteDot() { }

    /** Rasterize a white disk with transparent antialiased edges.
     * Parameters: none. Returns: straight RGBA8888 bytes, row-major. */
    public static byte[] rgba() {
        byte[] pixels = new byte[SIZE * SIZE * 4];
        int radius = SIZE * 4 - 4;
        for (int y = 0; y < SIZE; y++) {
            for (int x = 0; x < SIZE; x++) {
                int inside = 0;
                for (int sy = 0; sy < 4; sy++) {
                    for (int sx = 0; sx < 4; sx++) {
                        int dx = (x * 4 + sx) * 2 + 1 - SIZE * 4;
                        int dy = (y * 4 + sy) * 2 + 1 - SIZE * 4;
                        if (dx * dx + dy * dy <= radius * radius) inside++;
                    }
                }
                int index = (y * SIZE + x) * 4;
                pixels[index] = pixels[index + 1] = pixels[index + 2] = (byte) 255;
                pixels[index + 3] = (byte) ((inside * 255 + 8) / 16);
            }
        }
        return pixels;
    }
}
