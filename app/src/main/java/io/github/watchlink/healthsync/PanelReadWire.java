package io.github.watchlink.healthsync;

import android.app.BroadcastOptions;
import android.content.*;
import android.os.*;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.alarm.probe.ProbeLog;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;

/** Same-UID, one-shot fallback to the database owner. No user-supplied SQL or identifiers. */
@androidx.annotation.RequiresApi(34)
public final class PanelReadWire {
    public static final String ACTION=BuildConfig.APPLICATION_ID+".healthsync.PANEL_READ";
    static String proof(String nonce,String grant,String account) throws Exception {
        return HuaweiHealthReader.hash(nonce+"\n"+grant+"\n"+account);
    }
    static Map<String,String> request(Context app,String account,String grant) throws Exception {
        String nonce=UUID.randomUUID().toString();
        var pending=new CompletableFuture<Map<String,String>>();
        Binder callback=new Binder() {
            @Override protected boolean onTransact(int code,Parcel in,Parcel reply,int flags) {
                if (code!=1 || Binder.getCallingUid()!=android.os.Process.myUid() ||
                        pending.isDone() || in.dataSize()>4096) return false;
                try {
                    if (!nonce.equals(in.readString())) return false;
                    int count=in.readInt();
                    if (count<0 || count>12) return false;
                    var values=new HashMap<String,String>();
                    for(int i=0;i<count;i++) values.put(in.readString(),in.readString());
                    in.enforceNoDataAvail();
                    return pending.complete(values);
                } catch(RuntimeException malformed) { return false; }
            }
        };
        Bundle extras=new Bundle();
        extras.putBinder("callback",callback);
        extras.putString("nonce",nonce);
        extras.putString("proof",proof(nonce,grant,account));
        app.sendBroadcast(new Intent(ACTION).setPackage(HealthSyncConfig.OHEALTH)
                .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY|Intent.FLAG_RECEIVER_FOREGROUND).putExtras(extras),
                null,BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
        try { return pending.get(1800,TimeUnit.MILLISECONDS); }
        finally { pending.cancel(false); }
    }

    /** Called only by the authenticated OPPO sync receiver on the existing serial worker. */
    public static void reply(Context app,ClassLoader loader,SharedPreferences prefs,Intent intent) {
        try {
            var extras=intent.getExtras();
            if (extras==null || prefs==null) return;
            var callback=extras.getBinder("callback");
            String nonce=extras.getString("nonce","");
            String grant=prefs.getString(HealthSyncConfig.GRANT,"");
            if (callback==null || nonce.length()!=36 || !PanelStats.allowed(prefs,grant)) return;
            String account=OHealthWriter.currentAccount(loader);
            if (!proof(nonce,grant,account).equals(extras.getString("proof"))) {
                ProbeLog.info("PANEL_DAEMON_ACCOUNT_MISMATCH");
                return;
            }
            var db=HostDatabase.ohealth(loader,app);
            var values=PanelStats.read((kind,sql,args)->{
                try (var c=db.query(sql,args)) {
                    if (!c.moveToFirst()) return null;
                    return new long[]{c.isNull(0)?-1:c.getLong(0),c.isNull(1)?-1:c.getLong(1)};
                }
            },account,PanelStats.visible(prefs),System.currentTimeMillis(),ZoneId.systemDefault());
            if (!PanelStats.allowed(prefs,grant) || !account.equals(OHealthWriter.currentAccount(loader))) return;
            Parcel out=Parcel.obtain();
            try {
                out.writeString(nonce);
                out.writeInt(values.size());
                values.forEach((k,v)->{out.writeString(k);out.writeString(v);});
                callback.transact(1,out,null,IBinder.FLAG_ONEWAY);
            } finally { out.recycle(); }
        } catch(Exception | LinkageError error) {
            ProbeLog.info("PANEL_DAEMON_READ_FAILED error="+error.getClass().getSimpleName());
        }
    }
}
