package io.github.watchlink.xposed;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ComponentCallbacks2;
import android.content.PeriodicSync;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Main uses guarded native memory cleanup; the exact unused widget process can exit itself. */
final class HealthMainProcessRelease implements AutoCloseable {
    private static final String BASE = "com.huawei.haf.application.BaseApplication";
    private static final String ALIVE_TYPE = "com.huawei.health.alive.account";
    private static final String ALIVE_AUTHORITY = "com.huawei.health.aliveProvider";
    private final HealthPurificationBridge host;
    private ScheduledFuture<?> timer;
    private ScheduledFuture<?> requested;
    private final java.util.concurrent.atomic.AtomicLong widgetGeneration = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicInteger widgetRetries = new java.util.concurrent.atomic.AtomicInteger();
    private volatile int widgetReceivers;
    private boolean widgetLifecycleReady;
    private boolean widgetComponentsVerified;
    private Application registered;
    private HostImageMemoryRelease imageMemory;
    private boolean imageMemoryResolved;
    private final Application.ActivityLifecycleCallbacks lifecycle = new Application.ActivityLifecycleCallbacks() {
        @Override public void onActivityCreated(Activity a, Bundle b) { }
        @Override public void onActivityStarted(Activity a) { }
        @Override public void onActivityResumed(Activity a) { }
        @Override public void onActivityPaused(Activity a) { }
        @Override public void onActivityStopped(Activity a) { requestCheck(HealthPurificationPolicy.IDLE_MILLIS + 1_000L); }
        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) { }
        @Override public void onActivityDestroyed(Activity a) { requestCheck(61_000L); }
    };

    HealthMainProcessRelease(HealthPurificationBridge host) { this.host = host; }

    synchronized void configure() {
        if (timer != null) timer.cancel(false);
        timer = null;
        host.main.removeCallbacksAndMessages(this);
        if (requested != null) requested.cancel(false);
        requested = null;
        if (host.isWidget) widgetComponentsVerified = verifyWidgetComponents();
        if (!enabled() || host.closed) return;
        if (host.isMain && registered == null && host.application != null) {
            registered = host.application;
            registered.registerActivityLifecycleCallbacks(lifecycle);
        }
        if (host.isWidget) widgetRetries.set(0);
        timer = host.worker.scheduleWithFixedDelay(this::check, host.isWidget ? 0 : HealthPurificationPolicy.IDLE_MILLIS,
                HealthPurificationPolicy.IDLE_MILLIS, TimeUnit.MILLISECONDS);
    }

    private boolean enabled() {
        return host.isMain && host.config.releaseMain()
                || host.isWidget && widgetLifecycleReady && widgetComponentsVerified && host.config.throttlePeriodic();
    }

    private boolean verifyWidgetComponents() {
        try {
            var info = host.context.getPackageManager().getPackageInfo(HealthPurificationPolicy.PACKAGE,
                    PackageManager.GET_ACTIVITIES | PackageManager.GET_SERVICES
                            | PackageManager.GET_PROVIDERS | PackageManager.GET_RECEIVERS);
            // This auxiliary process must contain only the proven receiver. In particular, its
            // native ActivityStatusMonitor.a() always returns null; null does NOT prove no activity.
            for (ComponentInfo[] components : new ComponentInfo[][]{info.activities, info.services, info.providers})
                if (components != null) for (ComponentInfo component : components)
                    if (host.process.equals(component.processName)) return false;
            boolean found = false;
            if (info.receivers != null) for (var receiver : info.receivers) {
                if (!host.process.equals(receiver.processName)) continue;
                if (!HealthPurificationPolicy.XIAOMI_WIDGET.equals(receiver.name)) return false;
                found = true;
            }
            return found;
        } catch (PackageManager.NameNotFoundException | RuntimeException error) {
            host.failure("WIDGET_COMPONENTS", error);
            return false;
        }
    }

    synchronized void requestCheck(long delayMillis) {
        if (host.closed || !enabled()) return;
        // The periodic fallback remains, even if a later lifecycle signal replaces this request.
        if (requested != null) requested.cancel(false);
        try { requested = host.worker.schedule(this::check, delayMillis, TimeUnit.MILLISECONDS); }
        catch (java.util.concurrent.RejectedExecutionException ignored) { }
    }

    void installWidgetReceiver() {
        widgetLifecycleReady = host.attempt("WIDGET_LIFECYCLE", () -> host.intercept(HealthPurificationPolicy.XIAOMI_WIDGET,
                "onReceive", void.class, "widget.lifecycle", chain -> {
                    widgetReceivers++;
                    widgetGeneration.incrementAndGet();
                    try { return chain.proceed(); }
                    finally {
                        widgetReceivers--;
                        widgetGeneration.incrementAndGet();
                        widgetRetries.set(0);
                        // Leave the receiver/framework stack before querying and deciding to exit.
                        host.main.postAtTime(() -> requestCheck(0), this, SystemClock.uptimeMillis());
                    }
                }, android.content.Context.class, android.content.Intent.class));
    }

    @SuppressWarnings("deprecation")
    private void check() {
        if (!host.active(this::enabled) || host.application == null) return;
        long snapshot = SystemClock.uptimeMillis();
        long widgetUse = widgetGeneration.get();
        if (host.isWidget && !unusedWidgetProcess()) return;
        boolean busy = true;
        try {
            ActivityManager manager = host.context.getSystemService(ActivityManager.class);
            List<ActivityManager.RunningServiceInfo> services = manager == null ? null : manager.getRunningServices(128);
            if (services != null) {
                busy = false;
                for (var service : services) {
                    if (service.pid != Process.myPid()) continue;
                    if (service.started || service.foreground || service.clientCount > 0) {
                        busy = true;
                        break;
                    }
                }
                // A truncated list cannot prove that this process has no active services.
                if (services.size() >= 128) busy = true;
            }
        } catch (RuntimeException error) { host.failure("IDLE_SERVICES", error); }
        boolean servicesBusy = busy;
        host.main.postAtTime(() -> trimIfIdle(servicesBusy, snapshot, widgetUse), this, SystemClock.uptimeMillis());
    }

    private boolean unusedWidgetProcess() {
        if (widgetReceivers != 0) return false;
        try {
            int[] ids = AppWidgetManager.getInstance(host.context).getAppWidgetIds(
                    new ComponentName(HealthPurificationPolicy.PACKAGE, HealthPurificationPolicy.XIAOMI_WIDGET));
            return ids != null && ids.length == 0;
        } catch (RuntimeException error) { host.failure("WIDGET_IDLE_QUERY", error); return false; }
    }

    private void retryWidgetCheck() {
        // No minimum idle duration: retry only while AMS is still completing the broadcast or
        // the snapshot has changed. Bound the burst; installed widgets never enter this path.
        if (host.isWidget && widgetRetries.getAndIncrement() < 40) requestCheck(250L);
    }

    @SuppressWarnings("deprecation")
    private void trimIfIdle(boolean servicesBusy, long snapshot, long widgetUse) {
        if (!host.active(this::enabled) || host.application == null) return;
        if (servicesBusy) { host.hit("idle_deferred_service"); return; }
        // A frozen or congested main looper may deliver an obsolete service/widget snapshot.
        if (SystemClock.uptimeMillis() - snapshot > 2_000L) { retryWidgetCheck(); return; }
        host.attempt("IDLE_TRIM", () -> {
            if (host.isWidget) {
                ActivityManager.RunningAppProcessInfo state = new ActivityManager.RunningAppProcessInfo();
                ActivityManager.getMyMemoryState(state);
                if (!HealthPurificationPolicy.mayReleaseWidget(host.config.throttlePeriodic(),
                        host.process, widgetReceivers, widgetGeneration.get() == widgetUse,
                        0, // No activity component can run here; checked above.
                        state.importance >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED,
                        servicesBusy)) {
                    retryWidgetCheck();
                    return;
                }
                // HealthApplication.onTrimMemory only exits its main process. This exact auxiliary
                // process has no widgets, activities, active receivers or services. Never kill by UID/package.
                host.event("WIDGET_IDLE_EXIT");
                Process.killProcess(Process.myPid());
                return;
            }
            var symbols = host.legacy15 ? HealthPurificationSymbols.legacyMain(host.type(BASE))
                    : HealthPurificationSymbols.main(host.type(BASE));
            boolean backgroundLongEnough = (Boolean) host.method(BASE, symbols.idle(), boolean.class, long.class)
                    .invoke(null, HealthPurificationPolicy.IDLE_MILLIS);
            Object raw = host.method(BASE, symbols.activities(), Activity[].class).invoke(null);
            if (!(raw instanceof Activity[] activities)) return;
            boolean recording = false;
            for (Activity activity : activities) {
                if (activity != null && !activity.isDestroyed()
                        && HealthPurificationPolicy.TRACK_ACTIVITY.equals(activity.getClass().getName())) recording = true;
            }
            if (!HealthPurificationPolicy.mayTrim(host.config.releaseMain(), host.isMain, !backgroundLongEnough,
                    recording, servicesBusy, HealthPurificationPolicy.IDLE_MILLIS)) return;
            ActivityManager.RunningAppProcessInfo state = new ActivityManager.RunningAppProcessInfo();
            ActivityManager.getMyMemoryState(state);
            if (state.importance < ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED) return;
            boolean hasActivityOrRecentlyClosed = (Boolean) host.method(BASE, symbols.recentlyUsed(), boolean.class, long.class)
                    .invoke(null, 60_000L);
            // Level 60 follows the native ten-minute activity cleanup. Level 80 is permitted only
            // after its native no-activity/recent-use guard passes and AMS already considers us cached.
            int level = hasActivityOrRecentlyClosed ? ComponentCallbacks2.TRIM_MEMORY_MODERATE
                    : ComponentCallbacks2.TRIM_MEMORY_COMPLETE;
            if (host.legacy15 && level == ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
                if (!imageMemoryResolved) {
                    imageMemory = HostImageMemoryRelease.resolve(host.application, host.loader, null);
                    imageMemoryResolved = true;
                }
                if (imageMemory != null) imageMemory.clearCaches();
            }
            host.event("IDLE_TRIM_REQUESTED level=" + level);
            host.application.onTrimMemory(level);
        });
    }

    /** Daemon only. Snapshot exactly the dedicated alive authority; never touch master/account sync. */
    static void updateAliveAccount(HealthPurificationBridge host, boolean disable) {
        if (host.closed || host.local == null || !disable && !host.local.getBoolean("alive_backup", false)) return;
        try {
            Account[] accounts = AccountManager.get(host.context).getAccountsByType(ALIVE_TYPE);
            if (accounts.length != 1) return; // No creation and no guessing which account to change.
            Account account = accounts[0];
            boolean saved = host.local.getBoolean("alive_backup", false);
            if (disable) {
                if (!saved) {
                    List<Long> periods = new ArrayList<>();
                    for (PeriodicSync sync : ContentResolver.getPeriodicSyncs(account, ALIVE_AUTHORITY))
                        if (sync.extras.isEmpty()) periods.add(sync.period);
                    String periodsText = periods.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
                    boolean automatic = ContentResolver.getSyncAutomatically(account, ALIVE_AUTHORITY);
                    if (!host.local.edit().putString("alive_account", account.name)
                            .putBoolean("alive_automatic", automatic).putString("alive_periods", periodsText)
                            .putBoolean("alive_backup", true).commit()) {
                        host.event("FAILED operation=ALIVE_BACKUP");
                        return;
                    }
                } else if (!account.name.equals(host.local.getString("alive_account", null))) return;
                ContentResolver.setSyncAutomatically(account, ALIVE_AUTHORITY, false);
                ContentResolver.cancelSync(account, ALIVE_AUTHORITY);
                ContentResolver.removePeriodicSync(account, ALIVE_AUTHORITY, Bundle.EMPTY);
                host.event("ALIVE_SYNC_DISABLED");
            } else if (saved && account.name.equals(host.local.getString("alive_account", null))) {
                String periods = host.local.getString("alive_periods", "");
                if (periods != null && !periods.isEmpty()) {
                    for (String period : periods.split(",")) {
                        long seconds = Long.parseLong(period);
                        if (seconds > 0) ContentResolver.addPeriodicSync(account, ALIVE_AUTHORITY, Bundle.EMPTY, seconds);
                    }
                }
                ContentResolver.setSyncAutomatically(account, ALIVE_AUTHORITY,
                        host.local.getBoolean("alive_automatic", false));
                host.local.edit().remove("alive_account").remove("alive_automatic")
                        .remove("alive_periods").remove("alive_backup").apply();
                host.event("ALIVE_SYNC_RESTORED");
            }
        } catch (RuntimeException error) { host.failure("ALIVE_SYNC", error); }
    }

    @Override public synchronized void close() {
        if (timer != null) timer.cancel(false);
        if (requested != null) requested.cancel(false);
        requested = null;
        timer = null;
        if (registered != null) registered.unregisterActivityLifecycleCallbacks(lifecycle);
        registered = null;
        host.main.removeCallbacksAndMessages(this);
    }
}
