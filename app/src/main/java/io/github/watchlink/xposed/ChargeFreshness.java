package io.github.watchlink.xposed;

/** Monotonic clock only. An expired positive is unknown, never an unplug event. */
final class ChargeFreshness {
    static final long RECHECK_MS = 90_000;
    private static final long EXPIRE_MS = 150_000;
    private long observed = -1, requested = -1;
    private boolean positive;

    synchronized void reset() {
        observed = requested = -1;
        positive = false;
    }
    synchronized void observe(boolean charging, long now) {
        positive = charging;
        observed = now;
    }
    synchronized boolean begin(long now, boolean interactive) {
        long gap = interactive ? 2_500 : 15_000;
        if (now - Math.max(observed,requested) < gap && Math.max(observed,requested) >= 0) return false;
        requested = now;
        return true;
    }
    synchronized boolean expired(long now) {
        return positive && now - observed >= EXPIRE_MS;
    }
    synchronized long nextDelay(long now) {
        if (!positive || expired(now)) return -1;
        long age = now - observed;
        return age < RECHECK_MS ? RECHECK_MS - age : EXPIRE_MS - age;
    }
}
