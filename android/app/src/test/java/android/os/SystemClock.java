package android.os;

import java.util.concurrent.TimeUnit;

/** Monotonic timestamp for native Media3 exceptions in JVM tests. */
public final class SystemClock {
    private SystemClock() {}

    public static long elapsedRealtime() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }
}
