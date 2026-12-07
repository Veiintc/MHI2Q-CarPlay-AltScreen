import com.veintc.carplay.touchcursor.WhiteDot;
import java.io.FileOutputStream;

/** Geometry/alpha contract for the actual Java-generated cursor asset. */
public final class WhiteDotTest {
    /** Check an invariant. Parameters: condition/message. Returns: none; throws on failure. */
    private static void require(boolean value, String message) {
        if (!value) throw new IllegalStateException(message);
    }

    /** Read unsigned alpha. Parameters: RGBA image/x/y. Returns: alpha 0..255. */
    private static int alpha(byte[] pixels, int x, int y) {
        return pixels[(y * WhiteDot.SIZE + x) * 4 + 3] & 255;
    }

    /** Validate the disk and export its exact bytes. Parameters: output path in args[0]. Returns: none. */
    public static void main(String[] args) throws Exception {
        byte[] pixels = WhiteDot.rgba();
        int edge = WhiteDot.SIZE - 1, middle = WhiteDot.SIZE / 2;
        require(WhiteDot.SIZE == 18 && pixels.length == 18 * 18 * 4, "18px RGBA dimensions");
        require(alpha(pixels, 0, 0) == 0 && alpha(pixels, edge, edge) == 0, "no square backdrop");
        require(alpha(pixels, middle - 1, middle - 1) == 255 && alpha(pixels, middle, middle) == 255, "opaque white centre");
        int visible = 0, soft = 0;
        for (int y = 0; y < WhiteDot.SIZE; y++) {
            for (int x = 0; x < WhiteDot.SIZE; x++) {
                int a = alpha(pixels, x, y);
                if (a > 0) visible++;
                if (a > 0 && a < 255) soft++;
                int i = (y * WhiteDot.SIZE + x) * 4;
                require((pixels[i] & 255) == 255 && (pixels[i + 1] & 255) == 255 &&
                        (pixels[i + 2] & 255) == 255, "white RGB");
                require(a == alpha(pixels, edge - x, y) && a == alpha(pixels, x, edge - y)
                        && a == alpha(pixels, y, x), "symmetric circle");
            }
        }
        require(visible > 190 && visible < 260 && soft > 0, "circular coverage and antialiasing");
        FileOutputStream output = new FileOutputStream(args[0]);
        try { output.write(pixels); } finally { output.close(); }
        System.out.println("WHITE_DOT_GEOMETRY_PASS size=" + WhiteDot.SIZE + " rgba=" + pixels.length);
    }
}
