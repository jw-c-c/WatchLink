package io.github.watchlink.live;

import java.util.LinkedHashMap;

/** Worker-confined. Keep only opaque IDs. Never queue stale progress for later delivery. */
public final class LiveSummaryGate {
    private final LinkedHashMap<Integer, Long> seen = new LinkedHashMap<>();
    private long next;

    public boolean admit(LiveWindowPayload card, long now) {
        if (!LiveWindowPayload.SOURCE_UMS.equals(card.source()) || card.isGameFlashback()
                || card.operation() == LiveWindowPayload.OP_CLOSE || !card.isValidForOpenOrUpdate()
                || now < next) return false;
        int id = card.notificationId();
        Long previous = seen.get(id);
        if (previous != null && now - previous < 30 * 60_000L) return false;
        seen.put(id, now);
        if (seen.size() > 128) seen.remove(seen.keySet().iterator().next());
        next = now + 15_000L;
        return true;
    }
}
