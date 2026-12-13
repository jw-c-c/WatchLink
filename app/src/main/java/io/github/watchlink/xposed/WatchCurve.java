package io.github.watchlink.xposed;

import android.content.Context;
import android.os.Bundle;
import java.util.*;
import io.github.watchlink.alarm.probe.ProbeLog;

/** Events only. A level increase alone never establishes a charge session. */
final class WatchCurve {
    private static final String FILE = "watchlink_curve_v1";
    static long[] append(long[] old,long now,int level) {
        if (level < 0 || level > 100) return old;
        if (old.length>0) {
            long last=old[old.length-1];
            if (last/128>now) old=new long[0];
            else if (last%128==level && now-last/128<3600000) return old;
        }
        int first=Math.max(0,old.length-239);
        while (first<old.length && now-old[first]/128>14L*86400000) first++;
        long[] result=Arrays.copyOfRange(old,first,old.length+1);
        result[result.length-1]=now*128+level;
        return result;
    }
    private static long[] decode(String raw) {
        if (raw.isEmpty()) return new long[0];
        return Arrays.stream(raw.split(",")).mapToLong(Long::parseLong).toArray();
    }
    static synchronized void record(Context app,String id,int level,Boolean state) {
        if (id.isEmpty()) return;
        try {
            var prefs=app.getSharedPreferences(FILE,0);
            boolean same=id.equals(prefs.getString("id",""));
            var edit=prefs.edit();
            if (!same) edit.clear().putString("id",id);
            long now=System.currentTimeMillis();
            if (state!=null) {
                if (!state && same && prefs.getBoolean("charging",false))
                    edit.putLong("end",now).putInt("level",level);
                edit.putBoolean("charging",state);
            } else {
                long[] old=decode(same?prefs.getString("points",""):"");
                long[] points=append(old,now,level);
                if (points==old) return;
                StringJoiner encoded=new StringJoiner(",");
                for (long p:points) encoded.add(Long.toString(p));
                edit.putString("points",encoded.toString());
            }
            edit.apply();
        } catch (RuntimeException ignored) { ProbeLog.info("PANEL_CURVE_UNAVAILABLE"); }
    }
    static synchronized void attach(Context app,String id,Bundle out) {
        var prefs=app.getSharedPreferences(FILE,0);
        if (!id.equals(prefs.getString("id",""))) return;
        out.putLongArray("curve",decode(prefs.getString("points","")));
        out.putBoolean("pendingUnplug",prefs.getBoolean("charging",false));
        out.putLong("end",prefs.getLong("end",0));
        out.putInt("level",prefs.getInt("level",-1));
    }
}
