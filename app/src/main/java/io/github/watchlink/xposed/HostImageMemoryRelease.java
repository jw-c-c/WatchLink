package io.github.watchlink.xposed;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.os.Bundle;
import android.content.SharedPreferences;
import io.github.watchlink.setup.HealthPurificationConfig;
import android.os.Handler;
import android.os.Looper;
import io.github.watchlink.alarm.probe.ProbeLog;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/** Releases only the host's already initialized Glide memory caches after leaving the UI. */
final class HostImageMemoryRelease implements Application.ActivityLifecycleCallbacks, AutoCloseable {
    private static final long IDLE_MILLIS = 60_000;
    private final Application app;
    private final SharedPreferences settings;
    private final Field instance;
    private final Method clearMemory;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<Activity> visible = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Runnable release = this::releaseIfIdle;
    private volatile boolean closed;

    private HostImageMemoryRelease(Application app, Field instance, Method clearMemory, SharedPreferences settings) {
        this.app = app;
        this.settings = settings;
        this.instance = instance;
        this.clearMemory = clearMemory;
    }

    static HostImageMemoryRelease resolve(Application app, ClassLoader loader, SharedPreferences settings) {
        String pkg = app.getPackageName();
        if (!pkg.equals(Application.getProcessName())) return null;
        try {
            var info = app.getPackageManager().getPackageInfo(pkg, 0);
            boolean verified = switch (pkg) {
                case "com.huawei.health" -> "15.1.4.340".equals(info.versionName)
                        && info.getLongVersionCode() == 1500104340L;
                case "com.heytap.health" -> "6.11.11_ef2b993_261127".equals(info.versionName)
                        && info.getLongVersionCode() == 6111100L;
                default -> false;
            };
            if (!verified) return null;
            Class<?> glide = Class.forName("com.bumptech.glide.Glide", false, loader);
            Field field = glide.getDeclaredField("glide");
            Method clear = glide.getMethod("clearMemory");
            if (field.getType() != glide || !Modifier.isStatic(field.getModifiers())
                    || !Modifier.isVolatile(field.getModifiers()) || clear.getDeclaringClass() != glide
                    || Modifier.isStatic(clear.getModifiers()) || clear.getReturnType() != void.class)
                throw new NoSuchMethodException("Glide memory contract");
            field.setAccessible(true);
            return new HostImageMemoryRelease(app, field, clear, settings);
        } catch (Exception | LinkageError error) {
            ProbeLog.info("HOST_IMAGE_MEMORY_UNAVAILABLE type=" + error.getClass().getSimpleName());
            return null;
        }
    }

    static HostImageMemoryRelease attachOHealth(Application app, ClassLoader loader, SharedPreferences settings) {
        if (settings == null || !"com.heytap.health".equals(app.getPackageName())) return null;
        var release = resolve(app, loader, settings);
        if (release != null) app.registerActivityLifecycleCallbacks(release);
        return release;
    }

    private boolean enabled() {
        try {
            return settings != null && settings.getBoolean(HealthPurificationConfig.OHEALTH_RELEASE_IMAGES, false);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private void releaseIfIdle() {
        if (closed || !enabled() || !visible.isEmpty()) return;
        var state = new ActivityManager.RunningAppProcessInfo();
        ActivityManager.getMyMemoryState(state);
        if (state.importance < ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE) return;
        clearCaches();
    }

    // Huawei calls this only after the existing idle eligibility checks, on the main thread.
    void clearCaches() {
        try {
            // Read the singleton directly. Calling Glide.get(context) can initialize it.
            Object glide = instance.get(null);
            if (glide == null) return;
            clearMemory.invoke(glide);
            ProbeLog.info("HOST_IMAGE_MEMORY_RELEASED package=" + app.getPackageName());
        } catch (Exception | LinkageError error) {
            ProbeLog.info("HOST_IMAGE_MEMORY_RELEASE_FAILED type=" + error.getClass().getSimpleName());
        }
    }

    @Override public void onActivityStarted(Activity activity) {
        if (closed) return;
        visible.add(activity);
        main.removeCallbacks(release);
    }
    @Override public void onActivityResumed(Activity activity) { onActivityStarted(activity); }
    @Override public void onActivityStopped(Activity activity) {
        visible.remove(activity);
        if (closed || !enabled() || !visible.isEmpty()) return;
        main.removeCallbacks(release);
        main.postDelayed(release, IDLE_MILLIS);
    }
    @Override public void onActivityDestroyed(Activity activity) { visible.remove(activity); }
    @Override public void onActivityCreated(Activity activity, Bundle saved) {}
    @Override public void onActivityPaused(Activity activity) {}
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle out) {}

    @Override public void close() {
        closed = true;
        app.unregisterActivityLifecycleCallbacks(this);
        main.removeCallbacks(release);
        main.post(visible::clear);
    }
}
