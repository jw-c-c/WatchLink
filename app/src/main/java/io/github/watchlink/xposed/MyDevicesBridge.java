package io.github.watchlink.xposed;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.SystemClock;
import androidx.annotation.RequiresApi;
import io.github.libxposed.api.XposedInterface;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.compat.HostContract;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.alarm.probe.SenderVerifier;
import io.github.watchlink.alarm.probe.TargetProfile;
import io.github.watchlink.mydevices.MyDevicesCardCodec;
import io.github.watchlink.mydevices.MyDevicesControlCenterRoute;
import io.github.watchlink.mydevices.MyDevicesIconCache;
import io.github.watchlink.mydevices.MyDevicesWire;
import io.github.watchlink.setup.WatchLinkPrefs;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Pure zero-WatchLink-process bridge inside ColorOS MyDevices main process (com.heytap.mydevices 17.25.15+).
 * Installs core hooks synchronously during onPackageReady BEFORE DeviceApplication.attachBaseContext()/onCreate()
 * runs Koin initialization, so DeviceAppConfigManager, ConfigurationManager, AppAgentManager,
 * DeviceAppProviderQuery, and DeviceIconConverter see WatchLink's virtual watch device and official
 * Huawei Health watch PNG immediately on cold start without racing.
 */
@RequiresApi(34)
final class MyDevicesBridge {
    private static final String VIRTUAL_PKG = BuildConfig.APPLICATION_ID;
    private static final String CACHE_PREFS = BuildConfig.APPLICATION_ID + ".mydevices_card_cache_v1";

    private static final String DEVICE_APP_CONFIG_MGR = "com.heytap.mydevices.core.config.DeviceAppConfigManager";
    private static final String CONFIGURATION_MGR = "com.heytap.mydevices.core.config.ConfigurationManager";
    private static final String APP_AGENT_MGR = "com.heytap.mydevices.core.agent.AppAgentManager";
    private static final String DEVICE_APP_SCANNER = "com.heytap.mydevices.core.device.DeviceAppScannerImpl";
    private static final String DEVICE_APP_CLASS = "com.oplus.mydevices.domain.entities.config.DeviceApp";
    private static final String DEL_DEVICE_METHOD_CLASS = "com.oplus.mydevices.domain.entities.config.DelDeviceMethod";
    private static final String DEVICE_APP_CONFIG_CLASS = "com.oplus.mydevices.domain.entities.config.DeviceAppConfig";
    private static final String CARD_CONFIG_CLASS = "com.oplus.mydevices.domain.entities.config.CardConfig";
    private static final String DEVICE_APP_OBSERVER_CLASS = "com.oplus.mydevices.domain.ports.scanner.IDeviceAppObserver";
    private static final String DEVICE_INFO_KT_CLASS = "com.oplus.mydevices.domain.entities.device.DeviceInfoKt";
    private static final String DEVICE_ICON_CONVERTER_CLASS = "com.heytap.mydevices.core.converter.product.DeviceIconConverter";
    private static final String IDEVICE_CLASS = "com.oplus.mydevices.domain.ports.device.IDevice";
    private static final String ICON_CACHE_SUBDIR = "device_image";
    private static final String FILE_PROVIDER_URI_PREFIX = "content://com.oplus.mydevices.fileprovider/deviceIcon/";
    private static final String ICON_FILE_PREFIX = "watchlink_watch_icon_";

    private final XposedInterface module;
    private final ClassLoader loader;
    private final SharedPreferences earlyRemotePrefs;
    private final List<XposedInterface.HookHandle> handles = new ArrayList<>();
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "WatchLink-mydevices");
        t.setDaemon(true);
        return t;
    });

    private MyDevicesControlCenter controlCenter;
    private volatile Context app;
    private volatile HostSettings settings;
    private volatile SharedPreferences cachePrefs;
    private BroadcastReceiver syncReceiver;
    private volatile boolean active = true;
    private volatile boolean supportHookReady;
    private volatile boolean configHookReady;
    private volatile boolean observerHookReady;
    private volatile boolean queryHookReady;
    private boolean legacyMyDevices;

    private volatile MyDevicesCardCodec.CardSnapshot latestSnapshot;
    private volatile File customIconFile;
    private volatile String customIconHash = "";
    private volatile String customIconDeviceId = "";
    private volatile Object capturedObserver;
    private volatile Object capturedConfigManager;
    private volatile Field configManagerMapField;
    private volatile boolean observerAddedDevice;
    private volatile String lastObserverDeviceId = "";
    private volatile Object virtualDeviceApp;
    private volatile Object virtualDeviceAppConfig;
    private volatile long lastQueryLogElapsedMs;
    private volatile long lastIconPullElapsedMs;
    private Method observerOnAdd;
    private Method observerOnUpdated;
    private Method observerOnRemoved;

    private MyDevicesBridge(XposedInterface module, ClassLoader loader, SharedPreferences earlyRemotePrefs) {
        this.module = module;
        this.loader = loader;
        this.earlyRemotePrefs = earlyRemotePrefs;
    }

    /**
     * Installs all core MyDevices hooks synchronously during onPackageReady before
     * DeviceApplication.attachBaseContext()/onCreate() initializes Koin & ConfigurationManager.
     */
    static MyDevicesBridge installEarlyHook(XposedInterface module, ClassLoader loader, SharedPreferences remotePrefs) {
        MyDevicesBridge bridge = new MyDevicesBridge(module, loader, remotePrefs);
        bridge.installEarlyHooksSync();
        return bridge;
    }

    boolean isEarlyHookReady() {
        return supportHookReady && configHookReady && observerHookReady;
    }

    private void installEarlyHooksSync() {
        legacyMyDevices = hasLegacyMyDevicesContract();
        if (legacyMyDevices) ProbeLog.info("MYDEVICES_LEGACY_15_CONTRACT_READY");
        supportHookReady = installSupportHooks();
        configHookReady = installConfigHooks();
        observerHookReady = installObserverHooks();
        Class<?> queryCls = resolveProviderQueryByReflection();
        if (queryCls != null) {
            queryHookReady = installProviderQueryHooks(queryCls);
        }
        installPluginLookupHook();
        installIconConverterHooks();
        ProbeLog.info("MYDEVICES_EARLY_HOOK source=MY_DEVICES result="
                + (supportHookReady && configHookReady && observerHookReady && queryHookReady ? "APPLIED" : "UNAVAILABLE"));
    }

    void attachContext(Context hostContext, HostSettings hostSettings,
                       AlarmObserverInstaller installer, String[] sources) {
        if (!active) return;
        this.app = hostContext.getApplicationContext();
        this.settings = hostSettings;
        installControlCenterRoute();
        this.cachePrefs = this.app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE);
        if (cachePrefs.contains("mac")) cachePrefs.edit().remove("mac").apply();
        restoreCachedIconFile();
        if (latestSnapshot == null) {
            latestSnapshot = readCachedSnapshot();
        }

        if (!queryHookReady && installer != null && sources != null) {
            MyDevicesSymbolResolver.Symbols symbols = MyDevicesSymbolResolver.resolve(
                    installer, new ApkSymbolCache(this.app, "mydevices"), sources);
            ProbeLog.info("MYDEVICES_SYMBOLS_RESOLVED source=MY_DEVICES resolver="
                    + (symbols != null && symbols.ready() ? symbols.source() : "UNAVAILABLE"));
            if (symbols != null && symbols.ready()) {
                try {
                    queryHookReady = installProviderQueryHooks(loadClass(symbols.providerQueryClass()));
                } catch (Throwable ignored) {}
            }
        } else {
            ProbeLog.info("MYDEVICES_SYMBOLS_RESOLVED source=MY_DEVICES resolver="
                    + (legacyMyDevices ? "LEGACY_15" : "FAST_PATH"));
        }

        controlCenter = new MyDevicesControlCenter(module, this.app, loader, earlyRemotePrefs, worker,
                this::isCardEnabled, () -> { var snap=latestSnapshot; return snap!=null&&snap.valid()?snap.deviceId():null; }, this::pushObserverStateLocked);
        if (!legacyMyDevices) controlCenter.install(sources);
        registerSyncReceiver();
        hostSettings.onMyDevicesCardChanged(enabled -> worker.execute(() -> {
            if (!active) return;
            syncConfigMap(Boolean.TRUE.equals(enabled));
            if (Boolean.TRUE.equals(enabled)) {
                requestPullSafe();
                pushObserverStateLocked();
            } else {
                removeFromObserverLocked();
            }
        }));

        hostSettings.onHealthNativePanelChanged(enabled -> {
            try { worker.execute(() -> { if (active && isCardEnabled()) pushObserverStateLocked(); }); }
            catch (java.util.concurrent.RejectedExecutionException ignored) {}
        });
        boolean ready = supportHookReady && configHookReady && observerHookReady && queryHookReady;
        ProbeLog.info((ready ? "MYDEVICES_CARD_READY" : "MYDEVICES_CARD_DEGRADED") + " source=MY_DEVICES");

        if (legacyMyDevices) {
            ProbeLog.info(isCardEnabled() ? "MYDEVICES_LEGACY_ENABLED" : "MYDEVICES_LEGACY_DISABLED");
        }
        if (isCardEnabled()) {
            syncConfigMap(true);
            worker.schedule(() -> {
                if (active && isCardEnabled()) {
                    requestPullSafe();
                    pushObserverStateLocked();
                }
            }, 600L, TimeUnit.MILLISECONDS);
        }
    }

    void close() {
        active = false;
        if (controlCenter != null) controlCenter.close();
        HostSettings s = settings;
        if (s != null) { s.onMyDevicesCardChanged(null); s.onHealthNativePanelChanged(null); }
        capturedObserver = null;
        capturedConfigManager = null;
        Context ctx = app;
        if (syncReceiver != null && ctx != null) {
            try { ctx.unregisterReceiver(syncReceiver); } catch (RuntimeException ignored) {}
            syncReceiver = null;
        }
        synchronized (handles) {
            for (XposedInterface.HookHandle h : handles) {
                try { h.unhook(); } catch (RuntimeException ignored) {}
            }
            handles.clear();
        }
        worker.shutdownNow();
    }

    // 15.22.20: ht.b selects ht.c for ordinary device apps. ProductManager.s
    // otherwise rejects devices missing an OEM ProductInfo for the selected size.
    private void installLegacyCardRoutes() {
        try {
            Class<?> device = loadClass("aa.xz0");
            Method id = HostContract.instance(device, "getDeviceId", String.class);
            Method pkg = HostContract.instance(device, "getDeviceAppPackage", String.class);
            try {
                Class<?> spec = loadClass("com.oplus.mydevices.domain.entities.model.CardSpec");
                Object small = spec.getField("SMALL").get(null);
                if (!spec.isEnum() || !spec.isInstance(small)) throw new NoSuchFieldException();
                Method supports = HostContract.declaredInstance(loadClass("com.oplus.mydevices.smarthome.ProductManager"),
                        "s", boolean.class, device, spec);
                hook("mydevices.legacy.small", supports, chain -> {
                    Object result = chain.proceed();
                    if (active && Boolean.FALSE.equals(result) && chain.getArg(1) == small
                            && isCardEnabled() && currentWatch(chain.getArg(0), id, pkg)) {
                        ProbeLog.info("MYDEVICES_SMALL_CARD");
                        return true;
                    }
                    return result;
                });
            } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
                ProbeLog.failure("MYDEVICES_CARD_DEGRADED", error);
            }
            Class<?> producer = loadClass("aa.ht");
            Method caller = HostContract.declaredInstance(producer, "b", List.class, device);
            Method build = HostContract.declaredInstance(producer, "c", List.class, device);
            MyDevicesControlCenterRoute route = new MyDevicesControlCenterRoute(
                    loadClass("com.oplus.mydevices.domain.entities.plugin.ClickEvent"),
                    loadClass("com.oplus.mydevices.domain.entities.plugin.ClickParam"));
            module.deoptimize(caller);
            hook("mydevices.legacy.tap", build, chain -> {
                Object result = chain.proceed();
                Object item = chain.getArg(0);
                if (!active || !(result instanceof List<?> events) || !isCardEnabled()
                        || !currentWatch(item, id, pkg) || !isNativePanelRouteActive()) return result;
                try {
                    var updated = route.redirect((String) id.invoke(item), VIRTUAL_PKG, VIRTUAL_PKG,
                            io.github.watchlink.healthsync.HealthSyncConfig.OHEALTH, events);
                    if (updated != events) ProbeLog.info("MYDEVICES_CONTROL_CENTER_ROUTE_APPLIED");
                    return updated;
                } catch (ReflectiveOperationException | RuntimeException error) {
                    ProbeLog.failure("MYDEVICES_CONTROL_CENTER_ROUTE_FAILED", error);
                    return result;
                }
            });
            ProbeLog.info("MYDEVICES_CONTROL_CENTER_HOOK_READY");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            ProbeLog.failure("MYDEVICES_CONTROL_CENTER_HOOK_FAILED", error);
        }
    }

    private boolean currentWatch(Object item, Method id, Method pkg) {
        var snapshot = latestSnapshot;
        return item != null && snapshot != null && snapshot.valid()
                && VIRTUAL_PKG.equals(safeInvoke(pkg, item)) && snapshot.deviceId().equals(safeInvoke(id, item));
    }

    /** 17.25.15 classes.dex, main process, PackageReady loader: Ag.e -> Bg.buildDetailPanelClickEvent.
     * The OEM producer targets IDevice.getDeviceAppPackage(), which is WatchLink for our virtual
     * watch. Only its activity event must instead target the existing :cards host panel.
     */
    private void installControlCenterRoute() {
        if (legacyMyDevices) {
            installLegacyCardRoutes();
            return;
        }
        try {
            Class<?> device = loadClass(IDEVICE_CLASS);
            Method getId = HostContract.instance(device, "getMyDeviceId", String.class);
            Method getPkg = HostContract.instance(device, "getDeviceAppPackage", String.class);
            MyDevicesControlCenterRoute route = new MyDevicesControlCenterRoute(
                    loadClass("com.oplus.mydevices.domain.entities.plugin.ClickEvent"),
                    loadClass("com.oplus.mydevices.domain.entities.plugin.ClickParam"));
            Method build = HostContract.declaredInstance(loadClass("aa.Bg"),
                    "buildDetailPanelClickEvent", List.class, device);
            Method caller = HostContract.declaredInstance(loadClass("aa.Ag"), "e",
                    loadClass("com.oplus.mydevices.domain.entities.plugin.PanelDevice"), device, boolean.class);
            if (build.getDeclaringClass().getClassLoader() != loader
                    || caller.getDeclaringClass().getClassLoader() != loader) {
                throw new NoSuchMethodException("Click event defining loader changed");
            }
            // No host-version gate: validate the observed native ABI before registering a hook.
            module.deoptimize(caller);
            XposedInterface.HookBuilder builder = module.hook(build);
            if (module.getApiVersion() >= XposedInterface.API_102) builder.setId("mydevices.control.center.route");
            XposedInterface.HookHandle handle = builder.intercept(chain -> {
                Object result = chain.proceed();
                if (!active || !isCardEnabled() || !(result instanceof List<?> events)
                        || chain.getArg(0) == null) return result;
                try {
                    Object value = chain.getArg(0);
                    List<?> redirected = route.redirect((String) getId.invoke(value),
                            (String) getPkg.invoke(value), VIRTUAL_PKG, isNativePanelRouteActive()
                                    ? io.github.watchlink.healthsync.HealthSyncConfig.OHEALTH : MyDevicesControlCenterRoute.HOST_PACKAGE, events);
                    if (redirected != events) ProbeLog.info("MYDEVICES_CONTROL_CENTER_ROUTE_APPLIED");
                    return redirected;
                } catch (ReflectiveOperationException | RuntimeException error) {
                    ProbeLog.failure("MYDEVICES_CONTROL_CENTER_ROUTE_FAILED", error);
                    return result;
                }
            });
            synchronized (handles) { handles.add(handle); }
            ProbeLog.info("MYDEVICES_CONTROL_CENTER_HOOK_READY");
        } catch (Throwable error) {
            ProbeLog.failure("MYDEVICES_CONTROL_CENTER_HOOK_FAILED", error);
        }
    }

    private boolean isNativePanelRouteActive() {
        try {
            boolean enabled = settings != null ? settings.isHealthNativePanelEnabled()
                    : earlyRemotePrefs != null && earlyRemotePrefs.getBoolean(io.github.watchlink.healthsync.HealthSyncConfig.NATIVE_PANEL, false);
            if (!enabled || app == null) return false;
            app.getPackageManager().getApplicationInfo(io.github.watchlink.healthsync.HealthSyncConfig.OHEALTH, 0);
            return true;
        } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException unavailable) { return false; }
    }

    private boolean isCardEnabled() {
        HostSettings s = settings;
        if (s != null) return s.isMyDevicesCardEnabled();
        if (earlyRemotePrefs != null) {
            try {
                return earlyRemotePrefs.getBoolean(WatchLinkPrefs.KEY_MYDEVICES_CARD_ENABLED, false);
            } catch (RuntimeException ignored) {}
        }
        return false;
    }

    /** Exact ColorOS 15.22.20 method shapes, confirmed from its classes2.dex.
     * Prefer the named modern ABI; do not guess obfuscated names on other hosts.
     */
    private boolean hasLegacyMyDevicesContract() {
        try {
            Class<?> config = loadClass(CONFIGURATION_MGR);
            try {
                config.getDeclaredMethod("getAppConfigurations");
                return false;
            } catch (NoSuchMethodException expected) { }
            Class<?> support = loadClass(DEVICE_APP_CONFIG_MGR);
            Class<?> agent = loadClass(APP_AGENT_MGR);
            Class<?> observer = loadClass("aa.a01");
            Class<?> query = loadClass("aa.o60");
            Class<?> scanner = loadClass(DEVICE_APP_SCANNER);
            Field configs = config.getDeclaredField("d");
            if (!observer.isInterface() || Modifier.isStatic(configs.getModifiers())
                    || configs.getType() != java.util.concurrent.ConcurrentHashMap.class) return false;
            HostContract.declaredInstance(config, "w", List.class);
            HostContract.declaredInstance(config, "I", loadClass(DEVICE_APP_CONFIG_CLASS), String.class);
            HostContract.declaredInstance(config, "L", void.class);
            HostContract.declaredInstance(support, "c", boolean.class, String.class);
            HostContract.declaredInstance(support, "a", loadClass(DEVICE_APP_CLASS), String.class);
            HostContract.instance(observer, "b", void.class, String.class);
            HostContract.instance(observer, "c", void.class, String.class);
            HostContract.instance(observer, "a", void.class, String.class, boolean.class, String.class);
            HostContract.declaredInstance(agent, "f", void.class, String.class, observer);
            HostContract.declaredInstance(agent, "g", void.class, String.class);
            HostContract.declaredInstance(scanner, "E", query);
            HostContract.declaredInstance(query, "a", List.class, String.class);
            return true;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
            ProbeLog.failure("MYDEVICES_CARD_DEGRADED stage=legacy_abi", unavailable);
            return false;
        }
    }

    private boolean installSupportHooks() {
        try {
            Class<?> mgrCls = loadClass(DEVICE_APP_CONFIG_MGR);
            Class<?> deviceAppCls = loadClass(DEVICE_APP_CLASS);
            Class<?> delMethodCls = loadClass(DEL_DEVICE_METHOD_CLASS);
            Object delNone = Enum.valueOf(delMethodCls.asSubclass(Enum.class), "NONE");
            Constructor<?> ctor = deviceAppCls.getDeclaredConstructor(
                    String.class, String.class, long.class, int.class,
                    boolean.class, boolean.class, Boolean.class, delMethodCls);
            ctor.setAccessible(true);
            virtualDeviceApp = ctor.newInstance(
                    "WatchLink", VIRTUAL_PKG, 1L, 0, false, false, Boolean.FALSE, delNone);

            Method getPkg = deviceAppCls.getMethod("getPackageName");
            // 15.22.20 DevicesRemoteDataSource.loadDevices reads d(), bypassing j()'s cache.
            if (legacyMyDevices) {
                Method apps = HostContract.declaredInstance(mgrCls, "d", List.class);
                hook("mydevices.legacy.apps", apps, chain ->
                        includeVirtual(chain.proceed(), getPkg, virtualDeviceApp, "MYDEVICES_APP_LIST"));
            }
            Method cacheListMethod = findCacheListMethod(mgrCls);
            boolean hookedCache = false;
            if (cacheListMethod != null) {
                hook("mydevices.support.cache", cacheListMethod, chain -> {
                    Object result = chain.proceed();
                    if (!active || !isCardEnabled() || !(result instanceof List<?> list)) {
                        return result;
                    }
                    for (Object item : list) {
                        if (item != null && VIRTUAL_PKG.equals(safeInvoke(getPkg, item))) {
                            return result;
                        }
                    }
                    if (result instanceof CopyOnWriteArrayList<?>) {
                        CopyOnWriteArrayList<Object> copy = new CopyOnWriteArrayList<>(list);
                        copy.add(virtualDeviceApp);
                        return copy;
                    }
                    List<Object> copy = new ArrayList<>(list);
                    copy.add(virtualDeviceApp);
                    return copy;
                });
                hookedCache = true;
            }

            try {
                Method isSupport = mgrCls.getDeclaredMethod(legacyMyDevices ? "c" : "isSupport", String.class);
                hook("mydevices.is.support", isSupport, chain -> {
                    if (active && isCardEnabled() && VIRTUAL_PKG.equals(chain.getArg(0))) {
                        return Boolean.TRUE;
                    }
                    return chain.proceed();
                });
                hookedCache = true;
            } catch (NoSuchMethodException ignored) {}

            try {
                Method getDeviceApp = mgrCls.getDeclaredMethod(legacyMyDevices ? "a" : "getDeviceApp", String.class);
                hook("mydevices.get.device.app", getDeviceApp, chain -> {
                    if (active && isCardEnabled() && VIRTUAL_PKG.equals(chain.getArg(0))) {
                        return virtualDeviceApp;
                    }
                    return chain.proceed();
                });
            } catch (NoSuchMethodException ignored) {}

            return hookedCache;
        } catch (Throwable unavailable) {
            ProbeLog.failure("MYDEVICES_CARD_DEGRADED", unavailable);
            return false;
        }
    }

    private Object includeVirtual(Object result, Method packageName, Object extra, String event) {
        if (!active || !isCardEnabled() || extra == null || !(result instanceof List<?> list)) return result;
        for (Object item : list) {
            if (!packageName.getDeclaringClass().isInstance(item)) return result;
            if (VIRTUAL_PKG.equals(safeInvoke(packageName, item))) return result;
        }
        List<Object> copy = new ArrayList<>(list);
        copy.add(extra);
        ProbeLog.info(event + " source=MY_DEVICES");
        return copy;
    }

    // Both initial configuration and later package refreshes notify DevicesManager directly.
    private void installLegacyConfigDelivery(Method getPkg) throws ReflectiveOperationException {
        Class<?> callback = loadClass("com.heytap.mydevices.core.device.DevicesManager$c");
        if (!loadClass("aa.bz0").isAssignableFrom(callback)) throw new NoSuchMethodException();
        Method delivered = HostContract.declaredInstance(callback, "b", void.class, List.class);
        hook("mydevices.legacy.delivery", delivered, chain -> {
            Object original = chain.getArg(0);
            Object configs = includeVirtual(original, getPkg, virtualDeviceAppConfig, "MYDEVICES_CONFIG_LIST");
            return configs == original ? chain.proceed() : chain.proceed(new Object[]{configs});
        });
        Class<?> facade = loadClass("aa.qx");
        HostContract.declaredInstance(loadClass(DEVICE_APP_SCANNER), "z", facade);
        Method list = HostContract.declaredInstance(facade, "a", List.class);
        hook("mydevices.legacy.scanner", list, chain ->
                includeVirtual(chain.proceed(), getPkg, virtualDeviceAppConfig, "MYDEVICES_CONFIG_LIST"));
    }

    private boolean installConfigHooks() {
        try {
            Class<?> cfgMgrCls = loadClass(CONFIGURATION_MGR);
            Class<?> appCfgCls = loadClass(DEVICE_APP_CONFIG_CLASS);
            Class<?> cardCfgCls = loadClass(CARD_CONFIG_CLASS);
            Constructor<?> cardCtor = cardCfgCls.getDeclaredConstructor(
                    String.class, long.class, int.class, int.class);
            cardCtor.setAccessible(true);
            Object cardCfg = cardCtor.newInstance(VIRTUAL_PKG, 1L, 0, 1);

            Constructor<?> appCfgCtor = appCfgCls.getDeclaredConstructor(
                    String.class, long.class, String.class, cardCfgCls, int.class, String.class, String.class);
            appCfgCtor.setAccessible(true);
            virtualDeviceAppConfig = appCfgCtor.newInstance(
                    VIRTUAL_PKG, (long) BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME,
                    cardCfg, -1, MyDevicesCardCodec.VIRTUAL_AUTHORITY, MyDevicesCardCodec.VIRTUAL_TABLE);

            configManagerMapField = legacyMyDevices ? cfgMgrCls.getDeclaredField("d") : findMapField(cfgMgrCls);
            if (configManagerMapField != null) configManagerMapField.setAccessible(true);

            Method getPkg = appCfgCls.getMethod("getPackageName");
            if (legacyMyDevices) {
                try {
                    installLegacyConfigDelivery(getPkg);
                } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
                    ProbeLog.failure("MYDEVICES_CARD_DEGRADED", unavailable);
                }
            }
            Method getConfigs = cfgMgrCls.getDeclaredMethod(legacyMyDevices ? "w" : "getAppConfigurations");
            hook("mydevices.app.configs", getConfigs, chain -> {
                capturedConfigManager = chain.getThisObject();
                Object result = chain.proceed();
                if (!active || !isCardEnabled() || !(result instanceof List<?> list)) {
                    return result;
                }
                for (Object item : list) {
                    if (item != null && VIRTUAL_PKG.equals(safeInvoke(getPkg, item))) {
                        return result;
                    }
                }
                List<Object> copy = new ArrayList<>(list);
                copy.add(virtualDeviceAppConfig);
                return copy;
            });

            try {
                Method getOrParse = cfgMgrCls.getDeclaredMethod(legacyMyDevices ? "I" : "getOrParseCardXmlConfig", String.class);
                hook("mydevices.app.config.pkg", getOrParse, chain -> {
                    capturedConfigManager = chain.getThisObject();
                    if (active && isCardEnabled() && VIRTUAL_PKG.equals(chain.getArg(0))) {
                        return virtualDeviceAppConfig;
                    }
                    return chain.proceed();
                });
            } catch (NoSuchMethodException ignored) {}

            try {
                Method queryAppConfig = cfgMgrCls.getDeclaredMethod(legacyMyDevices ? "L" : "queryAppConfig");
                hook("mydevices.app.config.query", queryAppConfig, chain -> {
                    Object mgr = chain.getThisObject();
                    capturedConfigManager = mgr;
                    if (active && isCardEnabled()) {
                        putInConfigMap(mgr, true);
                    }
                    Object res = chain.proceed();
                    if (active && isCardEnabled()) {
                        putInConfigMap(mgr, true);
                    }
                    return res;
                });
            } catch (NoSuchMethodException ignored) {}

            return true;
        } catch (Throwable unavailable) {
            ProbeLog.failure("MYDEVICES_CARD_DEGRADED", unavailable);
            return false;
        }
    }

    private boolean installObserverHooks() {
        try {
            Class<?> agentCls = loadClass(APP_AGENT_MGR);
            Class<?> obsCls = loadClass(legacyMyDevices ? "aa.a01" : DEVICE_APP_OBSERVER_CLASS);
            observerOnAdd = obsCls.getMethod(legacyMyDevices ? "b" : "onDeviceAdd", String.class);
            observerOnUpdated = obsCls.getMethod(legacyMyDevices ? "c" : "onDeviceUpdated", String.class);
            observerOnRemoved = obsCls.getMethod(legacyMyDevices ? "a" : "onDeviceRemoved", String.class, boolean.class, String.class);

            Method addObs = agentCls.getDeclaredMethod(legacyMyDevices ? "f" : "addDeviceObserver", String.class, obsCls);
            hook("mydevices.observer.add", addObs, chain -> {
                Object res = chain.proceed();
                if (active && VIRTUAL_PKG.equals(chain.getArg(0)) && chain.getArg(1) != null) {
                    capturedObserver = chain.getArg(1);
                    observerAddedDevice = false;
                    ProbeLog.info("MYDEVICES_OBSERVER_CAPTURED source=MY_DEVICES");
                    worker.execute(() -> {
                        if (active && isCardEnabled()) {
                            requestPullSafe();
                            pushObserverStateLocked();
                        }
                    });
                }
                return res;
            });

            try {
                Method removeObs = agentCls.getDeclaredMethod(legacyMyDevices ? "g" : "removeDeviceObserver", String.class);
                hook("mydevices.observer.remove", removeObs, chain -> {
                    if (active && VIRTUAL_PKG.equals(chain.getArg(0))) {
                        capturedObserver = null;
                        observerAddedDevice = false;
                    }
                    return chain.proceed();
                });
            } catch (NoSuchMethodException ignored) {}
            return true;
        } catch (Throwable unavailable) {
            ProbeLog.failure("MYDEVICES_CARD_DEGRADED", unavailable);
            return false;
        }
    }

    private Class<?> resolveProviderQueryByReflection() {
        try {
            if (legacyMyDevices) return loadClass("aa.o60");
            Class<?> scannerCls = loadClass(DEVICE_APP_SCANNER);
            for (Method m : scannerCls.getDeclaredMethods()) {
                Class<?> ret = m.getReturnType();
                if (ret == null || ret.isPrimitive() || ret == Object.class || ret.getName().startsWith("java.")) {
                    continue;
                }
                try {
                    Method qa = ret.getDeclaredMethod("queryAllDevices", String.class);
                    Method qb = ret.getDeclaredMethod("queryDeviceById", String.class, String.class);
                    if (List.class.isAssignableFrom(qa.getReturnType()) && qb.getReturnType() == String.class) {
                        return ret;
                    }
                } catch (NoSuchMethodException ignored) {}
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private boolean installProviderQueryHooks(Class<?> queryCls) {
        try {
            Method queryAll = queryCls.getDeclaredMethod(legacyMyDevices ? "a" : "queryAllDevices", String.class);
            Method queryById = legacyMyDevices ? null
                    : queryCls.getDeclaredMethod("queryDeviceById", String.class, String.class);
            hook("mydevices.provider.all", queryAll, chain -> {
                Object rawUri = chain.getArg(0);
                if (active && isVirtualUri(rawUri)) {
                    if (!isCardEnabled()) return Collections.emptyList();
                    String json = currentDeviceJson();
                    if (json.isEmpty()) {
                        worker.execute(this::requestPullSafe);
                        return Collections.emptyList();
                    }
                    logQueryServedThrottled();
                    return Collections.singletonList(json);
                }
                return chain.proceed();
            });
            // 15.22.20 filters IDs in DeviceAppScannerImpl.A after querying the whole list.
            if (queryById != null) hook("mydevices.provider.byid", queryById, chain -> {
                Object rawUri = chain.getArg(0);
                if (active && isVirtualUri(rawUri)) {
                    if (!isCardEnabled()) return "";
                    MyDevicesCardCodec.CardSnapshot snap = ensureSnapshot();
                    Object requestedId = chain.getArg(1);
                    if (snap != null && snap.valid()
                            && (requestedId == null || snap.deviceId().equals(requestedId))) {
                        logQueryServedThrottled();
                        return currentDeviceJson();
                    }
                    worker.execute(this::requestPullSafe);
                    return "";
                }
                return chain.proceed();
            });
            return true;
        } catch (Throwable unavailable) {
            ProbeLog.failure("MYDEVICES_CARD_DEGRADED", unavailable);
            return false;
        }
    }

    private void installPluginLookupHook() {
        if (legacyMyDevices) return; // No getPluginLookupPackage in this ABI.
        try {
            Class<?> ktCls = loadClass(DEVICE_INFO_KT_CLASS);
            Class<?> iDeviceCls = loadClass(IDEVICE_CLASS);
            Method getPkg = iDeviceCls.getMethod("getPackageName");
            Method getId = iDeviceCls.getMethod("getId");
            Method lookup = ktCls.getDeclaredMethod("getPluginLookupPackage", iDeviceCls);
            hook("mydevices.icon.plugin.pkg", lookup, chain -> {
                if (active && isCardEnabled() && isVirtualDevice(chain.getArg(0), getPkg, getId)) {
                    return TargetProfile.MY_DEVICES.packageName;
                }
                return chain.proceed();
            });
        } catch (Throwable ignored) {}
    }

    private void installIconConverterHooks() {
        try {
            Class<?> converterCls = loadClass(DEVICE_ICON_CONVERTER_CLASS);
            Class<?> iDeviceCls = loadClass(legacyMyDevices ? "aa.xz0" : IDEVICE_CLASS);
            Method getId = HostContract.instance(iDeviceCls, legacyMyDevices ? "getDeviceId" : "getId", String.class);

            try {
                Method getIconFile = HostContract.declaredInstance(converterCls, legacyMyDevices ? "e" : "getIconFileByRawUri", File.class, iDeviceCls);
                hook("mydevices.icon.file", getIconFile, chain -> {
                    File icon = currentCustomIconFile();
                    if (active && isCardEnabled() && icon != null
                            && customIconDeviceId.equals(safeInvoke(getId, chain.getArg(0)))) {
                        return icon;
                    }
                    return chain.proceed();
                });
            } catch (NoSuchMethodException ignored) {}

            try {
                Method convertUri = HostContract.declaredInstance(converterCls, legacyMyDevices ? "c" : "convertIconUri", String.class, iDeviceCls);
                hook("mydevices.icon.uri", convertUri, chain -> {
                    File icon = currentCustomIconFile();
                    if (active && isCardEnabled() && icon != null
                            && customIconDeviceId.equals(safeInvoke(getId, chain.getArg(0)))) {
                        return customIconContentUri(icon);
                    }
                    return chain.proceed();
                });
            } catch (NoSuchMethodException ignored) {}

            try {
                Method getBitmap = HostContract.declaredInstance(converterCls, legacyMyDevices ? "d" : "getDeviceBitmapIcon", Bitmap.class, iDeviceCls, int.class);
                hook("mydevices.icon.bitmap", getBitmap, chain -> {
                    File icon = currentCustomIconFile();
                    if (active && isCardEnabled() && icon != null
                            && customIconDeviceId.equals(safeInvoke(getId, chain.getArg(0)))) {
                        try {
                            Bitmap bmp = BitmapFactory.decodeFile(icon.getAbsolutePath());
                            if (bmp != null) return bmp;
                        } catch (Throwable ignored) {}
                    }
                    return chain.proceed();
                });
            } catch (NoSuchMethodException ignored) {}
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            ProbeLog.failure("MYDEVICES_CARD_DEGRADED stage=icon", unavailable);
        }
    }

    private static boolean isVirtualDevice(Object dev, Method getPkg, Method getId) {
        if (dev == null) return false;
        Object pkg = safeInvoke(getPkg, dev);
        if (VIRTUAL_PKG.equals(pkg)) return true;
        Object id = safeInvoke(getId, dev);
        return id instanceof String s && s.startsWith(MyDevicesCardCodec.DEVICE_ID_PREFIX);
    }

    private File currentCustomIconFile() {
        File f = customIconFile;
        MyDevicesCardCodec.CardSnapshot snap = latestSnapshot;
        return snap != null && snap.deviceId().equals(customIconDeviceId)
                && f != null && f.isFile() && f.length() > 64 ? f : null;
    }

    /**
     * Exact FileProvider content URI matching res/xml/file_paths.xml in MyDevices 17.25.15:
     * <cache-path name="deviceIcon" path="device_image/" /> -> content://com.oplus.mydevices.fileprovider/deviceIcon/<file>.
     * Required by QuickCardDeviceDataConverter.b() (which checks content:// + cacheDir/device_image/<file>).
     */
    private static String customIconContentUri(File icon) {
        return FILE_PROVIDER_URI_PREFIX + icon.getName();
    }

    private File iconCacheDir(Context ctx) {
        File base = ctx.getCacheDir();
        if (base == null) return null;
        File dir = new File(base, ICON_CACHE_SUBDIR);
        if (!dir.isDirectory() && !dir.mkdirs()) return null;
        return dir;
    }

    private static String detectIconExtension(byte[] bytes) {
        if (bytes != null && bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return ".webp";
        }
        return ".png";
    }

    private void persistCustomIcon(String deviceId, byte[] pngBytes, String hash) {
        Context ctx = app;
        if (ctx == null || pngBytes == null || pngBytes.length <= 64 || pngBytes.length > 220 * 1024
                || hash == null || hash.isEmpty() || !hash.matches("[A-Za-z0-9_-]{4,32}")) {
            return;
        }
        if (hash.equals(customIconHash) && currentCustomIconFile() != null) return;
        File dir = iconCacheDir(ctx);
        if (dir == null || !dir.isDirectory()) return;
        String ext = detectIconExtension(pngBytes);
        String fileName = MyDevicesIconCache.fileName(deviceId, hash, ".webp".equals(ext));
        if (fileName == null) return;
        File target = new File(dir, fileName);
        File tmp = new File(dir, ICON_FILE_PREFIX + hash + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(pngBytes);
            out.flush();
        } catch (Exception ignored) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(target)) {
            tmp.delete();
            return;
        }
        File[] existing = dir.listFiles();
        if (existing != null) {
            for (File old : existing) {
                if (old.isFile() && old.getName().startsWith(ICON_FILE_PREFIX)
                        && !old.getName().equals(target.getName())) {
                    old.delete();
                }
            }
        }
        customIconFile = target;
        customIconHash = hash;
        customIconDeviceId = deviceId;
        ProbeLog.info("MYDEVICES_ICON_SAVED source=MY_DEVICES");
        SharedPreferences prefs = cachePrefs;
        if (prefs != null) {
            try {
                prefs.edit()
                        .putString("iconHash", hash)
                        .putString("iconFileName", fileName)
                        .putString("iconDeviceId", deviceId)
                        .apply();
            } catch (RuntimeException ignored) {}
        }
    }

    private void restoreCachedIconFile() {
        Context ctx = app;
        SharedPreferences prefs = cachePrefs;
        if (ctx == null || prefs == null) return;
        try {
            String hash = prefs.getString("iconHash", "");
            if (hash == null || !hash.matches("[A-Za-z0-9_-]{4,32}")) return;
            File dir = iconCacheDir(ctx);
            if (dir == null) return;
            String savedName = prefs.getString("iconFileName", "");
            String deviceId = prefs.getString("iconDeviceId", "");
            // Legacy unscoped files have no trustworthy device association; refresh via Health.
            if (!MyDevicesIconCache.belongsTo(deviceId, savedName)) return;
            File f = new File(dir, savedName);
            if (f.isFile() && f.length() > 64) {
                customIconFile = f;
                customIconHash = hash;
                customIconDeviceId = deviceId;
            }
        } catch (RuntimeException ignored) {}
    }

    private void registerSyncReceiver() {
        Context ctx = app;
        if (ctx == null) return;
        try {
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (!active || intent == null || !MyDevicesWire.ACTION_SYNC.equals(intent.getAction())) return;
                    int uid = getSentFromUid();
                    String pkg = getSentFromPackage();
                    if (uid < 0 || !TargetProfile.HEALTH.packageName.equals(pkg)
                            || intent.getComponent() != null
                            || !TargetProfile.MY_DEVICES.packageName.equals(intent.getPackage())
                            || (intent.getFlags() & Intent.FLAG_RECEIVER_REGISTERED_ONLY) == 0) {
                        return;
                    }
                    PendingResult pending = goAsync();
                    try {
                        worker.execute(() -> {
                            try {
                                if (!active || !SenderVerifier.verifyReminderSender(ctx, TargetProfile.HEALTH, uid, pkg)) {
                                    return;
                                }
                                MyDevicesCardCodec.CardSnapshot snap = MyDevicesWire.fromSyncIntent(intent);
                                if (snap == null) return;
                                var previous = latestSnapshot;
                                String previousIcon = customIconHash;
                                latestSnapshot = snap;
                                byte[] iconPng = intent.getByteArrayExtra(MyDevicesWire.EXTRA_ICON_PNG);
                                String iconHash = intent.getStringExtra(MyDevicesWire.EXTRA_ICON_HASH);
                                if (iconPng != null && iconHash != null) {
                                    persistCustomIcon(snap.deviceId(), iconPng, iconHash);
                                } else if(intent.getBooleanExtra(MyDevicesWire.EXTRA_ICON_CLEAR,false)) {
                                    customIconFile=null;customIconHash="";customIconDeviceId="";
                                    if(cachePrefs!=null)cachePrefs.edit().remove("iconHash").remove("iconFileName").remove("iconDeviceId").apply();
                                }
                                if (snap != null) {
                                    latestSnapshot = snap;
                                    writeCachedSnapshot(snap);
                                    if (isCardEnabled()) {
                                        syncConfigMap(true);
                                        pushObserverStateLocked();
                                        if (controlCenter != null && (previous == null || !previous.deviceId().equals(snap.deviceId())
                                                || previous.batteryPercent()!=snap.batteryPercent() || previous.charging()!=snap.charging()
                                                || previous.connected()!=snap.connected() || !previous.watchName().equals(snap.watchName())
                                                || !previousIcon.equals(customIconHash))) controlCenter.snapshotChanged();
                                        ProbeLog.info("MYDEVICES_CARD_UPDATED source=MY_DEVICES");
                                    }
                                }
                            } catch (RuntimeException ignored) {
                            } finally {
                                pending.finish();
                            }
                        });
                    } catch (RuntimeException shuttingDown) {
                        pending.finish();
                    }
                }
            };
            ctx.registerReceiver(r, new IntentFilter(MyDevicesWire.ACTION_SYNC), Context.RECEIVER_EXPORTED);
            syncReceiver = r;
        } catch (RuntimeException ignored) {}
    }

    private void syncConfigMap(boolean enabled) {
        Object mgr = capturedConfigManager;
        if (mgr != null) putInConfigMap(mgr, enabled);
    }

    @SuppressWarnings("unchecked")
    private void putInConfigMap(Object mgr, boolean enabled) {
        Field f = configManagerMapField;
        if (mgr == null || f == null || virtualDeviceAppConfig == null) return;
        try {
            Object raw = f.get(mgr);
            if (raw instanceof Map<?, ?> map) {
                Map<Object, Object> m = (Map<Object, Object>) map;
                if (enabled) m.put(VIRTUAL_PKG, virtualDeviceAppConfig);
                else m.remove(VIRTUAL_PKG);
            }
        } catch (Throwable ignored) {}
    }

    private void requestPullSafe() {
        Context ctx = app;
        if (ctx != null && active && isCardEnabled()) {
            try { MyDevicesWire.requestPullFromHealth(ctx); } catch (RuntimeException ignored) {}
        }
    }

    private void pushObserverStateLocked() {
        Object obs = capturedObserver;
        MyDevicesCardCodec.CardSnapshot snap = ensureSnapshot();
        if (obs == null || snap == null || !snap.valid()) return;
        try {
            if (!observerAddedDevice || !snap.deviceId().equals(lastObserverDeviceId)) {
                if (observerOnAdd != null) {
                    observerOnAdd.invoke(obs, snap.deviceId());
                    observerAddedDevice = true;
                    lastObserverDeviceId = snap.deviceId();
                }
            } else if (observerOnUpdated != null) {
                observerOnUpdated.invoke(obs, snap.deviceId());
            }
        } catch (Throwable ignored) {}
    }

    private void removeFromObserverLocked() {
        Object obs = capturedObserver;
        String id = lastObserverDeviceId;
        if (obs == null || id == null || id.isEmpty() || observerOnRemoved == null) return;
        try {
            observerOnRemoved.invoke(obs, id, false, VIRTUAL_PKG);
            observerAddedDevice = false;
        } catch (Throwable ignored) {}
    }

    private MyDevicesCardCodec.CardSnapshot ensureSnapshot() {
        MyDevicesCardCodec.CardSnapshot snap = latestSnapshot;
        if (snap == null && cachePrefs != null) {
            snap = readCachedSnapshot();
            if (snap != null) latestSnapshot = snap;
        }
        return snap;
    }

    private String currentDeviceJson() {
        MyDevicesCardCodec.CardSnapshot snap = ensureSnapshot();
        if (snap == null || !snap.valid()) return "";
        File icon = currentCustomIconFile();
        if (icon == null) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastIconPullElapsedMs >= 10_000L) {
                lastIconPullElapsedMs = now;
                try { worker.execute(this::requestPullSafe); } catch (RuntimeException ignored) {}
            }
        }
        String iconUri = icon != null ? customIconContentUri(icon) : null;
        return MyDevicesCardCodec.toDeviceDataJson(snap, VIRTUAL_PKG, iconUri);
    }

    private void logQueryServedThrottled() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastQueryLogElapsedMs >= 5_000L) {
            lastQueryLogElapsedMs = now;
            ProbeLog.info("MYDEVICES_QUERY_SERVED source=MY_DEVICES");
        }
    }

    private void hook(String id, Method method, XposedInterface.Hooker hooker) {
        XposedInterface.HookBuilder builder = module.hook(method);
        if (module.getApiVersion() >= XposedInterface.API_102) {
            builder.setId(id);
        }
        XposedInterface.HookHandle handle = builder.intercept(hooker);
        synchronized (handles) {
            handles.add(handle);
        }
    }

    private Class<?> loadClass(String name) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    private static Method findCacheListMethod(Class<?> mgrCls) {
        Method found = null;
        for (Method m : mgrCls.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (Modifier.isStatic(mod) || m.isSynthetic()) continue;
            if (m.getParameterCount() != 0) continue;
            if (CopyOnWriteArrayList.class.isAssignableFrom(m.getReturnType())) {
                if (found != null) return null;
                found = m;
            }
        }
        return found;
    }

    private static Field findMapField(Class<?> cfgMgrCls) {
        for (Field f : cfgMgrCls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && Map.class.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static boolean isVirtualUri(Object rawUri) {
        if (!(rawUri instanceof String uri)) return false;
        return MyDevicesCardCodec.isVirtualProvider(uri);
    }

    private static Object safeInvoke(Method m, Object target) {
        try { return m.invoke(target); } catch (Throwable ignored) { return null; }
    }

    private MyDevicesCardCodec.CardSnapshot readCachedSnapshot() {
        SharedPreferences prefs = cachePrefs;
        if (prefs == null) return null;
        try {
            String id = prefs.getString("deviceId", "");
            String name = prefs.getString("watchName", "");
            if (id == null || id.isEmpty() || name == null || name.isEmpty()) return null;
            MyDevicesCardCodec.CardSnapshot snap = new MyDevicesCardCodec.CardSnapshot(
                    id, name, "",
                    false, prefs.getInt("battery", -1), false,
                    prefs.getLong("updatedAt", 0L));
            return snap.valid() ? snap : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private void writeCachedSnapshot(MyDevicesCardCodec.CardSnapshot snap) {
        SharedPreferences prefs = cachePrefs;
        if (prefs == null) return;
        try {
            prefs.edit()
                    .putString("deviceId", snap.deviceId())
                    .putString("watchName", snap.watchName())
                    .remove("mac")
                    .putInt("battery", snap.batteryPercent())
                    .putLong("updatedAt", snap.updatedAtMs())
                    .apply();
        } catch (RuntimeException ignored) {}
    }
}
