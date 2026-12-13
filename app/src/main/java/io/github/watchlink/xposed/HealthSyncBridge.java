package io.github.watchlink.xposed;

import androidx.annotation.RequiresApi;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.os.IBinder;
import android.os.Parcel;
import io.github.libxposed.api.XposedModule;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.healthsync.HealthSyncConfig;
import io.github.watchlink.healthsync.PanelStats;
import io.github.watchlink.healthsync.HealthSyncSession;
import io.github.watchlink.healthsync.HealthSyncControl;
import io.github.watchlink.healthsync.HostDatabase;
import io.github.watchlink.healthsync.HuaweiHealthReader;
import io.github.watchlink.healthsync.SyncBatch;
import io.github.watchlink.healthsync.SyncWindowPlan;
import io.github.watchlink.healthsync.SyncWindowCheckpoint;
import io.github.watchlink.healthsync.SleepTimeline;
import io.github.watchlink.healthsync.HealthSyncTransport;
import io.github.watchlink.healthsync.OHealthWriter;
import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Host-owned lifecycle. All database work runs outside hook/receiver callbacks. */
@RequiresApi(34)
final class HealthSyncBridge implements AutoCloseable {
    static final String ACTION_SYNC_COMPLETED="io.github.watchlink.healthsync.ACTION_SYNC_COMPLETED";

    private final Context app;
    private final ClassLoader loader;
    private final SharedPreferences settings;
    private final boolean huawei;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, task -> {
        Thread t = new Thread(task, "WatchLink-health-sync"); t.setDaemon(true); return t;
    });
    private final AtomicBoolean working = new AtomicBoolean();
    private volatile boolean closed;
    private BroadcastReceiver receiver;
    private java.util.concurrent.ScheduledFuture<?> pendingHistory;
    private String cycleOwner = "";
    private volatile long lastAttempt;
    static final String FOREGROUND = BuildConfig.APPLICATION_ID + ".healthsync.FOREGROUND";
    private java.util.concurrent.ScheduledFuture<?> periodic;
    private final SharedPreferences.OnSharedPreferenceChangeListener changes = (prefs,key) -> {
        if (key == null || HealthSyncConfig.ENABLED.equals(key) || HealthSyncConfig.BACKGROUND.equals(key))
            updateTimer();
    };

    private synchronized void updateTimer() {
        if (closed || !HealthSyncConfig.autoEnabled(settings,true)) {
            if (periodic != null) periodic.cancel(false);
            periodic = null;
        } else if (periodic == null || periodic.isDone()) {
            periodic = worker.scheduleWithFixedDelay(() -> runAuto(true), 10, 900, TimeUnit.SECONDS);
        }
    }

    private static String label(String trigger) {
        return (HealthSyncConfig.BACKGROUND.equals(trigger) ? "后台" : "主页") + "自动同步 "
                + java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")) + "\n";
    }

    private void runAuto(boolean background) {
        String trigger = background ? HealthSyncConfig.BACKGROUND : HealthSyncConfig.AUTO;
        if (closed || pendingHistory != null || !working.compareAndSet(false,true)) return;
        try {
            if (!HealthSyncConfig.autoEnabled(settings,background)) return;
            var state = app.getSharedPreferences(STATUS, Context.MODE_PRIVATE);
            long elapsed = System.currentTimeMillis() - state.getLong("autoSuccessAt",0);
            if (elapsed >= 0 && elapsed < TimeUnit.MINUTES.toMillis(background ? 14 : 30)) return;
            sync(false,false,trigger);
        } catch (Exception error) {
            saveStatus(label(trigger) + failure(error));
        } finally { working.set(false); }
    }

    HealthSyncBridge(XposedModule module, Context app, ClassLoader loader, SharedPreferences settings) {
        this.app = app; this.loader = loader; this.settings = settings;
        huawei = HealthSyncConfig.HUAWEI.equals(app.getPackageName());
        worker.setKeepAliveTime(15, TimeUnit.SECONDS);
        worker.allowCoreThreadTimeOut(true);
        worker.setRemoveOnCancelPolicy(true);
    }

    void install() {
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (closed) return;
                if (!huawei && FOREGROUND.equals(intent.getAction())) {
                    if (trustedPackage(getSentFromUid(), getSentFromPackage(), HealthSyncConfig.OHEALTH)) worker.execute(() -> runAuto(false));
                    return;
                }
                if(huawei&&HealthSyncSession.OPEN.equals(intent.getAction())) {
                    if(!trustedPackage(getSentFromUid(),getSentFromPackage(),HealthSyncConfig.OHEALTH))return;
                    IBinder callback=intent.getExtras()==null?null:intent.getExtras().getBinder("reply");String nonce=intent.getStringExtra("nonce");int uid=getSentFromUid();
                    if(callback==null||nonce==null||nonce.length()!=36)return;
                    if(!working.compareAndSet(false,true)){HealthSyncTransport.fail(callback,nonce,"SOURCE_BUSY");return;}
                    io.github.watchlink.healthsync.SessionWork.submit(worker,working,()->{try{if(HealthSyncConfig.mask(app,settings)==0)throw new IllegalStateException("SYNC_DISABLED");String mac=primaryMac();HuaweiHealthReader reader=new HuaweiHealthReader(app,loader);
                        HealthSyncSession.serve(callback,nonce,uid,worker,reader.history(mac,HealthSyncConfig.mask(app,settings)),(mask,from,until)->reader.read(mac,mask,from,until),()->closed?0:HealthSyncConfig.mask(app,settings),()->working.set(false));
                    }catch(Throwable e){working.set(false);HealthSyncTransport.fail(callback,nonce,code(e));}},e->HealthSyncTransport.fail(callback,nonce,code(e)));return;
                }
                boolean pull = huawei && HealthSyncTransport.PULL.equals(intent.getAction());
                if (pull ? !trustedPackage(getSentFromUid(),getSentFromPackage(),HealthSyncConfig.OHEALTH)
                        : !HealthSyncControl.ACTION.equals(intent.getAction()) || !trusted(getSentFromUid(), getSentFromPackage())) return;
                IBinder reply = intent.getExtras() == null ? null : intent.getExtras().getBinder("reply");
                if (reply==null) return;
                if (!working.compareAndSet(false, true)) { if(!pull) reply(reply,"同步正在进行，请稍后查看"); return; }
                worker.execute(() -> {
                    String status;
                    try {
                        if (pull) {
                            int mask=HealthSyncConfig.mask(app,settings)&intent.getIntExtra("mask",0);
                            if(mask==0) throw new IllegalStateException("SYNC_DISABLED");
                            SyncBatch batch=new HuaweiHealthReader(app,loader).read(primaryMac(),mask,intent.getLongExtra("from",0),intent.getLongExtra("until",0));
                            if((HealthSyncConfig.mask(app,settings)&mask)!=mask) throw new IllegalStateException("SYNC_DISABLED");
                            if(batch.contentHash().equals(intent.getStringExtra("known")))HealthSyncTransport.unchanged(reply,intent.getStringExtra("nonce"));
                            else HealthSyncTransport.send(reply,intent.getStringExtra("nonce"),batch);
                            return;
                        } else if ("probe".equals(intent.getStringExtra("command"))) {
                            inspect();
                            if (huawei) {
                                SyncBatch batch = new HuaweiHealthReader(app, loader).read(primaryMac(), 126|(1<<30)|(1<<HealthSyncConfig.WORKOUT_BIT));
                                int nights = SleepTimeline.normalize(batch.records()).size();
                                ProbeLog.info("HEALTH_SYNC_SOURCE_OK records=" + batch.records().size() + " sessions=" + nights);
                                status = "读取成功：" + batch.records().size() + " 条记录，" + nights + " 段睡眠"
                                        + "，血氧 " + batch.records().stream().filter(r -> r.kind() == io.github.watchlink.healthsync.SyncRecord.OXYGEN).count()
                                        + "，压力 " + batch.records().stream().filter(r -> r.kind() == io.github.watchlink.healthsync.SyncRecord.STRESS).count();
                            } else { status = new OHealthWriter(app, loader, () -> !closed).sleepImportStatus(); }
                        } else if (!huawei && ("sync".equals(intent.getStringExtra("command")) || "single".equals(intent.getStringExtra("command")))) {
                            status=sync("single".equals(intent.getStringExtra("command")));
                        } else if (!huawei && "status".equals(intent.getStringExtra("command"))) {
                            String account = new OHealthWriter(app,loader,()->true).accountToken();
                            var prefs = statusFor(app, settings, account);
                            status=prefs == null ? "尚未同步" : prefs.getString("status","尚未同步");
                        } else status="COMMAND_NOT_AVAILABLE";
                    } catch (Throwable e) {
                        status = failure(e);
                        if (!huawei && "sync".equals(intent.getStringExtra("command"))) saveStatus(status);
                        if(pull) { HealthSyncTransport.fail(reply,intent.getStringExtra("nonce"),code(e)); return; }
                        ProbeLog.info("HEALTH_SYNC_PROBE_FAILED source=" + (huawei ? "HUAWEI" : "OHEALTH")
                                + " error=" + e.getClass().getSimpleName());
                    } finally { working.set(false); }
                    reply(reply,status);
                });
            }
        };
        IntentFilter filter=new IntentFilter(HealthSyncControl.ACTION);
        if(huawei){filter.addAction(HealthSyncTransport.PULL);filter.addAction(HealthSyncSession.OPEN);}
        if (!huawei) filter.addAction(FOREGROUND);
        app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        if (!huawei && settings != null) {
            settings.registerOnSharedPreferenceChangeListener(changes);
            updateTimer();
        }
        ProbeLog.info("HEALTH_SYNC_READY source=" + (huawei ? "HUAWEI" : "OHEALTH"));
    }

    private String sync(boolean single) throws Exception { return sync(single,false,null); }
    private String sync(boolean single,boolean historyOnly,String trigger) throws Exception {
        boolean automatic = trigger != null;
        lastAttempt=android.os.SystemClock.elapsedRealtime();
        cycleOwner = "";
        String grant = settings.getString(HealthSyncConfig.GRANT, "");
        int mask=HealthSyncConfig.mask(app,settings);
        if (automatic) mask &= HealthSyncConfig.automaticMask(settings);
        var activeWindow = new java.util.concurrent.atomic.AtomicInteger();
        if(single) mask&=1<<io.github.watchlink.healthsync.SyncRecord.HEART;
        if(mask==0) throw new IllegalStateException("SYNC_DISABLED");
        io.github.watchlink.healthsync.CloudPolicyRuntime.requestLoad();
        var prefs=app.getSharedPreferences("watchlink_health_sync_windows_v2",Context.MODE_PRIVATE);
        OHealthWriter writer=new OHealthWriter(app, loader,
                () -> !closed && (!automatic || HealthSyncConfig.autoEnabled(settings, HealthSyncConfig.BACKGROUND.equals(trigger))
                        && (activeWindow.get() & ~HealthSyncConfig.automaticMask(settings)) == 0) && grant.equals(settings.getString(HealthSyncConfig.GRANT, "")), settings);
        String account=writer.accountToken();
        cycleOwner = grant + ":" + account;
        boolean continueHistory=false;
        java.util.List<String> outcomes=new java.util.ArrayList<>();int unchanged=0,failed=0,changed=0,changedMask=0;
        var zone = java.time.ZoneId.systemDefault();
        var queue = new java.util.ArrayDeque<SyncWindowPlan.Window>();
        int windows = 0;
        try(HealthSyncSession session=HealthSyncSession.open(app)){
        writer.checkAccount();
        if (automatic && !io.github.watchlink.healthsync.SyncBinding.matches(prefs, grant, account, session.history().source()))
            throw new IllegalStateException("SYNC_ACCOUNT_CHANGED");
        io.github.watchlink.healthsync.SyncBinding.check(prefs, grant, account, session.history().source());
        String prefix="history-hrv-v3:"+BuildConfig.VERSION_CODE+":"+account+":"+session.history().source()+":";
        String cursorKey = prefix + "pending:" + mask + ":" + zone.getId();
        long now = System.currentTimeMillis();
        if (!single && !automatic) queue.addAll(SyncWindowPlan.loadRemaining(prefs.getString(cursorKey, ""), now));
        if (queue.isEmpty()) {
            if (!historyOnly) {
                var recent = new java.util.ArrayList<>(SyncWindowPlan.create(mask, now, zone));
                if (single) java.util.Collections.reverse(recent);
                queue.addAll(recent);
            }
            if (!single && !automatic) queue.addAll(session.history().pending(mask, now, zone,
                    w -> historyDone(prefs, prefix, w, now)));
        }
        while(!queue.isEmpty()) {
            if (!single && windows > 0 && android.os.SystemClock.elapsedRealtime() - lastAttempt >= 120_000) {
                continueHistory = !automatic;
                break;
            }
            if(++windows>2048)throw new IllegalStateException("WINDOW_PLAN_LIMIT");
            var window=queue.removeFirst();
            boolean historical=window.key().startsWith("history:");
            if(closed||Thread.currentThread().isInterrupted())throw new IllegalStateException("SYNC_DISABLED");
            final int requested=window.mask();if((HealthSyncConfig.mask(app,settings)&requested)!=requested)continue;
            if (automatic && (requested & ~HealthSyncConfig.automaticMask(settings)) != 0) continue;
            activeWindow.set(requested);
            // A new adapter release must revalidate old native rows even if Huawei is unchanged.
            // A freshly granted panel must receive a snapshot even if an earlier
            // sync without a panel already verified the same source digest.
            boolean panel = !single && !historical && HealthSyncConfig.option(settings,HealthSyncConfig.NATIVE_PANEL,false);
            String key=prefix+window.key()+(panel ? ":tile:"+grant : "");
            var checkpoint = SyncWindowCheckpoint.read(prefs, key);
            String known = single ? "" : checkpoint.knownForPull(System.currentTimeMillis());
            try {
                var result=session.pull(requested,window.from(),window.until(),known);
                HealthSyncConfig.requireEnabled(settings, requested);
                if (result.unchanged()) {
                    checkpoint.unchangedAt(System.currentTimeMillis()).save(prefs, key);
                    unchanged++;
                    continue;
                }
                if(!session.history().source().equals(result.batch().source()))throw new IllegalStateException("SOURCE_ACCOUNT_CHANGED");
                if(single&&result.batch().records().isEmpty())continue;
                if(result.batch().records().isEmpty()&&result.batch().workouts().isEmpty()&&result.batch().scales().isEmpty()&&result.batch().ecgs().isEmpty()) {
                    SyncWindowCheckpoint.verified(result.digest(), System.currentTimeMillis()).save(prefs, key);
                    unchanged++;
                    continue;
                }
                String detail=writer.write(result.batch(),single,requested);outcomes.add(window.key()+"："+detail);
                if(writer.changed())changedMask|=requested;
                if (writer.succeeded()) {
                    HealthSyncConfig.requireEnabled(settings, requested);
                    if (panel && HealthSyncConfig.option(settings,HealthSyncConfig.NATIVE_PANEL,false))
                        PanelStats.save(app, grant, account, result.batch());
                    // A single-heart diagnostic writes just one sample from the source window.
                    if (!single) SyncWindowCheckpoint.verified(result.digest(), System.currentTimeMillis()).save(prefs, key);
                    changed++;
                } else failed++;
            }catch(Exception error){
                String reason=code(error);if(reason.equals("OPPO_ACCOUNT_CHANGED")||reason.equals("SOURCE_ACCOUNT_CHANGED")||reason.equals("SYNC_DISABLED"))throw error;
                if(java.util.Set.of("SOURCE_WINDOW_TOO_LARGE","BATCH_TOO_LARGE","WORKOUT_WINDOW_TOO_LARGE","ECG_WINDOW_TOO_LARGE","SCALE_WINDOW_TOO_LARGE","ACTIVITY_MINUTE_LIMIT").contains(reason)) {
                    var halves=window.split();if(!halves.isEmpty()){if(historical)prefs.edit().putBoolean(key+":split",true).apply();queue.addFirst(halves.get(1));queue.addFirst(halves.get(0));continue;}
                }
                failed++;outcomes.add(window.key()+"："+failure(error));
            }
            if(historical)prefs.edit().putLong(key+":attempt",System.currentTimeMillis()).apply();
            if(single)break;
        }
        if (!single && !automatic) {
            var cursor = prefs.edit();
            if (queue.isEmpty()) cursor.remove(cursorKey);
            else cursor.putString(cursorKey, SyncWindowPlan.saveRemaining(queue));
            cursor.apply();
            long finishedAt = System.currentTimeMillis();
            continueHistory |= !session.history().pending(mask, finishedAt, zone,
                    w -> historyDone(prefs, prefix, w, finishedAt)).isEmpty();
        }
        }
        writer.checkAccount();
        if(changedMask!=0) {
            try{writer.notifyWidgetProviders(changedMask);}catch(Exception error){outcomes.add("组件刷新："+failure(error));}
            app.sendBroadcast(new Intent(ACTION_SYNC_COMPLETED).setPackage(app.getPackageName())
                    .putExtra("changedMask",changedMask).addFlags(Intent.FLAG_RECEIVER_FOREGROUND|Intent.FLAG_RECEIVER_REGISTERED_ONLY),null,
                    android.app.BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
        }
        if(!single && pendingHistory!=null){pendingHistory.cancel(false);pendingHistory=null;}
        if(continueHistory && !closed)pendingHistory=worker.schedule(()->{
            pendingHistory=null;
            if(closed||HealthSyncConfig.mask(app,settings)==0||!working.compareAndSet(false,true))return;
            try{sync(false,true,null);}catch(Exception e){saveStatus(failure(e));}finally{working.set(false);}
        },5,TimeUnit.SECONDS);
        String status=(automatic ? label(trigger) : "")+(continueHistory?"剩余数据正在分批同步\n":"")+"同步窗口：完成 "+changed+"，内容未变 "+unchanged+"，未完成 "+failed+"\n"+String.join("\n",outcomes);
        if (automatic && failed == 0 && queue.isEmpty() && changed + unchanged > 0)
            app.getSharedPreferences(STATUS, Context.MODE_PRIVATE).edit().putLong("autoSuccessAt", System.currentTimeMillis()).apply();
        if(status.length()>24000)status=status.substring(0,24000)+"\n更多窗口结果见宿主诊断日志";saveStatus(status, !single && failed==0 && changed+unchanged>0);ProbeLog.info("HEALTH_SYNC_WINDOWS_RESULT changed="+changed+" unchanged="+unchanged+" failed="+failed+" durationMs="+(android.os.SystemClock.elapsedRealtime()-lastAttempt));return status;
    }
    private static boolean historyDone(SharedPreferences prefs,String prefix,io.github.watchlink.healthsync.SyncWindowPlan.Window w,long now) {
        String key=prefix+w.key();
        if(io.github.watchlink.healthsync.SyncHistory.fresh(prefs.getLong(key+":sourceChecked",0),now))return true;
        if(prefs.getBoolean(key+":split",false)) {
            var halves=w.split();if(!halves.isEmpty()&&halves.stream().allMatch(h->historyDone(prefs,prefix,h,now)))return true;
        }
        // A bad source day is retried later, without starving every subsequent historical date.
        long attempt=prefs.getLong(key+":attempt",0);
        return attempt>0 && attempt<=now && now-attempt<30*60000;
    }
    private static String code(Throwable e){while(e.getCause()!=null)e=e.getCause();String message=e.getMessage();return message!=null&&message.matches("[A-Z_]{3,80}")?message:"SOURCE_READ_FAILED";}

    private static final String STATUS = "watchlink_health_sync_status_v1";
    static SharedPreferences statusFor(Context context, SharedPreferences settings, String account) {
        if (settings == null || !settings.getBoolean(HealthSyncConfig.ENABLED,false)) return null;
        String owner = settings.getString(HealthSyncConfig.GRANT, "") + ":" + account;
        var prefs = context.getSharedPreferences(STATUS,Context.MODE_PRIVATE);
        return owner.equals(prefs.getString("owner","")) ? prefs : null;
    }

    private void saveStatus(String status) { saveStatus(status, false); }
    private void saveStatus(String status, boolean success) {
        var prefs = app.getSharedPreferences(STATUS,Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        var update = prefs.edit().putString("owner",cycleOwner).putString("status",status).putLong("at",now);
        if (success) update.putLong("successAt",now);
        else if (!cycleOwner.equals(prefs.getString("owner","")) || status.endsWith(ACCOUNT_CHANGED)) update.remove("successAt");
        update.apply();
    }
    private static final String ACCOUNT_CHANGED = "同步已暂停，账号或手表已更换。确认两端账号后，请关闭再重新开启同步。";
    private static void reply(IBinder target,String status) {
        Parcel p=Parcel.obtain();
        try { p.writeString(status); target.transact(1,p,null,IBinder.FLAG_ONEWAY); }
        catch(Exception ignored) {} finally { p.recycle(); }
    }

    private String primaryMac() throws Exception { return HealthSyncWatchIdentity.request(app); }

    private static String failure(Throwable e) {
        while ((e instanceof java.lang.reflect.InvocationTargetException || e instanceof java.util.concurrent.ExecutionException) && e.getCause() != null) e = e.getCause();
        String message = e.getMessage();
        String code = message != null && message.matches("[A-Z_]{3,80}") ? message : e.getClass().getSimpleName();
        String site=java.util.Arrays.stream(e.getStackTrace()).filter(f->f.getClassName().startsWith("io.github.watchlink.")).findFirst().map(Object::toString).orElse("host");
        ProbeLog.info("HEALTH_SYNC_FAILED code=" + code + " at=" + site);
        if (java.util.Set.of("SYNC_ACCOUNT_CHANGED", "SOURCE_ACCOUNT_CHANGED", "OPPO_ACCOUNT_CHANGED").contains(code)) return ACCOUNT_CHANGED;
        return "检查失败：" + code;
    }

    private boolean trusted(int uid, String pkg) {
        return trustedPackage(uid,pkg,BuildConfig.APPLICATION_ID);
    }
    private boolean trustedPackage(int uid,String pkg,String expected) {
        if (!expected.equals(pkg)) return false;
        try { return uid == app.getPackageManager().getApplicationInfo(pkg, 0).uid; }
        catch (Exception absent) { return false; }
    }

    private void inspect() throws Exception {
        HostDatabase db = huawei ? HostDatabase.huawei(loader) : HostDatabase.ohealth(loader, app);
        String[] tables = huawei ? new String[]{"hihealth_device", "hihealth_dataclient", "hihealth_user",
                "sample_point", "sample_point_health", "sample_point_health_stress", "sample_session_core",
                "sample_sequence", "hihealth_stat_day"}
                : new String[]{"DBHeartRate", "DBBloodOxygenSaturation", "DBStressTable", "DBSportDataStat",
                "DBSleepTable", "DBSleepDataStatTable", "DBBreathRate", "DBSleepDayStat", "DBSleepIndex"};
        for (String table : tables) {
            StringBuilder columns = new StringBuilder();
            try (Cursor c = db.query("PRAGMA table_info(" + table + ")")) {
                while (c.moveToNext()) columns.append(c.getString(1)).append(':').append(c.getString(2)).append(',');
            }
            ProbeLog.info("HEALTH_SYNC_SCHEMA table=" + table + " columns=" + columns);
            if (huawei && table.startsWith("sample_")) {
                try (Cursor c = db.query("SELECT type_id,COUNT(*) FROM " + table
                        + " WHERE start_time>=? GROUP BY type_id", Long.toString(System.currentTimeMillis() - 7L*86400000))) {
                    while (c.moveToNext()) ProbeLog.info("HEALTH_SYNC_TYPES table=" + table
                            + " type=" + c.getInt(0) + " count=" + c.getLong(1));
                }
            }
        }
    }

    boolean busy() { return working.get(); }
    @Override public void close() {

        closed = true;
        if (!huawei && settings != null) settings.unregisterOnSharedPreferenceChangeListener(changes);
        updateTimer();
        if (receiver != null) try { app.unregisterReceiver(receiver); } catch (RuntimeException ignored) {}
        worker.shutdownNow();
    }
}
