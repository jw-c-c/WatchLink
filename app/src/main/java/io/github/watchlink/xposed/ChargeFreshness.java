package io.github.watchlink.xposed;

/** Monotonic clock only. An expired positive is unknown, never an unplug event. */
final class ChargeFreshness {
    private long checkMs=15_000, recheckMs=15_000, expireMs=45_000;
    synchronized void configure(long check,long recheck) {
        checkMs=check;
        recheckMs=recheck;
        expireMs=recheck+Math.min(30_000,2*recheck);
    }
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
        long gap = interactive ? 2_500 : (positive ? recheckMs : checkMs);
        if (now - Math.max(observed,requested) < gap && Math.max(observed,requested) >= 0) return false;
        requested = now;
        return true;
    }
    synchronized boolean expired(long now) {
        return positive && now - observed >= expireMs;
    }
    synchronized long nextDelay(long now) {
        if (!positive || expired(now)) return -1;
        long age = now - observed;
        return age < recheckMs ? recheckMs - age : expireMs - age;
    }
}
