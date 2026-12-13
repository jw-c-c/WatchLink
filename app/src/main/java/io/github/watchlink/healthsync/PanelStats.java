package io.github.watchlink.healthsync;

import android.content.*;
import android.util.AtomicFile;
import io.github.watchlink.alarm.probe.ProbeLog;
import java.io.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** One small, replaceable snapshot in OPPO private storage. Only SportDaemon writes. */
@androidx.annotation.RequiresApi(34)
public final class PanelStats {
    private static AtomicFile file(Context app) {
        return new AtomicFile(new File(app.getNoBackupFilesDir(),"watchlink_tile_v1"));
    }
    private static Properties read(AtomicFile file,String owner) throws IOException {
        Properties p = new Properties();
        try (var in = file.openRead()) { p.load(in); }
        catch (FileNotFoundException absent) { return p; }
        if (!owner.equals(p.getProperty("owner"))) p.clear();
        return p;
    }
    private static String owner(String grant,String account,String source) throws Exception {
        if (grant.isBlank() || source == null || source.isBlank()) throw new IllegalStateException();
        return HuaweiHealthReader.hash(grant + ":" + account + ":" + source);
    }
    public static void save(Context app,String grant,String account,SyncBatch batch) {
        try {
            var f = file(app);
            String id = owner(grant,account,batch.source());
            var p = read(f,id);
            p.setProperty("owner",id);
            merge(p,batch.records(),LocalDate.now());
            var out = f.startWrite();
            try { p.store(out,null); f.finishWrite(out); }
            catch (Exception e) { f.failWrite(out); throw e; }
        } catch (Exception e) { ProbeLog.info("PANEL_CACHE_SAVE_FAILED"); }
    }
    static void merge(Properties p,List<SyncRecord> rows,LocalDate today) {
        for (var r : rows) {
            String key = switch (r.kind()) {
                case SyncRecord.HEART -> "heart";
                case SyncRecord.OXYGEN -> "oxygen";
                case SyncRecord.STRESS -> "stress";
                default -> "";
            };
            if (!key.isEmpty() && r.start() >= Long.parseLong(p.getProperty(key+"Time","0"))) {
                p.setProperty(key+"Time",Long.toString(r.start()));
                p.setProperty(key,Long.toString(r.value()));
            }
            if (r.kind()==SyncRecord.ACTIVITY && today.equals(Instant.ofEpochMilli(r.start()).atZone(ZoneId.of(r.zone())).toLocalDate())) {
                p.setProperty("day",today.toString());
                p.setProperty("steps",Long.toString(r.value()));
                p.setProperty("kcal",Long.toString(Math.round(r.calories()/1000.0)));
            }
        }
        if (rows.stream().anyMatch(r -> r.kind()==SyncRecord.SLEEP))
            SleepTimeline.normalize(rows).stream().filter(n -> n.sleepMinutes()>0)
                .max(Comparator.comparing(SleepTimeline.Night::date).thenComparingLong(SleepTimeline.Night::sleepMinutes))
                .ifPresent(n -> {
                    p.setProperty("sleep",Long.toString(n.sleepMinutes()));
                    p.setProperty("sleepTime",Long.toString(n.end()));
                });
    }
    public static Map<String,String> load(Context app,ClassLoader loader,SharedPreferences prefs,String source) {
        if (!HealthSyncConfig.option(prefs,HealthSyncConfig.ENABLED,false) || source == null) return Map.of();
        try {
            String id = owner(prefs.getString(HealthSyncConfig.GRANT,""),
                    HuaweiHealthReader.hash(OHealthWriter.currentAccount(loader)),source);
            return format(read(file(app),id),HealthSyncConfig.mask(prefs),System.currentTimeMillis());
        } catch (Exception e) { ProbeLog.info("PANEL_CACHE_UNAVAILABLE"); return Map.of(); }
    }
    static Map<String,String> format(Properties p,int mask,long now) {
        var values = new HashMap<String,String>();
        var zone = ZoneId.systemDefault();
        if ((mask & 1<<SyncRecord.ACTIVITY)!=0 && Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString().equals(p.getProperty("day"))) {
            values.put("steps",p.getProperty("steps")+" 步");
            values.put("kcal",p.getProperty("kcal")+" 千卡");
        }
        var kinds = Map.of("heart",SyncRecord.HEART,"oxygen",SyncRecord.OXYGEN,"stress",SyncRecord.STRESS,"sleep",SyncRecord.SLEEP);
        kinds.forEach((key,kind) -> {
            long time = Long.parseLong(p.getProperty(key+"Time","0"));
            if ((mask & 1<<kind)==0 || time<=0 || time>now || now-time>8L*86400000) return;
            long v = Long.parseLong(p.getProperty(key));
            values.put(key,switch(key) {
                case "sleep" -> v/60+" 小时 "+v%60+" 分钟";
                case "heart" -> v+" 次/分";
                case "oxygen" -> v+"%";
                default -> v+" 分";
            });
            values.put(key+"Time",DateTimeFormatter.ofPattern("MM/dd HH:mm").format(Instant.ofEpochMilli(time).atZone(zone)));
        });
        return values;
    }
}
