package io.github.watchlink.live;

import org.junit.Test;
import static org.junit.Assert.*;

public class LiveSummaryGateTest {
    private LiveWindowPayload card(String source, String key) {
        return new LiveWindowPayload(source, key, "com.example.delivery", "Order", "In transit",
                "Order", "Arriving", LiveWindowPayload.EVENT_DELIVERY, 10, LiveWindowPayload.OP_CREATE);
    }

    @Test public void updatesAndRetriesDoNotFloodTheWatch() {
        var gate = new LiveSummaryGate();
        var first = card("UMS", "first");
        assertTrue(gate.admit(first, 0));
        assertFalse(gate.admit(card("UMS", "second"), 14999));
        assertTrue(gate.admit(card("UMS", "second"), 15000));
        assertFalse(gate.admit(first.withOperation(LiveWindowPayload.OP_UPDATE), 1799999));
        assertTrue(gate.admit(first, 1800000));
    }

    @Test public void ignoreClosesAndNativeNotificationSources() {
        var gate = new LiveSummaryGate();
        assertFalse(gate.admit(card("DAEMON", "a"), 0));
        assertFalse(gate.admit(card("UMS", "a").withOperation(LiveWindowPayload.OP_CLOSE), 0));
        assertTrue(gate.admit(card("UMS", "a"), 0));
    }
}
