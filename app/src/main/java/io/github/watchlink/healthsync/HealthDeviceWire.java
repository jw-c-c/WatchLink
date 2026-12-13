package io.github.watchlink.healthsync;

import android.app.BroadcastOptions;
import android.content.*;
import android.os.*;
import androidx.annotation.RequiresApi;
import io.github.watchlink.BuildConfig;
import java.util.UUID;
import java.util.concurrent.*;

/** One-shot authenticated status/image reply. Never carries a Bluetooth address or pairing token. */
@RequiresApi(34)
public final class HealthDeviceWire {
    public static final String ACTION=BuildConfig.APPLICATION_ID+".healthsync.DEVICE_V1";
    public static final int MAX_IMAGE=200*1024;
    public static Bundle request(Context app)throws Exception {
        return request(app,false);
    }
    public static Bundle request(Context app,boolean panel)throws Exception {
        int uid=app.getPackageManager().getApplicationInfo(HealthSyncConfig.HUAWEI,0).uid;
        String nonce=UUID.randomUUID().toString();long deadline=SystemClock.elapsedRealtime()+10000;
        CompletableFuture<Bundle> pending=new CompletableFuture<>();
        Binder reply=new Binder(){@Override protected boolean onTransact(int code,Parcel data,Parcel ack,int flags){
            if(code!=1||Binder.getCallingUid()!=uid||pending.isDone()||SystemClock.elapsedRealtime()>deadline||data.dataSize()>MAX_IMAGE+8192)return false;
            try {if(!nonce.equals(data.readString()))return false;Bundle value=data.readBundle(null);data.enforceNoDataAvail();
                if(value==null)return false;String name=value.getString("name","");byte[] image=value.getByteArray("image");
                if(name.length()>100||value.getString("model","").length()>100||!value.getString("identity","").matches("[0-9a-f]{64}")||value.getInt("battery",-1)<-1||value.getInt("battery",-1)>100||image!=null&&image.length>MAX_IMAGE)return false;
                pending.complete(value);return true;
            }catch(RuntimeException malformed){return false;}
        }};
        Bundle extras=new Bundle();extras.putString("nonce",nonce);extras.putBinder("reply",reply);extras.putBoolean("panel",panel);
        app.sendBroadcast(new Intent(ACTION).setPackage(HealthSyncConfig.HUAWEI).addFlags(Intent.FLAG_RECEIVER_FOREGROUND|Intent.FLAG_RECEIVER_REGISTERED_ONLY).putExtras(extras),null,BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
        try{return pending.get(10,TimeUnit.SECONDS);}finally{pending.cancel(false);}
    }
    public static void reply(IBinder target,String nonce,Bundle value){Parcel p=Parcel.obtain();try{p.writeString(nonce);p.writeBundle(value);target.transact(1,p,null,IBinder.FLAG_ONEWAY);}catch(Exception ignored){}finally{p.recycle();}}
    private HealthDeviceWire(){}
}
