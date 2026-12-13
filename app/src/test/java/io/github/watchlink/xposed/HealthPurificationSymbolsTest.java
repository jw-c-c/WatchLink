package io.github.watchlink.xposed;

import android.app.Activity;
import android.os.Handler;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import java.io.BufferedInputStream;
import java.io.File;
import java.util.zip.ZipFile;
import org.junit.Test;
import static io.github.watchlink.xposed.HealthPurificationSymbols.*;
import static org.junit.Assert.*;

public class HealthPurificationSymbolsTest {
    private static class OldCounter {
        static OldCounter a;
        Handler bq;
        boolean ak;
        private void at() {}
        private void au() {}
        public void p() {}
    }
    private static class NewCounter {
        static NewCounter a;
        Handler bp;
        boolean aj;
        private void at() {}
        private void au() {}
        private void av() {}
        private void p() {}
        public void q() {}
    }
    private static class MixedCounter {
        static MixedCounter a;
        Handler bp;
        boolean ak;
        private void at() {}
        private void au() {}
        private void av() {}
        public void p() {}
        public void q() {}
    }
    private static class NewBase {
        static boolean a(long interval) { return true; }
        static boolean b(long interval) { return false; }
        static int b() { return 0; }
        static Activity[] d() { return null; }
    }
    private static class AmbiguousMonitor {
        private boolean b() { return true; }
        private boolean d() { return false; }
    }

    @Test public void resolvesCompleteGroupsAndRejectsConflictingOrIncompleteDeclarations() throws Exception {
        assertEquals("at", sensor(OldCounter.class).start());
        assertEquals("at", sensor(NewCounter.class).stop());
        assertEquals("av", sensor(NewCounter.class).start());
        assertEquals("q", sensor(NewCounter.class).userStop());
        assertEquals(new Main("b", "d", "a"), main(NewBase.class));
        assertThrows(NoSuchMethodException.class, () -> sensor(MixedCounter.class));
        assertThrows(NoSuchMethodException.class, () -> monitor(AmbiguousMonitor.class));
    }

    private static class LegacyBase {
        static boolean a(long ms) { return false; }
        static boolean e(long ms) { return true; }
        static Activity[] vC_() { return null; }
    }
    private static class LegacyUpdate {
        private boolean a() { return true; }
        private boolean b() { return true; }
        private boolean c() { return true; }
    }
    @Test public void legacyMappingsRequireTheirOwnAbi() throws Exception {
        assertEquals(new Main("a","vC_","e"), legacyMain(LegacyBase.class));
        assertEquals("b", legacyAuto(LegacyUpdate.class));
        assertThrows(NoSuchMethodException.class, () -> legacyMain(NewBase.class));
        assertThrows(NoSuchMethodException.class, () -> legacyAuto(AmbiguousMonitor.class));
        assertThrows(NoSuchMethodException.class, () -> legacyMonitor(LegacyUpdate.class));
    }

    @Test public void verifiesHealth1514340CallSites() throws Exception {
        String path = System.getenv("WATCHLINK_HEALTH15_APK");
        org.junit.Assume.assumeTrue(path != null);
        try (var apk = new ZipFile(path)) {
            var base = dex(apk, "classes.dex");
            String trim = references(base, "com.huawei.health.HealthApplication", "onTrimMemory(I)V");
            int guard = trim.indexOf("HealthApplication;->e(J)Z");
            int exit = trim.indexOf("Process;->killProcess(I)V");
            assertTrue(guard >= 0 && guard < exit && exit < trim.indexOf("HealthApplication;->a(J)Z"));
            check(base, "com.huawei.haf.application.BaseApplication", "vC_()[Landroid/app/Activity;", "ActivityStatusMonitor;");
            String monitor = "health.compact.a.HealthDfxMonitorMgr";
            check(base, monitor, "installMonitor(Landroid/content/Context;)V", "->b()V", "->e()V");
            check(base, monitor, "e()V", "HealthDfxMonitorMgr;->a()Z", "APMS;->start(");
            check(base, monitor, "b()V", "HealthDfxMonitorMgr;->a()Z", "APMS;->enableCollection(");
            check(base, "com.huawei.haf.dynamic.DynamicResourcesLoader", "c(Landroid/content/Context;)V", "preloadWebViewResources");
            var sdk = dex(apk, "classes5.dex");
            check(sdk, UPDATE_SERVICE, "b()Z", "handleAppAutoUpdateAction");
            check(sdk, UPDATE_SERVICE, "c()Z", "handleAppManualUpdateAction");
            check(sdk, UPDATE_SERVICE, "a()Z", "MIN_PHONE_BATTERY_LEVEL");
        }
    }

    @Test public void verifiesLegacyNotificationAndWearEngineCallSites() throws Exception {
        String path = System.getenv("WATCHLINK_HEALTH15_APK");
        org.junit.Assume.assumeTrue(path != null);
        try (var apk = new ZipFile(path)) {
            var base = dex(apk, "classes.dex");
            String command = "Lcom/huawei/datatype/DeviceCommand;";
            String info = "Lcom/huawei/health/devicemgr/business/entity/DeviceInfo;";
            String manager = "Lcom/huawei/hwdevice/phoneprocess/framework/hwdevicemgr/dmsmanager/HwDeviceMgrInterface;";
            check(base, "kil", "d(" + command + "I)V", "Lkil;->b(I" + command + info + ")V");
            check(base, "kil", "b(I" + command + info + ")V", "->getDeviceIdentify()", "->sendDeviceData(" + command + ")V");
            check(base, "kil", "<init>()V", "Ljto;->a(Landroid/content/Context;)" + manager);
            check(base, "jto", "a(Landroid/content/Context;)" + manager, "Ljtv;->c()Ljtv;");
            check(base, "jtv", "sendDeviceData(" + command + ")V", "->getServiceID()I");
            var monitor = dex(apk, "classes8.dex");
            check(monitor, "txf", "c(Ljava/lang/String;)" + command, "chargeStatus", "->setCommandID(I)V");
            check(monitor, "tua", "c(" + info + "[B)V", "Ltwz;->e(Ljava/util/List;I)I");
        }
    }

    @Test public void verifiesHealth17011300CallSites() throws Exception {
        verify(HealthApkFixtures.health17011300(), HEALTH_17011300);
    }

    @Test public void verifiesHealth17010330CallSites() throws Exception {
        verify(HealthApkFixtures.health17010330(), HEALTH_17010330);
    }

    private static void verify(File file, HealthPurificationSymbols symbols) throws Exception {
        try (var apk = new ZipFile(file)) {
            var base = dex(apk, "classes.dex");
            String trim = references(base, "com.huawei.health.HealthApplication", "onTrimMemory(I)V");
            int guard = trim.indexOf("HealthApplication;->" + symbols.main().recentlyUsed() + "(J)Z");
            int exit = trim.indexOf("Process;->killProcess(I)V");
            assertTrue(guard >= 0 && guard < exit && exit < trim.indexOf("HealthApplication;->" + symbols.main().idle() + "(J)Z"));
            check(base, "health.compact.a.HealthDfxMonitorMgr", symbols.monitor() + "()Z", "checkIfEnableApms");

            var step = dex(apk, "classes2.dex");
            var sensor = symbols.sensor();
            String counter = "health.compact.a.LogicalStepCounter";
            check(step, counter, sensor.start() + "()V", "->startStepCounter()V", "->" + sensor.running() + ":Z");
            check(step, counter, sensor.stop() + "()V", "->stopStepCounter()V", "->" + sensor.running() + ":Z");
            check(step, counter, sensor.userStop() + "()V", "stopStepCounter", "->" + sensor.handler() + ":Landroid/os/Handler;");
            var work = symbols.schedule();
            check(step, HealthPurificationPolicy.STEP_MANAGER, work.step() + "()V", "stepInitWork_period");
            check(step, HealthPurificationPolicy.CLOUD_MANAGER, work.cloud() + "()V", "oneHourSyncWorkPeriod", "->UPDATE:");
            check(step, ALARM, work.preAlarm() + "(Landroid/content/Context;J)V", "extra_user_intent_pre_alarm");
            check(step, XIAOMI, work.xiaomi() + "(Z)V", "->enqueueUniquePeriodicWork(");

            var widget = dex(apk, "classes9.dex");
            check(widget, MENSTRUAL, work.menstrual() + "()V", "->enqueueUniqueWork(");
            check(widget, DRINK, work.drink() + "()V", "->enqueueUniqueWork(");
            check(widget, DIET, "b()V", "->enqueueUniqueWork(");
            var alive = symbols.alive();
            check(widget, alive.owner(), alive.init() + "(Landroid/content/Context;)V", "R_AccountSyncManager");
            check(widget, alive.owner(), alive.immediate() + "()V", "->requestSync(");
            check(widget, alive.owner(), alive.periodic() + "(Landroid/accounts/Account;)V", "->addPeriodicSync(");

            var sdk = dex(apk, "classes11.dex");
            var update = symbols.update();
            check(sdk, update.owner(), update.check() + "()Z", "isCanAutoCheckNewVersion");
            check(sdk, UPDATE_SERVICE, update.auto() + "()Z", "handleAppAutoUpdateAction");
            check(sdk, UPDATE_SERVICE, update.manual() + "()Z", "handleAppManualUpdateAction");
            check(sdk, UPDATE_SERVICE, update.battery() + "()Z", "MIN_PHONE_BATTERY_LEVEL");
            check(sdk, symbols.telemetry().owner(), symbols.telemetry().enqueue()
                    + "(Landroid/content/Context;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V", "LogUploadWorker;");

            var plans = dex(apk, "classes32.dex");
            var p = symbols.plan();
            String service = HealthPlanIdleRelease.SERVICE;
            String query = p.query() + "()Lcom/huawei/basefitnessadvice/model/intplan/IntPlan;";
            check(plans, p.source(), "o()V", "PlanSendService;", "Context;->startService(");
            check(plans, service, "onCreate()V", "PlanSendService;->" + p.queue() + "()V");
            check(plans, service, p.work() + "()V", "->MINUTES:", "PlanSendService;->" + query,
                    "->" + p.starts() + ":Ljava/util/concurrent/atomic/AtomicInteger;");
            check(plans, service, query, "PlanSendService" + p.runCallback() + ";-><init>",
                    "[L" + p.runPlan() + ";", "PlanSendService" + p.intCallback() + ";-><init>");
        }
    }

    private static DexBackedDexFile dex(ZipFile apk, String name) throws Exception {
        try (var in = new BufferedInputStream(apk.getInputStream(apk.getEntry(name)))) {
            return DexBackedDexFile.fromInputStream(null, in);
        }
    }

    private static void check(DexBackedDexFile dex, String owner, String signature, String... fragments) {
        String body = references(dex, owner, signature);
        for (String text : fragments) assertTrue(owner + "." + signature + " missing " + text, body.contains(text));
    }

    private static String references(DexBackedDexFile dex, String owner, String signature) {
        String descriptor = "L" + owner.replace('.', '/') + ";";
        for (var cls : dex.getClasses()) if (cls.getType().equals(descriptor)) {
            for (var method : cls.getMethods()) if (method.toString().equals(descriptor + "->" + signature)) {
                var body = new StringBuilder();
                for (var ins : method.getImplementation().getInstructions())
                    if (ins instanceof ReferenceInstruction ref) body.append(ref.getReference()).append('\n');
                return body.toString();
            }
        }
        throw new AssertionError(owner + "." + signature);
    }
}
