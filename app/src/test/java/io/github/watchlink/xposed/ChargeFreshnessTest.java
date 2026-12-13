package io.github.watchlink.xposed;

import org.junit.Test;
import static org.junit.Assert.*;

public class ChargeFreshnessTest {
    @Test public void panelDoesNotDependOnBatteryTimestamp() {
        var c = new ChargeFreshness();
        assertTrue(c.begin(0, false));
        c.observe(false, 100);
        assertFalse(c.begin(2599, true));
        assertFalse(c.begin(2600, false));
        assertTrue(c.begin(2600, true));
        assertFalse(c.begin(2601, true));
        assertTrue(c.begin(17600, false));
        assertEquals(-1, c.nextDelay(17600));
    }
    @Test public void noReplyStopsChecksAndExpiresOnlyTheIndicator() {
        var c = new ChargeFreshness();
        c.observe(true, 123);
        assertEquals(90000, c.nextDelay(123));
        assertTrue(c.begin(90123, false));
        assertEquals(60000, c.nextDelay(90123));
        assertFalse(c.expired(150122));
        assertTrue(c.expired(150123));
        assertEquals(-1, c.nextDelay(150123));
        c.observe(true, 150124);
        assertFalse(c.expired(150124));
        assertEquals(90000, c.nextDelay(150124));
        c.observe(false, 150125);
        assertEquals(-1, c.nextDelay(150125));
        assertFalse(c.expired(999999));
    }
    @Test public void deviceChangeDropsOldChargeAndThrottle() {
        var c = new ChargeFreshness();
        c.observe(true, 300);
        c.reset();
        assertEquals(-1, c.nextDelay(301));
        assertTrue(c.begin(301, false));
    }
}
