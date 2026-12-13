package io.github.watchlink.xposed;

import android.content.*;
import android.os.*;
import androidx.annotation.RequiresApi;
import io.github.watchlink.healthsync.*;
import java.util.concurrent.Executor;

/** Reuses the existing PhoneService collector and image cache. No extra BLE connection. */
@RequiresApi(34)
final class HealthDeviceSource implements AutoCloseable {
    private final Context app;private final Executor worker;private final HostSettings settings;
    private final HealthWatchStatusCollector collector;private final HealthWatchImageResolver images;
    private BroadcastReceiver receiver;private volatile boolean closed;
    HealthDeviceSource(Context a,Executor e,HostSettings s,HealthWatchStatusCollector c,HealthWatchImageResolver i){app=a;worker=e;settings=s;collector=c;images=i;}
    private boolean allowed(){return settings!=null&&(settings.isHealthDeviceEnabled()||settings.isHealthNativePanelEnabled());}
    static final String CHARGE_CHANGED=HealthDeviceWire.ACTION+".CHARGE_CHANGED";
    private volatile Boolean lastCharge;
    void chargeChanged(boolean charging) {
        Boolean prior=lastCharge;
        lastCharge=charging;
        if (closed || prior==null || prior==charging || !settings.isHealthNativePanelEnabled()) return;
        // Invalidation only. The panel authenticates and re-requests the current device snapshot.
        try {
            app.sendBroadcast(new Intent(CHARGE_CHANGED).setPackage(HealthSyncConfig.OHEALTH)
                    .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY),null,
                    android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
        } catch (RuntimeException ignored) {}
    }
    void install(){receiver=new BroadcastReceiver(){@Override public void onReceive(Context context,Intent intent){
        if(closed||!allowed()||!HealthDeviceWire.ACTION.equals(intent.getAction())||!HealthSyncConfig.OHEALTH.equals(getSentFromPackage()))return;
        try{if(getSentFromUid()!=app.getPackageManager().getApplicationInfo(HealthSyncConfig.OHEALTH,0).uid)return;}catch(Exception unavailable){return;}
        Bundle extras=intent.getExtras();if(extras==null)return;IBinder reply=extras.getBinder("reply");String nonce=extras.getString("nonce");if(reply==null||nonce==null||nonce.length()!=36)return;
        try{worker.execute(()->{if(closed||!allowed())return;var s=extras.getBoolean("panel") ? collector.panelSnapshot() : collector.snapshot();if(s.watchName().isBlank())return;Bundle value=new Bundle();
            if (s.identity().healthId().isEmpty()) return;
            value.putString("identity", s.identity().healthId());
            value.putString("deviceId", s.identity().cardId());
            if (extras.getBoolean("panel") && settings.isHealthNativePanelEnabled()) try {
                lastCharge=s.charging();
                WatchCurve.attach(app,s.identity().cardId(),value);
            } catch (Exception unavailable) { io.github.watchlink.alarm.probe.ProbeLog.info("PANEL_SOURCE_UNAVAILABLE"); }
            value.putString("name",s.watchName().substring(0,Math.min(100,s.watchName().length())));value.putString("model",s.deviceModel());value.putBoolean("connected",s.connected());value.putInt("battery",s.batteryPercent());value.putBoolean("charging",s.charging());value.putLong("updated",s.updatedAtMs());
            var icon=images.resolveForWatch(s.productType(),s.hiLinkDeviceId(),s.deviceModel(),s.deviceSubModelId(),s.watchName());if(icon!=null&&icon.valid())value.putByteArray("image",icon.pngBytes());
            value.putBoolean("imageResolved",true);
            if(!closed&&allowed())HealthDeviceWire.reply(reply,nonce,value);
        });}catch(java.util.concurrent.RejectedExecutionException ignored){}
    }};app.registerReceiver(receiver,new IntentFilter(HealthDeviceWire.ACTION),Context.RECEIVER_EXPORTED);}
    @Override public void close(){closed=true;if(receiver!=null)try{app.unregisterReceiver(receiver);}catch(RuntimeException ignored){}}
}
