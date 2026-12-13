package io.github.watchlink.healthsync;

import java.util.*;

public record PanelLayout(String key, String title, boolean visible) {
    public static final String PREF = "watchlink_tile_cards_v1";
    private static final List<String> KEYS = List.of("steps","kcal","sleep","heart","oxygen","stress","battery");
    private static final List<String> TITLES = List.of("步数","活动消耗热量","睡眠","心率","血氧","压力","手表耗电曲线");

    public static List<PanelLayout> parse(String raw) {
        var cards = new LinkedHashMap<String,PanelLayout>();
        for (String item : ((raw == null ? "" : raw) + "," + String.join(",", KEYS)).split(",")) {
            boolean visible = !item.startsWith("-");
            String key = visible ? item : item.substring(1);
            int i = KEYS.indexOf(key);
            if (i >= 0) cards.putIfAbsent(key, new PanelLayout(key, TITLES.get(i), visible));
        }
        return List.copyOf(cards.values());
    }
    public String encode() { return (visible ? "" : "-") + key; }
}
