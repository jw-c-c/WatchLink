package io.github.watchlink.live;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Latest-only per card. Compare against the last emitted summary, not a suppressed update. */
public final class LiveSummaryGate {
    private static final long IMPORTANT_MS = 5_000, MINOR_MS = 60_000;
    private static final class Entry {
        LiveWindowPayload sent, pending;
        long last, due;
    }
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>();

    public synchronized void offer(LiveWindowPayload card, long now) {
        String key = card.stableKey();
        if (card.operation() == LiveWindowPayload.OP_CLOSE || !LiveWindowPayload.SOURCE_UMS.equals(card.source())) {
            entries.remove(key);
            return;
        }
        if (card.isGameFlashback() || !card.isValidForOpenOrUpdate()) return;
        Entry e = entries.computeIfAbsent(key, ignored -> new Entry());
        if (entries.size() > LiveWindowTracker.MAX_ACTIVE) entries.remove(entries.keySet().iterator().next());
        if (e.sent != null && e.sent.title().equals(card.title()) && body(e.sent).equals(body(card))) {
            e.pending = null;
            return;
        }
        e.pending = card;
        e.due = e.sent == null ? now : e.last +
                (LiveSemanticThrottle.immediate(e.sent, card) ? IMPORTANT_MS : MINOR_MS);
    }

    public static String promptType(LiveWindowPayload card) {
        return switch (card.businessKind()) {
            case "FLIGHT" -> "flight";
            case "TRAIN" -> "train";
            default -> "warm_remind";
        };
    }

    public static String promptText(LiveWindowPayload card) {
        String title = card.title();
        String detail = body(card);
        if (detail.isBlank() || title.equals(detail)) return title;
        if (title.isBlank() || detail.startsWith(title)) return detail;
        return title + " · " + detail;
    }

    public static String body(LiveWindowPayload card) {
        String text = card.text().isEmpty() ? card.capsuleContent() : card.text();
        return card.progress() < 0 || text.contains("%") || text.contains("％")
                ? text : text + " · " + card.progress() + "%";
    }

    public synchronized List<LiveWindowPayload> drain(long now) {
        List<LiveWindowPayload> result = new ArrayList<>();
        for (Entry e : entries.values()) {
            if (e.pending == null || e.due > now) continue;
            result.add(e.pending);
            e.sent = e.pending;
            e.pending = null;
            e.last = now;
        }
        return result;
    }

    public synchronized long delay(long now) {
        long due = Long.MAX_VALUE;
        for (Entry e : entries.values()) if (e.pending != null) due = Math.min(due, e.due);
        return due == Long.MAX_VALUE ? -1 : Math.max(0, due - now);
    }
    public synchronized void clear() { entries.clear(); }
}
