package io.github.watchlink.xposed;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import io.github.libxposed.api.XposedInterface;
import io.github.watchlink.BuildConfig;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.alarm.probe.SenderVerifier;
import io.github.watchlink.alarm.probe.TargetProfile;
import io.github.watchlink.setup.HealthPurificationConfig;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Health 17.0.10.330 and 17.0.11.300; defining PathClassLoader, main/core and minimal auxiliary-process hooks.
 * Startup hooks are armed before Application.onCreate and provider initialization. All scheduling,
 * preference mirroring, package/widget queries and cleanup run outside feature callbacks.
 */
@android.annotation.TargetApi(34) // WatchLinkModule gates every entry on Android 14 or later.
final class HealthPurificationBridge implements AutoCloseable {
    final XposedInterface module;
    final ClassLoader loader;
    final String process;
    final boolean isMain;
    final boolean isDaemon;
    final boolean isWidget;
    final boolean isAuxiliary;
    final Handler main = new Handler(Looper.getMainLooper());
    final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, task -> {
        Thread t = new Thread(task, "WatchLink-health-purification");
        t.setDaemon(true);
        return t;
    });
    private final List<XposedInterface.HookHandle> handles = new ArrayList<>();
    private final SharedPreferences remote;
    private final AtomicBoolean applying = new AtomicBoolean();
    private final SharedPreferences.OnSharedPreferenceChangeListener listener;
    volatile boolean closed;
    volatile boolean compatible;
    volatile boolean legacy15;
    volatile boolean ready;
    volatile Context context;
    volatile Application application;
    volatile SharedPreferences local;
    volatile HealthPurificationConfig config;
    private HealthPurificationScheduling scheduling;
    private HealthMainProcessRelease release;
    private HostImageMemoryRelease imageMemory;
    private HealthPlanIdleRelease plans;
    private HealthPlanPauseBridge planPause;
    private HealthBackgroundCoordinator background;
    private HealthTaskRemovalRelease taskRemoval;
    private HealthRemoteWorkBridge remoteWork;
    private HealthWorkPauseCoordinator workPause;
    private HealthNotificationRecovery notificationRecovery;
    private volatile Object monitorInstance;
    private volatile Object apmsInstance;
    private volatile HealthPurificationConfig applied;

    HealthPurificationBridge(XposedInterface module, ClassLoader loader, String process, SharedPreferences remote) {
        this.module = module;
        this.loader = loader;
        this.process = process;
        this.remote = remote;
        isMain = HealthPurificationPolicy.PACKAGE.equals(process);
        isDaemon = (HealthPurificationPolicy.PACKAGE + ":DaemonService").equals(process);
        isWidget = HealthPurificationPolicy.WIDGET_PROCESS.equals(process);
        isAuxiliary = !isMain && !HealthTaskRemovalRelease.isCore(process);
        config = HealthPurificationPreferences.read(remote, null);
        worker.setRemoveOnCancelPolicy(true);
        listener = (prefs, key) -> {
            if (closed || key != null && !HealthPurificationConfig.isKey(key)) return;
            config = HealthPurificationPreferences.read(remote, local);
            execute(this::applySettings);
        };
    }

    synchronized void install(Context existingContext) {
        if (closed) return;
        try {
            if (remote != null) remote.registerOnSharedPreferenceChangeListener(listener);
        } catch (RuntimeException error) { failure("PREFS_LISTENER", error); }
        // This bootstrap is intentionally not behind compatible: it establishes host identity.
        // Each feature independently validates its defining loader and exact method signature.
        try {
            Method attach = method("com.huawei.health.HealthApplication", "attachBaseContext", void.class, Context.class);
            add(attach, "bootstrap.attach", chain -> {
                prepare((Context) chain.getArg(0));
                return chain.proceed();
            }, false);
            Method create = method("com.huawei.health.HealthApplication", "onCreate", void.class);
            add(create, "bootstrap.create", chain -> {
                Object result = chain.proceed();
                if (!closed && chain.getThisObject() instanceof Application app) start(app);
                return result;
            }, false);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError error) {
            failure("BOOTSTRAP", error);
        }
        workPause = new HealthWorkPauseCoordinator(this);
        background = new HealthBackgroundCoordinator(this);
        background.install();
        taskRemoval = new HealthTaskRemovalRelease(this);
        taskRemoval.install();
        if (!isAuxiliary) {
            installMonitors();
            installTelemetry();
            remoteWork = new HealthRemoteWorkBridge(this);
            remoteWork.install();
            workPause.install();
            planPause = new HealthPlanPauseBridge(this);
            planPause.install();
            installBindings();
            scheduling = new HealthPurificationScheduling(this);
            scheduling.install();
        }
        if (isDaemon) {
            notificationRecovery = new HealthNotificationRecovery(this);
            notificationRecovery.install();
        }
        if (isMain || isWidget) {
            release = new HealthMainProcessRelease(this);
        }
        if (isMain) {
            plans = new HealthPlanIdleRelease(this, release);
            plans.install();
            installStartupSdks();
        }
        if (isWidget) release.installWidgetReceiver();
        if (existingContext != null) {
            // Historical cold-start reasons cannot describe the UI state at hot-reload time.
            // Wait for fresh Activity lifecycle evidence instead of classifying an old launch.
            background.existingProcess();
            prepare(existingContext);
            Context app = existingContext.getApplicationContext();
            if (app instanceof Application a) start(a);
        }
    }

    private synchronized void prepare(Context base) {
        if (closed || context != null || base == null) return;
        context = base;
        try {
            compatible = HealthPurificationPolicy.PACKAGE.equals(base.getPackageName())
                    && SenderVerifier.trustedReminderTarget(base, TargetProfile.HEALTH);
            // Separate per-process fallback files avoid Android multi-process SharedPreferences races.
            String suffix = isMain ? "main" : isDaemon ? "daemon" : isWidget ? "widget"
                    : isAuxiliary ? "aux_" + process.substring(process.indexOf(':') + 1) : "phone";
            local = base.getSharedPreferences(BuildConfig.APPLICATION_ID + ".purification_" + suffix, Context.MODE_PRIVATE);
            config = HealthPurificationPreferences.read(remote, local);
            if (compatible && !isAuxiliary) {
                try {
                    var info = base.getPackageManager().getPackageInfo(HealthPurificationPolicy.PACKAGE, 0);
                    legacy15 = HealthPurificationConfig.LEGACY_VERSION.equals(info.versionName)
                            && info.getLongVersionCode() == 1500104340L;
                } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException error) {
                    failure("VERSION", error);
                }
                if (legacy15) installLegacy15();
            }
            event(compatible ? "COMPATIBLE" : "UNSUPPORTED_HOST");
        } catch (Exception | LinkageError error) { compatible = false; failure("HOST_CHECK", error); }
    }

    private void start(Application app) {
        if (closed || ready) return;
        prepare(app);
        application = app;
        if (isMain && compatible && legacy15) imageMemory = HostImageMemoryRelease.attach(app, loader);
        ready = true;
        if (background != null && compatible) background.attach();
        execute(() -> {
            HealthPromptBridge.install(this);
            if (background != null && compatible) background.classifyStartup();
            if (notificationRecovery != null && compatible) notificationRecovery.start();
            if (workPause != null && compatible) workPause.start();
            applySettings();
        });
    }

    private synchronized void applySettings() {
        if (closed || !ready || local == null) return;
        applying.set(true);
        try {
            HealthPurificationConfig next = config;
            HealthPurificationPreferences.mirror(next, local);
            if (!compatible) {
                // Public account APIs can safely undo our previous changes even after a host upgrade.
                if (isDaemon) HealthMainProcessRelease.updateAliveAccount(this, false);
                return;
            }
            HealthPurificationConfig previous = applied;
            if (notificationRecovery != null) notificationRecovery.configure();
            if (workPause != null) workPause.configure();
            if (background != null) background.configure();
            if (next.equals(previous)) return;
            if (isDaemon) HealthMainProcessRelease.updateAliveAccount(this, next.releaseMain());
            if (!isAuxiliary && next.disableMonitors() && (previous == null || !previous.disableMonitors())) stopMonitors();
            if (scheduling != null) scheduling.apply(previous, next);
            if (release != null) release.configure();
            applied = next;
            event("SETTINGS_APPLIED switches=" + next.enabledCount());
        } finally { applying.set(false); }
    }

    boolean active(BooleanSupplier enabled) { return compatible && !closed && enabled.getAsBoolean(); }
    boolean busy() { return applying.get() || taskRemoval != null && taskRemoval.busy()
            || remoteWork != null && remoteWork.busy(); }
    boolean workPaused() { return workPause != null && workPause.paused(); }
    boolean confirmedWorkPause() { return workPause != null && workPause.confirmedPaused() && !foregroundActive(); }
    void planPauseChanged() { if (planPause != null) planPause.stateChanged(); }
    void pauseWorkBindings() { if (remoteWork != null) remoteWork.pause(); }
    HealthWorkPauseState pauseWorkAfterTaskRemoval(long event) { return workPause == null ? null : workPause.taskRemoved(event); }
    boolean releaseAllowed(HealthWorkPauseState token) { return active(() -> config.releaseOnTaskRemoved()) && workPause != null && workPause.releaseAllowed(token); }
    boolean foregroundActive() { return background != null && background.foreground(); }
    void foregroundOpened() { if (workPause != null) workPause.open(); }
    void foregroundLeft() { if (workPause != null) workPause.left(); }
    boolean hasOtherForegroundOwner() { return workPause == null || workPause.hasOtherForegroundOwner(); }
    void releaseBackground(long token) { if (taskRemoval != null) taskRemoval.background(token); }
    boolean backgroundAccepts(long token) { return background != null && background.accepts(token); }
    void evaluateBackground() { if (background != null) background.evaluate(); }
    void backgroundWorkFinished() { if (background != null) background.workFinished(); }
    void captureWorkRequest(java.util.concurrent.Future<?> future) { if (scheduling != null) scheduling.capture(future); }
    void requestNotificationRecovery() {
        if (!active(() -> config.releaseMain() || config.releaseOnTaskRemoved())) return;
        if (notificationRecovery != null) notificationRecovery.request();
        else execute(() -> {
            if (context != null && active(() -> config.releaseMain() || config.releaseOnTaskRemoved()))
                attempt("NOTIFICATION_RECOVERY_SIGNAL", () -> context.sendBroadcast(
                        new Intent(HealthNotificationRecovery.ACTION).setPackage(HealthPurificationPolicy.PACKAGE)));
        });
    }
    void resumePurificationWork() { if (scheduling != null) scheduling.resume(); }

    // At attachBaseContext the package is authenticated, before onCreate runs.
    // The 17.x monitor lookup fails before installing hooks on the 15.x declarations.
    private void installLegacy15() {
        installMonitors();
        if (!isMain) return;
        attempt("LEGACY_PRELOAD", () -> {
            String loader = "com.huawei.haf.dynamic.DynamicResourcesLoader";
            var method = method(loader, "c", void.class, Context.class);
            if (!java.lang.reflect.Modifier.isStatic(method.getModifiers())
                    || !java.lang.reflect.Modifier.isPublic(method.getModifiers())) throw new NoSuchMethodException();
            suppress(loader, "c", "legacy.webview.preload", () -> config.trimStartupSdks(), Context.class);
        });
        attempt("LEGACY_AUTO_UPDATE", () -> {
            String service = HealthPurificationSymbols.UPDATE_SERVICE;
            String auto = HealthPurificationSymbols.legacyAuto(type(service));
            intercept(service, auto, boolean.class, "legacy.update.auto", chain ->
                    config.trimStartupSdks() ? false : chain.proceed());
        });
    }

    private void installMonitors() {
        attempt("MONITORS", () -> {
            String name = "health.compact.a.HealthDfxMonitorMgr";
            intercept(name, legacy15 ? HealthPurificationSymbols.legacyMonitor(type(name))
                    : HealthPurificationSymbols.monitor(type(name)), boolean.class, "monitor.allowed", chain ->
                    config.disableMonitors() ? false : chain.proceed());
            intercept(name, "installMonitor", void.class, "monitor.install", chain -> {
                monitorInstance = chain.getThisObject();
                if (config.disableMonitors()) { hit("monitor"); return null; }
                return chain.proceed();
            }, Context.class);
            // Captures late instances as well; the original false-setting path must remain available.
            for (String api : List.of("enableAnrMonitor", "enableCollection", "enableFpsDropTracer", "enableWebViewMonitor")) {
                intercept("com.huawei.agconnect.apms.APMS", api, void.class, "apms." + api, chain -> {
                    apmsInstance = chain.getThisObject();
                    if (!config.disableMonitors()) return chain.proceed();
                    Object[] args = chain.getArgs().toArray();
                    args[0] = false;
                    return chain.proceed(args);
                }, boolean.class);
            }
            intercept("com.huawei.agconnect.apms.APMS", "start", void.class, "apms.start", chain -> {
                apmsInstance = chain.getThisObject();
                if (config.disableMonitors()) { hit("apms"); return null; }
                return chain.proceed();
            }, Context.class);
        });
    }

    private void stopMonitors() {
        attempt("MONITORS_STOP", () -> {
            // Do not instantiate APMS merely to disable it. Its already-created singleton is sufficient.
            Class<?> apms = type("com.huawei.agconnect.apms.APMS");
            Object instance = apmsInstance;
            if (instance == null) instance = field(apms, "apmsInstance").get(null);
            if (instance != null) {
                apms.getMethod("enableAnrMonitor", boolean.class).invoke(instance, false);
                apms.getMethod("enableCollection", boolean.class).invoke(instance, false);
            }
            Object monitor = monitorInstance;
            if (monitor == null) monitor = type("health.compact.a.HealthDfxMonitorMgr").getDeclaredConstructor().newInstance();
            if (monitor != null) method("health.compact.a.HealthDfxMonitorMgr", "uninstallMonitor",
                    void.class, Context.class).invoke(monitor, context);
        });
    }

    private void installTelemetry() {
        attempt("TELEMETRY_ENQUEUE", () -> {
            var symbols = HealthPurificationSymbols.telemetry(this);
            suppress(symbols.owner(), symbols.enqueue(), "telemetry.enqueue",
                    () -> config.disableTelemetry(), Context.class, String.class, String.class, String.class);
        });
        attempt("TELEMETRY_RECEIVER", () -> suppress(
                "com.huawei.hwdevice.mainprocess.receiver.hwdfx.DeviceTriggerDfxReceiver", "onReceive",
                "telemetry.receiver", () -> config.disableTelemetry(), Context.class, Intent.class));
    }

    private void installBindings() {
        attempt("ALIVE_SYNC", () -> {
            var symbols = HealthPurificationSymbols.alive(this);
            suppress(symbols.owner(), symbols.init(), "alive.init", () -> config.releaseMain(), Context.class);
            suppress(symbols.owner(), symbols.immediate(), "alive.immediate", () -> config.releaseMain());
            suppress(symbols.owner(), symbols.periodic(), "alive.periodic", () -> config.releaseMain(), android.accounts.Account.class);
        });
    }

    private void installStartupSdks() {
        // Explicit resource PRELOAD only. The internal loader is also needed by H5 resource repair.
        attempt("WEBVIEW_PRELOAD", () -> suppress("com.huawei.haf.dynamic.DynamicResourcesLoader", "a",
                "webview.resources_preload", () -> config.trimStartupSdks(), Context.class));
        // acquire() already constructs on demand when init() was skipped. Never use capacity zero.
        attempt("WEBVIEW_POOL", () -> suppress("com.huawei.health.h5pro.webkit.WebViewPool", "init",
                "webview.pool_preload", () -> config.trimStartupSdks(), Context.class, int.class));
        for (String name : List.of("com.pushwoosh.PushwooshInitProvider", "com.pushwoosh.firebase.FirebaseInitProvider",
                "com.google.firebase.provider.FirebaseInitProvider")) {
            attempt("SDK_PROVIDER", () -> intercept(name, "onCreate", boolean.class, "sdk." + name, chain -> {
                if (!config.trimStartupSdks()) return chain.proceed();
                hit("sdk_provider");
                // These providers expose no data; Firebase's own onCreate returns false.
                return !name.startsWith("com.google.");
            }));
        }
        attempt("AUTO_UPDATE", () -> {
            var symbols = HealthPurificationSymbols.update(this);
            intercept(symbols.owner(), symbols.check(), boolean.class, "sdk.auto_update", chain ->
                    config.trimStartupSdks() ? false : chain.proceed());
            intercept(HealthPurificationSymbols.UPDATE_SERVICE, symbols.auto(), boolean.class,
                    "sdk.auto_update_service", chain -> config.trimStartupSdks() ? false : chain.proceed());
        });
        String ads = "com.huawei.openalliance.ad.inter.HiAd";
        attempt("ADS_INIT", () -> suppress(ads, "initOptions", "ads.options", () -> config.trimStartupSdks(), Context.class));
        attempt("ADS_PREFETCH", () -> suppress(ads, "placementAdPreCfgReq", "ads.prefetch", () -> config.trimStartupSdks()));
        attempt("ADS_WEBVIEW", () -> intercept(ads, "setIsPreloadWebView", void.class, "ads.webview", chain -> {
            if (!config.trimStartupSdks()) return chain.proceed();
            Object[] args = chain.getArgs().toArray();
            args[0] = false;
            return chain.proceed(args);
        }, boolean.class));
    }

    void suppress(String owner, String name, String id, BooleanSupplier condition, Class<?>... args) throws ReflectiveOperationException {
        intercept(owner, name, void.class, id, chain -> {
            if (condition.getAsBoolean()) { hit(id); return null; }
            return chain.proceed();
        }, args);
    }

    void intercept(String owner, String name, Class<?> returns, String id,
                   XposedInterface.Hooker hooker, Class<?>... args) throws ReflectiveOperationException {
        add(method(owner, name, returns, args), id, hooker, true);
    }

    synchronized void add(Executable method, String id, XposedInterface.Hooker hooker, boolean gate) {
        if (closed) return;
        var builder = module.hook(method);
        if (module.getApiVersion() >= XposedInterface.API_102) builder.setId("health.purification." + id);
        handles.add(builder.intercept(chain -> closed || gate && !compatible ? chain.proceed() : hooker.intercept(chain)));
        event("HOOK_READY id=" + id);
    }

    Class<?> type(String name) throws ClassNotFoundException {
        Class<?> type = Class.forName(name, false, loader);
        if (type.getClassLoader() != loader) throw new ClassNotFoundException("Defining loader mismatch");
        return type;
    }

    Method method(String owner, String name, Class<?> returns, Class<?>... args) throws ReflectiveOperationException {
        Method method = type(owner).getDeclaredMethod(name, args);
        if (java.lang.reflect.Modifier.isAbstract(method.getModifiers()) || method.getReturnType() != returns) throw new NoSuchMethodException("Return type mismatch");
        method.setAccessible(true);
        return method;
    }

    static Field field(Class<?> type, String name) throws NoSuchFieldException {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    interface CheckedAction { void run() throws ReflectiveOperationException; }
    boolean attempt(String operation, CheckedAction action) {
        if (closed) return false;
        try { action.run(); return true; }
        catch (ReflectiveOperationException | RuntimeException | LinkageError error) { failure(operation, error); return false; }
    }

    void execute(Runnable task) {
        if (closed) return;
        try { worker.execute(() -> { if (!closed) task.run(); }); }
        catch (RuntimeException error) { if (!closed) failure("QUEUE", error); }
    }

    private final Set<String> loggedHits = java.util.concurrent.ConcurrentHashMap.newKeySet();
    void hit(String feature) { if (loggedHits.add(feature)) event("HIT feature=" + feature); }
    void event(String code) { ProbeLog.info("HEALTH_PURIFY_" + code + " process=" + (isMain ? "main" : isDaemon ? "daemon" : isWidget ? "widget" : isAuxiliary ? "auxiliary" : "phone")); }
    void failure(String operation, Throwable error) {
        // Host exceptions may embed notification contents, account names or credentials: never print their messages.
        event("FAILED operation=" + operation + " type=" + error.getClass().getSimpleName());
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        if (remote != null) try { remote.unregisterOnSharedPreferenceChangeListener(listener); } catch (RuntimeException ignored) {}
        if (imageMemory != null) imageMemory.close();
        if (release != null) release.close();
        if (plans != null) plans.close();
        if (planPause != null) planPause.close();
        if (background != null) background.close();
        if (taskRemoval != null) taskRemoval.close();
        if (scheduling != null) scheduling.close();
        if (notificationRecovery != null) notificationRecovery.close();
        if (workPause != null) workPause.close();
        if (remoteWork != null) remoteWork.close();
        for (var handle : handles) try { handle.unhook(); } catch (RuntimeException ignored) {}
        handles.clear();
        main.removeCallbacksAndMessages(this);
        worker.shutdownNow();
        monitorInstance = null;
        apmsInstance = null;
        application = null;
        context = null;
    }
}
