package io.github.watchlink.healthsync;

import android.content.*;
import io.github.watchlink.alarm.probe.ProbeLog;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Worker-only, read-only view of the signed-in OPPO account. No cross-process file cache. */
@androidx.annotation.RequiresApi(34)
public final class PanelStats {
    @FunctionalInterface interface Query { long[] first(String kind,String sql,String... args) throws Exception; }
    @FunctionalInterface public interface Service { long[] latest(String kind,String uid,long now) throws Exception; }
    public static Map<String,String> load(Context app,ClassLoader loader,SharedPreferences prefs,Service service) {
        if (!HealthSyncConfig.option(prefs,HealthSyncConfig.ENABLED,false)) return Map.of();
        try {
            String account=OHealthWriter.currentAccount(loader);
            String grant=prefs.getString(HealthSyncConfig.GRANT,"");
            if (grant.isBlank()) return Map.of();
            long now=System.currentTimeMillis();
            Set<String> keys=new HashSet<>();
            for (var card:PanelLayout.parse(prefs.getString(PanelLayout.PREF,"")))
                if (card.visible()) keys.add(card.key());
            var result=read((kind,sql,args)->{
                try {
                    long[] row=service.latest(kind,account,now);
                    if (row!=null) return row;
                } catch (Exception missing) { ProbeLog.info("PANEL_OPPO_API_FALLBACK kind="+kind); }
                try (var c=HostDatabase.ohealth(loader,app).query(sql,args)) {
                    if (!c.moveToFirst()) return null;
                    return new long[]{c.isNull(0)?-1:c.getLong(0),c.isNull(1)?-1:c.getLong(1)};
                }
            }, account,keys,now,ZoneId.systemDefault());
            if (!account.equals(OHealthWriter.currentAccount(loader)) ||
                    !grant.equals(prefs.getString(HealthSyncConfig.GRANT,"")) ||
                    !HealthSyncConfig.option(prefs,HealthSyncConfig.ENABLED,false)) return Map.of();
            ProbeLog.info("PANEL_OPPO_READ_OK");
            return result;
        } catch (Exception | LinkageError e) {
            ProbeLog.info("PANEL_OPPO_READ_FAILED error="+e.getClass().getSimpleName());
            return Map.of();
        }
    }
    private static long[] row(Query db,String kind,String sql,String... args) {
        try { return db.first(kind,sql,args); }
        catch (Exception e) {
            ProbeLog.info("PANEL_OPPO_QUERY_FAILED kind="+kind+" error="+e.getClass().getSimpleName());
            return null;
        }
    }
    static Map<String,String> read(Query db,String account,Set<String> keys,long now,ZoneId zone) {
        var out=new HashMap<String,String>();
        var date=Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        if (keys.contains("steps") || keys.contains("kcal")) {
            // Prefer OPPO's merged day, otherwise use a single WatchLink daily total. Never sum both.
            long[] day=row(db,"activity","SELECT total_steps,total_calories FROM DBSportDataStat WHERE ssoid=? AND date=? "+
                    "AND (sport_mode=-2 OR (sport_mode=-3 AND device_unique_id LIKE 'WatchLink:%')) "+
                    "ORDER BY sport_mode DESC,total_steps DESC LIMIT 1",account,date.format(DateTimeFormatter.BASIC_ISO_DATE));
            if (day!=null) {
                if (keys.contains("steps") && day[0]>=0) out.put("steps",day[0]+" 步");
                if (keys.contains("kcal") && day[1]>=0) out.put("kcal",Math.round(day[1]/1000.0)+" 千卡");
            }
        }
        var fields=Map.of("sleep","total_sleep_time FROM DBSleepDayStat",
                "heart","heart_rate_value FROM DBHeartRate",
                "stress","stress_value FROM DBStressTable",
                "oxygen","blood_oxygen_saturation_value FROM DBBloodOxygenSaturation");
        for (var entry:fields.entrySet()) {
            String key=entry.getKey();
            if (!keys.contains(key)) continue;
            boolean sleep=key.equals("sleep");
            String time=sleep?"sleep_out_timestamp":"data_created_timestamp";
            String filter=sleep?"total_sleep_time>0":"display=1";
            long[] r=row(db,key,"SELECT "+time+","+entry.getValue()+" WHERE ssoid=? AND "+filter+
                    " AND "+time+" BETWEEN ? AND ? ORDER BY "+time+" DESC LIMIT 1",
                    account,Long.toString(now-8L*86400000),Long.toString(now));
            if (r==null || r[0]>now || r[0]<now-8L*86400000 || r[1]<=0) continue;
            long v=r[1];
            if (v>(sleep?1440:key.equals("heart")?250:100)) continue;
            out.put(key,switch(key) {
                case "sleep" -> v/60+" 小时 "+v%60+" 分钟";
                case "heart" -> v+" 次/分";
                case "oxygen" -> v+"%";
                default -> v+" 分";
            });
            out.put(key+"Time",DateTimeFormatter.ofPattern("MM/dd HH:mm").withZone(zone).format(Instant.ofEpochMilli(r[0])));
        }
        return out;
    }
}
