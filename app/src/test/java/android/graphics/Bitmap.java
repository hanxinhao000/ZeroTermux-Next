package android.graphics;

/**
 * Unit tests run against the mockable android.jar, whose Bitmap methods throw "not mocked".
 * The official Termux emulator draws Sixel pictures into a Bitmap, and the parity tests read the
 * pixels back, so this keeps them in an int array: the part of the platform class they use,
 * ARGB_8888 only, no scaling and no compression.
 */
public final class Bitmap {
    public enum Config { ARGB_8888, RGB_565 }

    private final int width;
    private final int height;
    private final int[] pixels;

    private Bitmap(int width, int height, int[] pixels) {
        this.width = width;
        this.height = height;
        this.pixels = pixels;
    }

    public static Bitmap createBitmap(int width, int height, Config config) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("width and height must be > 0");
        return new Bitmap(width, height, new int[width * height]);
    }

    public static Bitmap createBitmap(Bitmap source, int x, int y, int width, int height) {
        if (x < 0 || y < 0 || width <= 0 || height <= 0 || x + width > source.width || y + height > source.height) {
            throw new IllegalArgumentException("x, y, width, height must be inside the source");
        }
        int[] copy = new int[width * height];
        for (int row = 0; row < height; row++) {
            System.arraycopy(source.pixels, (y + row) * source.width + x, copy, row * width, width);
        }
        return new Bitmap(width, height, copy);
    }

    public static Bitmap createBitmap(int[] colors, int width, int height, Config config) {
        if (width <= 0 || height <= 0) throw new IllegalArgumentException("width and height must be > 0");
        return new Bitmap(width, height, colors.clone());
    }

    public static Bitmap createScaledBitmap(Bitmap source, int width, int height, boolean filter) {
        throw new UnsupportedOperationException("scaling is not part of this test copy");
    }

    public Bitmap copy(Config config, boolean mutable) {
        return new Bitmap(width, height, pixels.clone());
    }

    public void recycle() {
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public int getAllocationByteCount() {
        return width * height * 4;
    }

    public void eraseColor(int color) {
        java.util.Arrays.fill(pixels, color);
    }

    public int getPixel(int x, int y) {
        return pixels[y * width + x];
    }

    public void setPixel(int x, int y, int color) {
        pixels[y * width + x] = color;
    }

    public void getPixels(int[] into, int offset, int stride, int x, int y, int w, int h) {
        for (int row = 0; row < h; row++) {
            System.arraycopy(pixels, (y + row) * width + x, into, offset + row * stride, w);
        }
    }

    public void setPixels(int[] from, int offset, int stride, int x, int y, int w, int h) {
        for (int row = 0; row < h; row++) {
            System.arraycopy(from, offset + row * stride, pixels, (y + row) * width + x, w);
        }
    }
}
