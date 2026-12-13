package io.github.watchlink.healthsync;

import java.util.*;

public record PanelLayout(String key, String title, boolean visible) {
    public static final String PREF = "watchlink_tile_cards_v1";
    public static final String SCALE = "watchlink_tile_scale_v1";
    public static final int MIN_SCALE=80, MAX_SCALE=120, DEFAULT_SCALE=100, STEP=5;
    public static int scale(int percent) {
        return percent>=MIN_SCALE && percent<=MAX_SCALE && percent%STEP==0 ? percent : DEFAULT_SCALE;
    }
    /** 100% is three quarters of the original two-column side, before applying the COUI inset. */
    public static int side(int width,int gap,int inset,int percent) {
        int available=Math.max(0,width-gap);
        int requested=Math.round(available*0.375f*scale(percent)/100f);
        return Math.max(0,Math.min(requested,available/2-inset));
    }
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
    /** A full-width battery chart breaks a pair without changing the chosen order. */
    public static List<List<PanelLayout>> rows(String raw) {
        List<List<PanelLayout>> rows=new ArrayList<>();
        PanelLayout left=null;
        for (var item:parse(raw)) {
            if (!item.visible()) continue;
            if (item.key().equals("battery")) {
                if (left!=null) rows.add(List.of(left));
                left=null;
                rows.add(List.of(item));
            } else if (left==null) left=item;
            else {
                rows.add(List.of(left,item));
                left=null;
            }
        }
        if (left!=null) rows.add(List.of(left));
        return List.copyOf(rows);
    }
    public String encode() { return (visible ? "" : "-") + key; }
}
