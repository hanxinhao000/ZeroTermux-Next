package android.os;

/**
 * JVM stand-in for the one framework call the official terminal emulator makes on the paths the
 * parity tests run (TerminalBuffer stamps its rows with uptimeMillis). Unit tests see the
 * android.jar stubs, which throw "not mocked"; this class shadows the stub on the test classpath
 * only, so nothing in the APK changes and other tests get a real clock.
 */
public final class SystemClock {
    private static final long START_NANOS = System.nanoTime();

    private SystemClock() {
    }

    public static long uptimeMillis() {
        return (System.nanoTime() - START_NANOS) / 1_000_000L;
    }

    public static long elapsedRealtime() {
        return uptimeMillis();
    }
}
