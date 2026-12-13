package io.github.watchlink.xposed;

import android.accounts.Account;
import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import io.github.watchlink.compat.HostContract;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Health 17.0.10.330 and 17.0.11.300, respectively. Several old names still resolve with
 * opposite effects, so select each family as a unit before installing any of its hooks.
 * Only inspect declarations on the host's defining loader during early application startup.
 */
record HealthPurificationSymbols(Main main, String monitor, Telemetry telemetry, Alive alive,
                                 Update update, Plan plan, Schedule schedule, Sensor sensor) {
    record Main(String idle, String activities, String recentlyUsed) {}
    record Telemetry(String owner, String enqueue) {}
    record Alive(String owner, String init, String immediate, String periodic) {}
    record Update(String owner, String check, String auto, String manual, String battery) {}
    record Plan(String source, String queue, String work, String query, String starts,
                String runPlan, String runCallback, String intCallback) {}
    record Schedule(String step, String cloud, String preAlarm, String menstrual, String drink, String xiaomi) {}
    record Sensor(String handler, String running, String start, String stop, String userStop) {}

    static final HealthPurificationSymbols HEALTH_17010330 = new HealthPurificationSymbols(
            new Main("a", "b", "d"), "b", new Telemetry("nfh", "d"), new Alive("ixv", "a", "c", "c"),
            new Update("owa", "d", "b", "c", "d"),
            new Plan("htt", "f", "e", "d", "c", "rov", "$5", "$4"),
            new Schedule("a", "d", "a", "e", "c", "a"),
            new Sensor("bq", "ak", "at", "au", "p"));
    static final HealthPurificationSymbols HEALTH_17011300 = new HealthPurificationSymbols(
            new Main("b", "d", "a"), "d", new Telemetry("nfk", "e"), new Alive("ixw", "e", "a", "e"),
            new Update("owi", "b", "a", "e", "b"),
            new Plan("htw", "g", "a", "e", "a", "rpe", "$1", "$3"),
            new Schedule("d", "b", "d", "b", "d", "b"),
            new Sensor("bp", "aj", "av", "at", "q"));

    static final String UPDATE_SERVICE = "com.huawei.hwversionmgr.utils.service.UpdateService";
    static final String ALARM = "com.huawei.health.manager.util.UploadStaticAlarmUtil";
    static final String MENSTRUAL = "com.huawei.health.ui.notification.utils.MenstrualWidgetWorkManager";
    static final String DIET = "com.huawei.health.ui.notification.utils.DietRecordWidgetWorkManager";
    static final String DRINK = "com.huawei.health.util.DrinkWaterWidgetWorkManager";
    static final String XIAOMI = "com.huawei.health.ui.notification.utils.XiaomiWidgetWorkManager";

    // 15.1.4.340 HealthApplication.onTrimMemory tests e(60000) before exit and a(600000) before cleanup.
    static Main legacyMain(Class<?> base) throws ReflectiveOperationException {
        Main result = new Main("a", "vC_", "e");
        requireStatic(base, result.activities, Activity[].class);
        requireStatic(base, result.idle, boolean.class, long.class);
        requireStatic(base, result.recentlyUsed, boolean.class, long.class);
        return result;
    }

    static String legacyMonitor(Class<?> type) throws ReflectiveOperationException {
        for (String name : java.util.List.of("a", "b", "e")) {
            var method = HostContract.declaredInstance(type, name, name.equals("a") ? boolean.class : void.class);
            if (!Modifier.isPrivate(method.getModifiers())) throw new NoSuchMethodException(name);
        }
        HostContract.declaredInstance(type, "installMonitor", void.class, Context.class);
        HostContract.declaredInstance(type, "uninstallMonitor", void.class, Context.class);
        return "a";
    }

    static String legacyAuto(Class<?> type) throws ReflectiveOperationException {
        for (String name : java.util.List.of("a", "b", "c")) {
            if (!Modifier.isPrivate(HostContract.declaredInstance(type, name, boolean.class).getModifiers()))
                throw new NoSuchMethodException(name);
        }
        return "b";
    }

    static Main main(Class<?> base) throws ReflectiveOperationException {
        return unique(HEALTH_17010330.main, HEALTH_17011300.main, s -> {
            requireStatic(base, s.activities, Activity[].class);
            requireStatic(base, s.idle, boolean.class, long.class);
            requireStatic(base, s.recentlyUsed, boolean.class, long.class);
        });
    }

    static String monitor(Class<?> type) throws ReflectiveOperationException {
        return unique(HEALTH_17010330.monitor, HEALTH_17011300.monitor,
                name -> HostContract.declaredInstance(type, name, boolean.class));
    }

    static Telemetry telemetry(HealthPurificationBridge host) throws ReflectiveOperationException {
        return unique(HEALTH_17010330.telemetry, HEALTH_17011300.telemetry, s ->
                requireStatic(host.type(s.owner), s.enqueue, void.class,
                        Context.class, String.class, String.class, String.class));
    }

    static Alive alive(HealthPurificationBridge host) throws ReflectiveOperationException {
        return unique(HEALTH_17010330.alive, HEALTH_17011300.alive, s -> {
            var type = host.type(s.owner);
            requireStatic(type, s.init, void.class, Context.class);
            requireStatic(type, s.immediate, void.class);
            requireStatic(type, s.periodic, void.class, Account.class);
        });
    }

    static Update update(HealthPurificationBridge host) throws ReflectiveOperationException {
        var service = host.type(UPDATE_SERVICE);
        return unique(HEALTH_17010330.update, HEALTH_17011300.update, s -> {
            requireStatic(host.type(s.owner), s.check, boolean.class);
            // The former auto-update method now checks battery level. Keep the manual path intact.
            HostContract.declaredInstance(service, s.auto, boolean.class);
            HostContract.declaredInstance(service, s.manual, boolean.class);
            HostContract.declaredInstance(service, s.battery, boolean.class);
        });
    }

    static Plan plan(HealthPurificationBridge host) throws ReflectiveOperationException {
        var service = host.type(HealthPlanIdleRelease.SERVICE);
        var plan = host.type("com.huawei.basefitnessadvice.model.intplan.IntPlan");
        return unique(HEALTH_17010330.plan, HEALTH_17011300.plan, s -> {
            requireField(service, s.starts, AtomicInteger.class);
            requireField(service, "d", Handler.class);
            HostContract.declaredInstance(service, s.queue, void.class);
            HostContract.declaredInstance(service, s.query, plan);
            if (!HostContract.declaredInstance(service, s.work, void.class).isSynthetic())
                throw new NoSuchMethodException("PlanSendService worker");
        });
    }

    static Schedule schedule(HealthPurificationBridge host) throws ReflectiveOperationException {
        return unique(HEALTH_17010330.schedule, HEALTH_17011300.schedule, s -> {
            requireStatic(host.type(HealthPurificationPolicy.STEP_MANAGER), s.step, void.class);
            requireStatic(host.type(HealthPurificationPolicy.CLOUD_MANAGER), s.cloud, void.class);
            requireStatic(host.type(ALARM), s.preAlarm, void.class, Context.class, long.class);
            requireStatic(host.type(XIAOMI), s.xiaomi, void.class, boolean.class);
            requireStatic(host.type(DRINK), s.drink, void.class);
            requireStatic(host.type(MENSTRUAL), s.menstrual, void.class);
            requireStatic(host.type(DIET), "b", void.class);
        });
    }

    static Sensor sensor(Class<?> type) throws ReflectiveOperationException {
        // at() changed from start to stop. A method-only fallback would suppress native stops.
        var instance = type.getDeclaredField("a");
        if (!Modifier.isStatic(instance.getModifiers()) || instance.getType() != type)
            throw new NoSuchFieldException("LogicalStepCounter singleton");
        return unique(HEALTH_17010330.sensor, HEALTH_17011300.sensor, s -> {
            requireField(type, s.handler, Handler.class);
            requireField(type, s.running, boolean.class);
            if (!Modifier.isPrivate(HostContract.declaredInstance(type, s.start, void.class).getModifiers())
                    || !Modifier.isPrivate(HostContract.declaredInstance(type, s.stop, void.class).getModifiers())
                    || !Modifier.isPublic(HostContract.declaredInstance(type, s.userStop, void.class).getModifiers()))
                throw new NoSuchMethodException("LogicalStepCounter lifecycle");
        });
    }

    private static void requireStatic(Class<?> type, String name, Class<?> returns, Class<?>... args)
            throws NoSuchMethodException {
        var method = type.getDeclaredMethod(name, args);
        if (!Modifier.isStatic(method.getModifiers()) || method.getReturnType() != returns)
            throw new NoSuchMethodException(name);
    }

    private static void requireField(Class<?> type, String name, Class<?> expected) throws NoSuchFieldException {
        var field = type.getDeclaredField(name);
        if (Modifier.isStatic(field.getModifiers()) || field.getType() != expected) throw new NoSuchFieldException(name);
    }

    private interface Check<T> { void verify(T candidate) throws ReflectiveOperationException; }

    private static <T> T unique(T first, T second, Check<T> check) throws NoSuchMethodException {
        T result = null;
        for (T candidate : java.util.List.of(first, second)) {
            try { check.verify(candidate); }
            catch (ReflectiveOperationException ignored) { continue; }
            if (result != null) throw new NoSuchMethodException("Ambiguous Health contract");
            result = candidate;
        }
        if (result == null) throw new NoSuchMethodException("Unsupported Health contract");
        return result;
    }

}
