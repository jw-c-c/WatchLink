package io.github.watchlink.xposed;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import androidx.annotation.RequiresApi;
import io.github.libxposed.api.XposedInterface;
import io.github.watchlink.alarm.probe.ProbeLog;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Clock 17.6.100 anchors; no DEX/DB work or native control in early callbacks. */
@RequiresApi(34)
final class ClockEarlyCapture {
    private final ClockRingInbox<Service, Object> inbox = new ClockRingInbox<>();
    private final List<XposedInterface.HookHandle> handles = new ArrayList<>();
    private volatile Service currentService;
    private volatile boolean attached;
    private Method startMethod;

    static ClockEarlyCapture install(XposedInterface module, ClassLoader loader) {
        ClockEarlyCapture capture = new ClockEarlyCapture();
        try {
            Class<?> klaxon;
            try {
                klaxon = Class.forName(ClockSymbolResolver.KLAXON, false, loader);
            } catch (ClassNotFoundException renamed) {
                klaxon = Class.forName(ClockSymbolResolver.LEGACY_KLAXON, false, loader);
            }
            Class<?> service = Class.forName(ClockSymbolResolver.SERVICE, false, loader);
            if (klaxon.getClassLoader() != loader || service.getClassLoader() != loader
                    || !Service.class.isAssignableFrom(service)) throw new ClassNotFoundException("Clock defining loader");
            Method start = findStart(klaxon);
            if (start == null || start.getParameterTypes()[1].getClassLoader() != loader)
                throw new NoSuchMethodException("Clock start shape");
            Method command = service.getDeclaredMethod("onStartCommand", Intent.class, int.class, int.class);
            Method destroy = service.getDeclaredMethod("onDestroy");
            if (!publicInstance(command, int.class) || !publicInstance(destroy, void.class))
                throw new NoSuchMethodException("Clock service shape");
            capture.startMethod = start;
            capture.handles.add(hook(module, command, "clock.early.command").intercept(chain -> {
                Service host = (Service) chain.getThisObject();
                capture.currentService = host;
                Intent intent = (Intent) chain.getArg(0);
                // Fail closed for an early STOP, before the full accepted-action observer is ready.
                if (!capture.attached && intent != null && "STOP_ALARM".equals(intent.getAction())) capture.inbox.invalidate(host);
                return chain.proceed();
            }));
            capture.handles.add(hook(module, destroy, "clock.early.destroy").intercept(chain -> {
                Service host = (Service) chain.getThisObject();
                capture.inbox.invalidate(host);
                if (capture.currentService == host) capture.currentService = null;
                return chain.proceed();
            }));
            capture.handles.add(hook(module, start, "clock.early.start").intercept(chain -> {
                Service host = chain.getArg(0) instanceof Service s ? s : capture.currentService;
                var entry = capture.inbox.begin(host, chain.getArg(1), System.currentTimeMillis(), SystemClock.elapsedRealtime());
                boolean succeeded = false;
                try {
                    Object result = chain.proceed();
                    succeeded = true;
                    return result;
                } finally {
                    if (succeeded) {
                        try { capture.inbox.complete(entry); }
                        catch (RuntimeException | LinkageError failure) { ProbeLog.failure("CLOCK_EARLY_CAPTURE_FAILED", failure); }
                    } else capture.inbox.cancel(entry);
                }
            }));
            ProbeLog.info("CLOCK_EARLY_CAPTURE_READY");
            return capture;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            capture.close();
            ProbeLog.failure("CLOCK_EARLY_CAPTURE_UNAVAILABLE", failure);
            return null;
        }
    }

    private static XposedInterface.HookBuilder hook(XposedInterface module, Method method, String id) {
        var builder = module.hook(method);
        if (module.getApiVersion() >= XposedInterface.API_102) builder.setId(id);
        return builder;
    }

    static Method findStart(Class<?> klaxon) {
        Method match = null;
        for (Method method : klaxon.getDeclaredMethods()) {
            Class<?>[] args = method.getParameterTypes();
            boolean legacy = ClockSymbolResolver.LEGACY_KLAXON.equals(klaxon.getName());
            if (!(legacy ? "v" : "start").equals(method.getName()) || method.getReturnType() != void.class
                    || !Modifier.isPublic(method.getModifiers()) || !Modifier.isStatic(method.getModifiers())
                    || method.isSynthetic() || args.length != 3 || args[0] != Context.class
                    || args[1].isPrimitive() || args[1].isArray() || args[2] != Boolean.class) continue;
            if (legacy && !ClockSymbolResolver.LEGACY_OCCURRENCE.equals(args[1].getName())) continue;
            if (match != null) return null;
            match = method;
        }
        return match;
    }

    private static boolean publicInstance(Method method, Class<?> returns) {
        return Modifier.isPublic(method.getModifiers()) && !Modifier.isStatic(method.getModifiers())
                && method.getReturnType() == returns;
    }

    boolean matches(Method verified) { return verified.equals(startMethod); }
    void attach(Consumer<ClockRingInbox.Entry<Service, Object>> listener) {
        inbox.attach(listener, System.currentTimeMillis(), SystemClock.elapsedRealtime());
        attached = true;
    }
    boolean isCurrent(ClockRingInbox.Entry<Service, Object> entry) { return inbox.isCurrent(entry); }
    boolean busy() { return inbox.busy(System.currentTimeMillis(), SystemClock.elapsedRealtime()); }
    void close() {
        inbox.close();
        currentService = null;
        for (XposedInterface.HookHandle handle : handles) {
            try { handle.unhook(); } catch (RuntimeException ignored) {}
        }
        handles.clear();
    }
}
