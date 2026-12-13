package io.github.watchlink.live;

import org.junit.Test;
import static org.junit.Assert.*;

public class LiveSummaryGateTest {
    private final LiveSummaryGate gate = new LiveSummaryGate();
    private LiveWindowPayload card(String key, String text, int progress) {
        return new LiveWindowPayload("UMS", key, "com.example.delivery", "外卖", text,
                "配送", text, LiveWindowPayload.EVENT_DELIVERY, progress, LiveWindowPayload.OP_UPDATE)
                .withBusinessKind("DELIVERY");
    }

    @Test public void promptUsesParsedSceneAndPreservesProgress() {
        var c = card("order", "配送中", 35);
        assertEquals("flight", LiveSummaryGate.promptType(c.withBusinessKind("FLIGHT")));
        assertEquals("train", LiveSummaryGate.promptType(c.withBusinessKind("TRAIN")));
        assertEquals("warm_remind", LiveSummaryGate.promptType(c));
        assertEquals("warm_remind", LiveSummaryGate.promptType(card("other", "航班 火车", 80)));
        assertEquals("外卖 · 配送中 · 35%", LiveSummaryGate.promptText(c));
        assertEquals("外卖 80%", LiveSummaryGate.promptText(card("p", "外卖 80%", 80)));
    }

    @Test public void firstFramesAreIndependentAndRetriesAreSuppressed() {
        var first = card("first", "预计10分钟", 10);
        gate.offer(first, 0);
        gate.offer(card("second", "预计12分钟", 10), 0);
        assertEquals(2, gate.drain(0).size());
        gate.offer(first, 60000);
        assertEquals(-1, gate.delay(60000));
    }

    @Test public void latestEtaWinsAndImportantChangesBypassMinorDelay() {
        gate.offer(card("order", "预计10分钟", 10), 0);
        gate.drain(0);
        gate.offer(card("order", "预计9分钟", 11), 1000);
        assertEquals(59000, gate.delay(1000));
        gate.offer(card("order", "预计8分钟", 12), 2000);
        assertEquals(3000, gate.delay(2000));
        gate.offer(card("order", "已送达", 100), 3000);
        assertEquals("已送达", gate.drain(5000).get(0).text());
        assertTrue(gate.drain(60000).isEmpty());
    }

    @Test public void minorProgressEventuallyFlushesAndReversionCancels() {
        var first = card("order","配送中",10);
        gate.offer(first, 0);
        gate.drain(0);
        gate.offer(card("order","配送中",11), 4000);
        gate.offer(first, 4500);
        assertEquals(-1, gate.delay(4500));
        gate.offer(card("order","配送中",12), 5000);
        assertEquals("配送中 · 12%", LiveSummaryGate.body(gate.drain(60000).get(0)));
        gate.offer(card("order","配送中",17), 65000);
        assertEquals(1, gate.drain(65000).size());
    }

    @Test public void closeCancelsPendingAndDaemonDoesNotMirror() {
        var first = card("order","配送中",10);
        gate.offer(first, 0);
        gate.drain(0);
        gate.offer(card("order","配送中",11), 1000);
        gate.offer(first.withOperation(LiveWindowPayload.OP_CLOSE), 2000);
        gate.offer(new LiveWindowPayload("DAEMON","a","com.example.delivery","a","b","","",
                LiveWindowPayload.EVENT_DELIVERY,10,LiveWindowPayload.OP_CREATE), 3000);
        assertEquals(-1, gate.delay(3000));
        assertTrue(gate.drain(60000).isEmpty());
    }
}
