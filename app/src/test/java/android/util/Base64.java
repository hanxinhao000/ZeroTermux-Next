package android.util;

/**
 * Unit tests run against the mockable android.jar, whose Base64 methods throw "not mocked".
 * The official Termux emulator decodes OSC 52 with this class, so the parity tests need it to
 * work; this is the platform's behaviour: whitespace is skipped, any other byte outside the
 * alphabet is an error, and the same flags select padding, wrapping and the URL-safe alphabet.
 */
public final class Base64 {
    public static final int DEFAULT = 0;
    public static final int NO_PADDING = 1;
    public static final int NO_WRAP = 2;
    public static final int CRLF = 4;
    public static final int URL_SAFE = 8;
    public static final int NO_CLOSE = 16;

    private static final char[] STANDARD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final char[] URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".toCharArray();

    private Base64() {
    }

    public static byte[] decode(String str, int flags) {
        return decode(str.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1), flags);
    }

    public static byte[] decode(byte[] input, int flags) {
        final boolean urlSafe = (flags & URL_SAFE) != 0;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(input.length * 3 / 4);
        int value = 0;
        int sextets = 0;
        boolean padded = false;
        for (byte raw : input) {
            int c = raw & 0xff;
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                continue;
            }
            if (c == '=') {
                padded = true;
                continue;
            }
            int d = digit(c, urlSafe);
            if (d < 0 || padded) {
                throw new IllegalArgumentException("bad base-64");
            }
            value = (value << 6) | d;
            sextets++;
            if (sextets == 4) {
                out.write(value >> 16);
                out.write(value >> 8);
                out.write(value);
                value = 0;
                sextets = 0;
            }
        }
        if (sextets == 1) {
            throw new IllegalArgumentException("bad base-64");
        } else if (sextets == 2) {
            out.write(value >> 4);
        } else if (sextets == 3) {
            out.write(value >> 10);
            out.write(value >> 2);
        }
        return out.toByteArray();
    }

    private static int digit(int c, boolean urlSafe) {
        if (c >= 'A' && c <= 'Z') return c - 'A';
        if (c >= 'a' && c <= 'z') return c - 'a' + 26;
        if (c >= '0' && c <= '9') return c - '0' + 52;
        if (c == (urlSafe ? '-' : '+')) return 62;
        if (c == (urlSafe ? '_' : '/')) return 63;
        return -1;
    }

    public static String encodeToString(byte[] input, int flags) {
        return new String(encode(input, flags), java.nio.charset.StandardCharsets.US_ASCII);
    }

    public static byte[] encode(byte[] input, int flags) {
        final char[] alphabet = (flags & URL_SAFE) != 0 ? URL : STANDARD;
        final boolean pad = (flags & NO_PADDING) == 0;
        final boolean wrap = (flags & NO_WRAP) == 0;
        final boolean crlf = (flags & CRLF) != 0;
        StringBuilder out = new StringBuilder();
        int lineLength = 0;
        for (int i = 0; i < input.length; i += 3) {
            int remaining = Math.min(3, input.length - i);
            int chunk = (input[i] & 0xff) << 16;
            if (remaining > 1) chunk |= (input[i + 1] & 0xff) << 8;
            if (remaining > 2) chunk |= input[i + 2] & 0xff;
            if (wrap && lineLength == 76) {
                out.append(crlf ? "\r\n" : "\n");
                lineLength = 0;
            }
            out.append(alphabet[(chunk >> 18) & 63]).append(alphabet[(chunk >> 12) & 63]);
            if (remaining > 1) {
                out.append(alphabet[(chunk >> 6) & 63]);
            } else if (pad) {
                out.append('=');
            }
            if (remaining > 2) {
                out.append(alphabet[chunk & 63]);
            } else if (pad) {
                out.append('=');
            }
            lineLength += 4;
        }
        if (wrap && input.length > 0 && (flags & NO_CLOSE) == 0) {
            out.append(crlf ? "\r\n" : "\n");
        }
        return out.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }
}
