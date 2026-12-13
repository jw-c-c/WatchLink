package io.github.watchlink.xposed;

import android.app.Activity;
import android.content.*;
import android.os.*;
import android.view.*;
import androidx.annotation.RequiresApi;
import io.github.libxposed.api.XposedInterface;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.healthsync.*;
import io.github.watchlink.mydevices.MyDevicesCardCodec;
import io.github.watchlink.mydevices.MyDevicesControlCenterRoute;
import java.io.*;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/** UI-only projection into the host's native panel, main process / PackageReady loader.
 * No account, pairing, provider injection or native device persistence is involved. */
@RequiresApi(34)
final class OHealthNativePanelBridge implements AutoCloseable {
    private static final String BASE = "com.heytap.health.linkage.ui.DeviceDetailsActivity";
    private static final String PANEL = "com.heytap.health.linkage.ui.DeviceDetailsPanelActivity";
    private final XposedInterface module;
    private final ClassLoader loader;
    private final OHealthUiBridge owner;
    private final Context app;
    private final SharedPreferences settings;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 15, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(), r -> { Thread t = new Thread(r, "WatchLink-ohealth-panel"); t.setDaemon(true); return t; });
    private final WeakHashMap<Activity, PanelSession> sessions = new WeakHashMap<>(); // main only
    private final CopyOnWriteArrayList<XposedInterface.HookHandle> hooks = new CopyOnWriteArrayList<>();
    private volatile boolean closed, ready, failed;
    private boolean earlyInstalled;
    private boolean listening;
    private final BroadcastReceiver chargeReceiver=new BroadcastReceiver() {
        @Override public void onReceive(Context context,Intent intent) {
            if (closed || sessions.isEmpty() || !HealthDeviceSource.CHARGE_CHANGED.equals(intent.getAction())
                    || !HealthSyncConfig.HUAWEI.equals(getSentFromPackage())) return;
            try {
                if (getSentFromUid()!=app.getPackageManager().getApplicationInfo(HealthSyncConfig.HUAWEI,0).uid) return;
                for (var entry:new ArrayList<>(sessions.entrySet())) {
                    var s=entry.getValue();
                    Activity a=entry.getKey();
                    if (s.loaded && valid(a,s)) {
                        s.requested=false;
                        start(a,s);
                    }
                }
            } catch (Exception ignored) {}
        }
    };
    private NativeFactory beanFactory, batteryFactory;
    private Constructor<? extends View> rowFactory;
    private Class<?> panelClass, watchFaceClass, adapterClass;
    private Method notifyBeans, adapterNotify;
    private Field title, type, connect, titleRes, sku, icon, load3d, beanTitle, summary, action,
            batteries, click, batteryValue, batteryText, batteryCharge;
    private List<Field> lists, adapters, toolbars;
    private int connectId, settingTitle, settingSummary;
    private final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener = (p, key) -> {
        if (HealthSyncConfig.ENABLED.equals(key) || HealthSyncConfig.GRANT.equals(key)
                || HealthSyncConfig.MANUAL_OXYGEN.equals(key) || HealthSyncConfig.MANUAL_STRESS.equals(key)
                || PanelLayout.PREF.equals(key) || PanelLayout.SCALE.equals(key)) main.post(this::finishSessions);
        if (HealthSyncConfig.NATIVE_PANEL.equals(key)) main.post(() -> { if (!enabled()) finishSessions(); });
    };

    /** R8 6.11.11 inlines both empty constructors into Object.<init>. API 102 can
     * allocate the exact subtype and invoke that same parent constructor safely. */
    private final class NativeFactory {
        private final Class<?> type;
        private final XposedInterface.CtorInvoker<?> constructor;
        private final boolean parent;
        NativeFactory(Class<?> type) throws Exception {
            this.type = type;
            Constructor<?> ctor;
            boolean useParent = false;
            try { ctor = type.getDeclaredConstructor(); }
            catch (NoSuchMethodException missing) {
                if (type.getSuperclass() != Object.class || type.getDeclaredConstructors().length != 0) throw missing;
                ctor = Object.class.getDeclaredConstructor(); useParent = true;
            }
            parent = useParent; constructor = module.getInvoker(ctor);
        }
        Object create() throws Exception { return parent ? constructor.newInstanceSpecial(type) : constructor.newInstance(); }
    }

    private static final class PanelSession {
        final String deviceId;
        String watchName, imagePath = "";
        WeakReference<android.widget.LinearLayout> host=new WeakReference<>(null);
        Bundle data;
        Map<String,String> metrics = Map.of("status","正在读取…");
        boolean loaded, connected, charging, created, requested;
        volatile boolean cancelled;
        int battery = -1;
        PanelSession(String id, String name) { deviceId = id; watchName = MyDevicesCardCodec.sanitizeDisplayName(name); }
    }

    OHealthNativePanelBridge(XposedInterface module, ClassLoader loader, Context app, SharedPreferences settings, OHealthUiBridge owner) {
        this.owner=owner;
        this.module = module; this.loader = loader; this.app = app; this.settings = settings;
        worker.allowCoreThreadTimeOut(true);
    }
    private boolean enabled() {
        try { return !closed && HealthSyncConfig.option(settings, HealthSyncConfig.NATIVE_PANEL, false); }
        catch (RuntimeException unavailable) { return false; }
    }
    static boolean virtualId(Object id) { return id instanceof String s && s.startsWith(MyDevicesCardCodec.DEVICE_ID_PREFIX); }
    private static boolean virtual(Activity a) { return a.getIntent() != null && virtualId(a.getIntent().getStringExtra("device_id")); }

    /** Called synchronously before the DEX worker starts: guard writes even with the switch off. */
    synchronized void installEarly() throws Exception {
        if (earlyInstalled || closed) return;
        Class<?> manager = load("com.oplus.mydevices.sdk.DeviceInfoManager");
        Class<?> info = load("com.oplus.mydevices.sdk.device.DeviceInfo");
        Method id = info.getMethod("getDeviceId");
        if (id.getReturnType() != String.class) throw new NoSuchMethodException("Device identity ABI");
        for (String name : List.of("add", "update", "insertOrUpdateOnly")) {
            Method m;
            try { m = manager.getDeclaredMethod(name, info); }
            catch (NoSuchMethodException missing) { if (name.equals("insertOrUpdateOnly")) continue; throw missing; }
            requireVoid(m);
            hook(m, "guard." + name, chain -> {
                if (chain.getArg(0) != null && virtualId(id.invoke(chain.getArg(0)))) return null;
                return chain.proceed();
            });
        }
        try {
            Method bulk = manager.getDeclaredMethod("updateAll", List.class); requireVoid(bulk);
            hook(bulk, "guard.updateAll", chain -> {
                if (!(chain.getArg(0) instanceof List<?> values)) return chain.proceed();
                List<Object> filtered = new ArrayList<>();
                for (Object value : values) if (value == null || !info.isInstance(value) || !virtualId(id.invoke(value))) filtered.add(value);
                if (filtered.size() == values.size()) return chain.proceed();
                return filtered.isEmpty() ? null : chain.proceed(new Object[]{filtered});
            });
        } catch (NoSuchMethodException absentOn61111) { /* Optional newer SDK entry point. */ }
        panelClass = load(PANEL);
        // Register sessions before native synchronous ViewModel emissions; render only after
        // onCreate has initialized LoadingButton and the native adapters.
        hook(panelClass.getDeclaredMethod("onCreate", Bundle.class), "create", chain -> {
            Activity a = (Activity) chain.getThisObject();
            PanelSession s = prepare(a, a.getIntent());
            Object result = chain.proceed();
            if (s != null && !a.isFinishing()) {
                s.created = true;
                if (enabled() && !failed) {
                    reconnect(a);
                    if (ready) start(a, s); else a.getWindow().getDecorView().setVisibility(View.INVISIBLE);
                } else fallback(a, s);
            }
            return result;
        });
        hook(panelClass.getDeclaredMethod("onNewIntent", Intent.class), "newIntent", chain -> {
            Activity a = (Activity) chain.getThisObject();
            Intent next = (Intent) chain.getArg(0);
            PanelSession s = prepare(a, next);
            Object result = chain.proceed();
            if (s != null && !a.isFinishing()) {
                a.setIntent(next); s.created = true;
                if (enabled() && !failed) { reconnect(a); if (ready) start(a, s); }
                else fallback(a, s);
            }
            return result;
        });
        hook(load(BASE).getDeclaredMethod("onPrepareOptionsMenu", Menu.class), "menu", chain -> {
            Object result = chain.proceed();
            if (virtual((Activity) chain.getThisObject()) && chain.getArg(0) instanceof Menu menu)
                for (int i = 0; i < menu.size(); i++) menu.getItem(i).setVisible(false);
            return result;
        });
        // Defense against stale accessibility/menu callbacks, even after a toggle is disabled.
        hook(load(BASE).getDeclaredMethod("onOptionsItemSelected", MenuItem.class), "menuClick", chain -> {
            if (virtual((Activity) chain.getThisObject()) && chain.getArg(0) instanceof MenuItem item && item.getItemId() != android.R.id.home) return true;
            return chain.proceed();
        });
        hook(panelClass.getDeclaredMethod("onDestroy"), "destroy", chain -> {
            PanelSession removed = sessions.remove((Activity) chain.getThisObject()); if (removed != null) removed.cancelled = true;
            return chain.proceed();
        });
        if (settings != null) settings.registerOnSharedPreferenceChangeListener(preferenceListener);
        earlyInstalled = true;
        ProbeLog.info("HEALTH_SYNC_NATIVE_PANEL_GUARD_READY");
    }

    synchronized void install(Map<String, String> symbols) throws Exception {
        if (closed || ready) return;
        if (!earlyInstalled) throw new IllegalStateException("Panel persistence guard unavailable");
        for (String key : OHealthPanelSymbols.KEYS) if (!symbols.containsKey(key)) throw new NoSuchFieldException(key);
        Class<?> bean = load(symbols.get("PanelBean")), battery = load(symbols.get("PanelBatteryItem"));
        beanFactory = new NativeFactory(bean);
        batteryFactory = new NativeFactory(battery);
        title = field(load(BASE), symbols.get("PanelTitleField"), String.class);
        type = field(bean, symbols.get("PanelBeanType"), int.class); connect = field(bean, symbols.get("PanelBeanConnect"), int.class);
        titleRes = field(bean, symbols.get("PanelBeanTitleRes"), int.class); sku = field(bean, symbols.get("PanelBeanSku"), String.class);
        icon = field(bean, symbols.get("PanelBeanIcon2d"), String.class); load3d = field(bean, symbols.get("PanelBeanLoad3d"), boolean.class);
        beanTitle = field(bean, symbols.get("PanelBeanTitle"), String.class); summary = field(bean, symbols.get("PanelBeanSummaryRes"), int.class);
        action = field(bean, symbols.get("PanelBeanActionId"), int.class);
        batteries = uniqueField(bean, LinkedList.class); click = uniqueField(bean, View.OnClickListener.class);
        batteryValue = uniqueField(battery, int.class); batteryText = uniqueField(battery, String.class); batteryCharge = uniqueField(battery, boolean.class);
        notifyBeans = method(symbols.get("PanelNotifyBeans"), List.class); requireVoid(notifyBeans);
        Method actionClick = method(symbols.get("PanelActionClick"), Integer.class); requireVoid(actionClick);
        watchFaceClass = load(symbols.get("PanelWatchFaceCard"));
        adapterClass = load("com.heytap.sporthealth.blib.adapter.JVBrecvAdapter"); adapterNotify = adapterClass.getMethod("notifyDataSetChanged");
        lists = fields(panelClass, ArrayList.class); adapters = fields(panelClass, adapterClass);
        toolbars = fields(panelClass, load("com.coui.appcompat.toolbar.COUIToolbar"));
        connectId = resource("id", "bt_connect"); settingTitle = resource("string", "device_info_setting_title"); settingSummary = resource("string", "device_info_setting_summary");
        hook(notifyBeans, "beans", chain -> {
            Activity a = (Activity) chain.getThisObject(); PanelSession s = sessions.get(a);
            if (s == null) return chain.proceed();
            if (!enabled() || !s.created) return null;
            try {
                title.set(a, s.watchName);
                Object result = chain.proceed(new Object[]{beans(a, s)});
                removeWatchFaces(a); reconnect(a);
                return result;
            } catch (Throwable error) {
                // Never let protective mode replay an empty refresh list into native list.get(0).
                ProbeLog.info("HEALTH_SYNC_NATIVE_PANEL_RENDER_FAILED error=" + error.getClass().getSimpleName());
                fallback(a, s); return null;
            }
        });
        hook(actionClick, "action", chain -> {
            Activity a = (Activity) chain.getThisObject();
            if (!virtual(a)) return chain.proceed();
            if (Integer.valueOf(4).equals(chain.getArg(0))) openOHealthDeviceTab(a);
            return null;
        });
        try { installInlineCards(load(symbols.get("PanelFunctionCard"))); }
        catch (Exception | LinkageError e) { ProbeLog.info("PANEL_INLINE_UNAVAILABLE error="+e.getClass().getSimpleName()); }
        ready = true;
        main.post(() -> {
            if (closed) return;
            for (var e : new ArrayList<>(sessions.entrySet())) if (e.getValue().created && !e.getKey().isFinishing()) start(e.getKey(), e.getValue());
        });
        ProbeLog.info("HEALTH_SYNC_NATIVE_PANEL_READY");
    }

    // The function row is rebound by the native list. Keep its two frames and divider intact.
    private void installInlineCards(Class<?> card) throws Exception {
        rowFactory=load(TileDashboard.ROW).asSubclass(View.class)
                .getConstructor(Context.class,String.class,String.class,boolean.class);
        String pkg="com.heytap.sporthealth.blib.adapter.";
        Class<?> holder=load(pkg+"holder.JViewHolder");
        Method bind=card.getDeclaredMethod("onBindViewHolder",holder,int.class,List.class,load(pkg+"face.OnViewClickListener"));
        requireVoid(bind);
        Method get=holder.getMethod("getView",int.class);
        if (get.getReturnType()!=View.class || Modifier.isStatic(bind.getModifiers())) throw new NoSuchMethodException();
        int functions=resource("id","device_info_functions"), common=resource("id","device_info_common_layout");
        hook(bind,"inline",chain->{
            Object result=chain.proceed();
            if (Looper.myLooper()!=Looper.getMainLooper()) return result;
            try {
                View top=(View)get.invoke(chain.getArg(0),functions), bottom=(View)get.invoke(chain.getArg(0),common);
                if (top==null || bottom==null || !(top.getParent() instanceof android.widget.LinearLayout root)
                        || root!=bottom.getParent() || root.getOrientation()!=android.widget.LinearLayout.VERTICAL) return result;
                TileDashboard.remove(root);
                Context context=root.getContext();
                for (int i=0;i<10 && !(context instanceof Activity) && context instanceof ContextWrapper wrapper;i++)
                    context=wrapper.getBaseContext();
                if (context instanceof Activity a) {
                    PanelSession s=sessions.get(a);
                    if (s!=null && valid(a,s)) {
                        s.host=new WeakReference<>(root);
                        renderCards(a,s,root);
                    }
                }
            } catch (Exception | LinkageError e) { ProbeLog.info("PANEL_INLINE_FAILED error="+e.getClass().getSimpleName()); }
            return result;
        });
    }

    private void renderCards(Activity a,PanelSession s,android.widget.LinearLayout root) {
        if (!s.loaded) return;
        TileDashboard.remove(root);
        new TileDashboard(a,root,s.data,s.metrics,settings.getString(PanelLayout.PREF,""),
                HealthSyncConfig.option(settings,HealthSyncConfig.ENABLED,false),rowFactory,
                settings.getInt(PanelLayout.SCALE,PanelLayout.DEFAULT_SCALE));
    }

    private PanelSession prepare(Activity a, Intent intent) {
        if (sessions.containsKey(a)) {
            var root=sessions.get(a).host.get();
            if (root!=null) TileDashboard.remove(root);
        }
        PanelSession prior = sessions.remove(a); if (prior != null) prior.cancelled = true;
        if (intent == null || !virtualId(intent.getStringExtra("device_id"))) return null;
        String id = intent.getStringExtra("device_id");
        // Sanitize every external entry before native onCreate/onNewIntent, including stale events.
        intent.putExtra("bundle_test", true).putExtra("device_mac_info", id).putExtra("model_id", "OW19W3");
        PanelSession s = new PanelSession(id, intent.getStringExtra("device_title")); sessions.put(a, s); return s;
    }
    private void start(Activity a, PanelSession s) {
        if (!valid(a, s) || !s.created) return;
        repaint(a, s);
        a.getWindow().getDecorView().setVisibility(View.VISIBLE);
        if (s.requested) return; s.requested = true;
        if (!listening) try {
            app.registerReceiver(chargeReceiver,new IntentFilter(HealthDeviceSource.CHARGE_CHANGED),Context.RECEIVER_EXPORTED);
            listening=true;
        } catch (RuntimeException ignored) {}
        boolean statusOnly=s.loaded;
        WeakReference<Activity> ref = new WeakReference<>(a);
        try { worker.execute(() -> {
            try {
                if (closed || s.cancelled || !enabled()) return;
                String cached = cachedImage(s.deviceId);
                if (!cached.isEmpty()) main.post(() -> { Activity current = ref.get(); if (valid(current, s) && !s.loaded) { s.imagePath = cached; repaint(current, s); } });
                Bundle data = HealthDeviceWire.request(app,true);
                if (!s.deviceId.equals(data.getString("deviceId"))) throw new IllegalStateException("Device identity changed");
                if (closed || s.cancelled || !enabled()) return;
                String saved = "";
                try { saved = saveImage(s.deviceId, data.getByteArray("image")); }
                catch (Exception imageError) { ProbeLog.info("HEALTH_SYNC_NATIVE_PANEL_IMAGE_FAILED error=" + imageError.getClass().getSimpleName()); }
                String path = saved;
                data.remove("image");
                if(data.getBoolean("imageResolved")&&path.isEmpty())app.getSharedPreferences("watchlink_panel_cache_v1",Context.MODE_PRIVATE).edit().remove("image").apply();
                main.post(() -> {
                    Activity current = ref.get(); if (!valid(current, s)) return;
                    s.watchName = MyDevicesCardCodec.sanitizeDisplayName(data.getString("name")); s.connected = data.getBoolean("connected");
                    s.data = data;
                    s.battery = data.getInt("battery", -1); s.charging = data.getBoolean("charging"); s.loaded = true;
                    if (!path.isEmpty()||data.getBoolean("imageResolved")) s.imagePath = path;
                    repaint(current, s);
                    ProbeLog.info("HEALTH_SYNC_NATIVE_PANEL_REFRESHED image=" + !s.imagePath.isEmpty());
                });
                if (statusOnly) return;
                var metrics=PanelStats.load(app,settings,owner::account,owner::panelRow);
                main.post(()->{
                    Activity current=ref.get();
                    if (!valid(current,s)) return;
                    s.metrics=metrics;
                    var root=s.host.get();
                    if (root!=null) try { renderCards(current,s,root); }
                    catch (RuntimeException e) { ProbeLog.info("PANEL_INLINE_RENDER_FAILED"); }
                });
            } catch (Exception error) { ProbeLog.info("HEALTH_SYNC_NATIVE_PANEL_READ_FAILED error=" + error.getClass().getSimpleName()); }
        }); } catch (RejectedExecutionException ignored) {}
    }
    private boolean valid(Activity a, PanelSession s) { return a != null && !s.cancelled && enabled() && !a.isFinishing() && !a.isDestroyed() && sessions.get(a) == s; }
    private void repaint(Activity a, PanelSession s) {
        if (!ready || !valid(a, s)) return;
        try {
            title.set(a, s.watchName); a.setTitle(s.watchName);
            if (a.getActionBar() != null) a.getActionBar().setTitle(s.watchName);
            for (Field f : toolbars) { Object bar = f.get(a); if (bar != null) bar.getClass().getMethod("setTitle", CharSequence.class).invoke(bar, s.watchName); }
            notifyBeans.invoke(a, Collections.emptyList());
            if (s.loaded) try {
                var root=s.host.get();
                if (root!=null) renderCards(a,s,root);
            } catch (RuntimeException error) { ProbeLog.info("PANEL_DASHBOARD_FAILED error="+error.getClass().getSimpleName()); }
        } catch (Exception error) { ProbeLog.info("HEALTH_SYNC_NATIVE_PANEL_RENDER_FAILED error=" + error.getClass().getSimpleName()); fallback(a, s); }
    }
    private ArrayList<Object> beans(Activity a, PanelSession s) throws Exception {
        Object preview = beanFactory.create(), status = beanFactory.create(), function = beanFactory.create();
        type.setInt(preview, 3); connect.setInt(preview, s.connected ? 2 : 3); beanTitle.set(preview, s.watchName);
        sku.set(preview, "OW19W3"); icon.set(preview, s.imagePath); load3d.setBoolean(preview, false);
        type.setInt(status, 1); connect.setInt(status, s.connected ? 2 : 3);
        LinkedList<Object> values = new LinkedList<>();
        if (s.loaded && s.battery >= 0 && s.battery <= 100) {
            Object b = batteryFactory.create(); batteryValue.setInt(b, s.battery); batteryText.set(b, s.battery + "%"); batteryCharge.setBoolean(b, s.charging); values.add(b);
        }
        batteries.set(status, values);
        type.setInt(function, 2); action.setInt(function, 4); summary.setInt(function, settingSummary); titleRes.setInt(function, settingTitle);
        click.set(function, (View.OnClickListener) v -> openOHealthDeviceTab(a));
        return new ArrayList<>(List.of(preview, status, function));
    }
    private void removeWatchFaces(Activity a) throws Exception {
        boolean changed = false;
        for (Field f : lists) if (f.get(a) instanceof ArrayList<?> list) changed |= list.removeIf(watchFaceClass::isInstance);
        if (changed) for (Field f : adapters) { Object adapter = f.get(a); if (adapter != null) adapterNotify.invoke(adapter); }
    }
    private void reconnect(Activity a) {
        int id = connectId != 0 ? connectId : app.getResources().getIdentifier("bt_connect", "id", app.getPackageName());
        View button = a.findViewById(id);
        if (button != null) button.setOnClickListener(v -> {
            try { Intent launch = app.getPackageManager().getLaunchIntentForPackage(HealthSyncConfig.HUAWEI); if (launch != null) { a.startActivity(launch); a.finish(); } }
            catch (RuntimeException error) { ProbeLog.info("HEALTH_SYNC_NATIVE_PANEL_LAUNCH_FAILED target=huawei error=" + error.getClass().getSimpleName()); }
        });
    }
    private void openOHealthDeviceTab(Activity a) {
        try {
            a.startActivity(new Intent().setClassName(HealthSyncConfig.OHEALTH, "com.heytap.health.main.MainActivity")
                    .putExtra("tab", "3").putExtra("from_internal", false).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)); a.finish();
        } catch (RuntimeException error) { ProbeLog.info("HEALTH_SYNC_NATIVE_PANEL_LAUNCH_FAILED target=ohealth error=" + error.getClass().getSimpleName()); }
    }
    private String cachedImage(String deviceId) {
        SharedPreferences p = app.getSharedPreferences("watchlink_panel_cache_v1", Context.MODE_PRIVATE);
        if (!deviceId.equals(p.getString("deviceId", ""))) return "";
        String name = p.getString("image", "");
        if (!name.matches("watchlink_panel_[0-9a-f]{24}\\.(webp|png)")) return "";
        File file = new File(app.getCacheDir(), name); return file.isFile() ? file.getAbsolutePath() : "";
    }
    private String saveImage(String id, byte[] bytes) throws Exception {
        String ext = imageExtension(bytes); if (ext == null) return "";
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder hash = new StringBuilder(); for (int i = 0; i < 12; i++) hash.append(String.format(Locale.ROOT, "%02x", digest[i] & 255));
        File file = new File(app.getCacheDir(), "watchlink_panel_" + hash + ext);
        if (!file.isFile()) {
            File temp = new File(file.getPath() + ".tmp");
            try { Files.write(temp.toPath(), bytes); Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            finally { Files.deleteIfExists(temp.toPath()); }
        }
        app.getSharedPreferences("watchlink_panel_cache_v1", Context.MODE_PRIVATE).edit().putString("deviceId", id).putString("image", file.getName()).apply();
        // Keep recent in-use images for overlapping panel sessions; prune stale own cache only.
        File[] old = app.getCacheDir().listFiles((d, n) -> n.matches("watchlink_panel_[0-9a-f]{24}\\.(webp|png)(\\.tmp)?"));
        if (old != null) for (File f : old) if (!f.equals(file) && f.lastModified() < System.currentTimeMillis() - 86400000L) Files.deleteIfExists(f.toPath());
        return file.getAbsolutePath();
    }
    static String imageExtension(byte[] b) {
        if (b == null || b.length <= 64 || b.length > HealthDeviceWire.MAX_IMAGE) return null;
        if (b[0]=='R' && b[1]=='I' && b[2]=='F' && b[3]=='F' && b[8]=='W' && b[9]=='E' && b[10]=='B' && b[11]=='P') return ".webp";
        if ((b[0]&255)==137 && b[1]=='P' && b[2]=='N' && b[3]=='G' && b[4]==13 && b[5]==10 && b[6]==26 && b[7]==10) return ".png";
        return null;
    }
    void unavailable() { if (ready) return; failed = true; main.post(() -> { if (!closed) for (var e : new ArrayList<>(sessions.entrySet())) fallback(e.getKey(), e.getValue()); }); }
    private void fallback(Activity a, PanelSession s) {
        try { a.startActivity(new Intent(MyDevicesControlCenterRoute.PANEL_ACTION).setPackage(MyDevicesControlCenterRoute.HOST_PACKAGE)
                .putExtra("device_id", s.deviceId).putExtra("device_title", s.watchName).putExtra("device_mac_info", s.deviceId).putExtra("model_id", "OW19W3")); }
        catch (RuntimeException ignored) {} finally { a.finish(); }
    }
    private Class<?> load(String name) throws ClassNotFoundException { return Class.forName(name, false, loader); }
    private Method method(String symbol, Class<?>... args) throws Exception { String[] p = symbol.split("#"); Method m = load(p[0]).getDeclaredMethod(p[1], args); m.setAccessible(true); return m; }
    private static Field field(Class<?> c, String name, Class<?> type) throws Exception { Field f = c.getDeclaredField(name); if (f.getType()!=type || Modifier.isStatic(f.getModifiers())) throw new NoSuchFieldException(name); f.setAccessible(true); return f; }
    private static List<Field> fields(Class<?> c, Class<?> type) { List<Field> out = new ArrayList<>(); for (Field f : c.getDeclaredFields()) if (f.getType()==type && !Modifier.isStatic(f.getModifiers())) { f.setAccessible(true); out.add(f); } return out; }
    private static Field uniqueField(Class<?> c, Class<?> type) throws Exception { List<Field> matches = fields(c,type); if (matches.size()!=1) throw new NoSuchFieldException("Panel field shape"); return matches.get(0); }
    private static void requireVoid(Method m) throws Exception { if (m.getReturnType()!=void.class || Modifier.isStatic(m.getModifiers())) throw new NoSuchMethodException("Panel method shape"); m.setAccessible(true); }
    private int resource(String type, String name) throws Exception { int id = app.getResources().getIdentifier(name,type,app.getPackageName()); if(id==0)throw new NoSuchFieldException(name); return id; }
    private void hook(Method method, String id, XposedInterface.Hooker hooker) { hooks.add(HealthSyncHooks.hook(module,method,"healthsync.panel."+id).intercept(hooker)); }
    private void finishSessions() { for (var e : new ArrayList<>(sessions.entrySet())) { e.getValue().cancelled = true; if (!e.getKey().isFinishing()) e.getKey().finish(); } sessions.clear(); }
    @Override public synchronized void close() {
        closed=true; ready=false; worker.shutdownNow();
        if (listening) try { app.unregisterReceiver(chargeReceiver); } catch (RuntimeException ignored) {}
        if(settings!=null)try{settings.unregisterOnSharedPreferenceChangeListener(preferenceListener);}catch(RuntimeException ignored){}
        main.removeCallbacksAndMessages(null);
        // Finish projected activities before restoring the host's original callbacks.
        Runnable teardown=()->{ finishSessions(); for(var h:hooks)try{h.unhook();}catch(RuntimeException ignored){} hooks.clear(); };
        if(Looper.myLooper()==Looper.getMainLooper())teardown.run();else main.post(teardown);
    }
}
