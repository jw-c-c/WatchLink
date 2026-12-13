package io.github.watchlink.xposed;

import org.junit.Test;
import static org.junit.Assert.*;

public class ChargeFreshnessTest {
    @Test public void customIntervalsAreIndependentAndBounded() {
        var c=new ChargeFreshness();
        c.configure(60000,5000);
        c.observe(false,0);
        assertFalse(c.begin(59000,false));
        assertTrue(c.begin(60000,false));
        c.observe(true,60000);
        assertEquals(5000,c.nextDelay(60000));
        assertTrue(c.begin(65000,false));
        assertTrue(c.expired(75000));
        var battery=io.github.watchlink.setup.WatchLinkPrefs.WatchInterval.BATTERY;
        assertEquals(60,battery.validSeconds(2));
        assertEquals(3600,battery.validSeconds(3600));
        assertEquals(60,battery.validSeconds(3601));
    }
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
        assertEquals(15000, c.nextDelay(123));
        assertTrue(c.begin(15123, false));
        assertEquals(30000, c.nextDelay(15123));
        assertFalse(c.expired(45122));
        assertTrue(c.expired(45123));
        assertEquals(-1, c.nextDelay(45123));
        c.observe(true, 45124);
        assertFalse(c.expired(45124));
        assertEquals(15000, c.nextDelay(45124));
        c.observe(false, 45125);
        assertEquals(-1, c.nextDelay(45125));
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
