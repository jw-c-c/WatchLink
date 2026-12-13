package io.github.watchlink.xposed;

import android.content.BroadcastReceiver;
import io.github.watchlink.setup.WatchLinkPrefs.WatchInterval;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.SystemClock;
import androidx.annotation.RequiresApi;
import io.github.watchlink.alarm.probe.ProbeLog;
import io.github.watchlink.mydevices.MyDevicesCardCodec;
import io.github.watchlink.healthsync.HuaweiHealthReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Collects live watch connection state, display name, battery percentage (0..100), and charging
 * state inside Huawei Health :PhoneService using:
 * 1) HealthCooperativeReadiness.readWatchDeviceInfo() (connected state + DeviceInfo metadata)
 * 2) Direct Huawei Service 1 / Command 8 (getBattery) query via HealthExternalSender + SDK 01 08
 *    response TLV observation (since DeviceBatteryInfo Lncd lives in Health's main process, not
 *    :PhoneService)
 * 3) SharedPreferences cache inside :PhoneService so hot reloads retain last-known battery
 * 4) Passive com.huawei.bone.action.BATTERY_LEVEL & CONNECTION_STATE_CHANGED broadcasts +
 *    HwDeviceStatusPushManager static charge map + putChargeByIdentify hook.
 */
@RequiresApi(34)
final class HealthWatchStatusCollector {
    private static final String ACTION_BATTERY_LEVEL = "com.huawei.bone.action.BATTERY_LEVEL";
    private static final String ACTION_CONNECTION_CHANGED = "com.huawei.bone.action.CONNECTION_STATE_CHANGED";
    private static final String CACHE_PREFS = "watchlink_watch_status_cache";
    private static final String KEY_MAC = "mac";
    private static final String KEY_NAME = "name";
    private static final String KEY_BATTERY = "battery";
    private static final String KEY_CHARGING = "charging";
    private static final String KEY_UPDATED_AT = "updated_at";

    static final int BATTERY_SERVICE_ID = 1;
    static final int BATTERY_COMMAND_ID = 8;
    /** Exact 1/8 getBattery TLV payload verified from Health Lnak.b (tag 0x01, len 0x00). */
    static final byte[] BATTERY_QUERY_PAYLOAD = new byte[]{0x01, 0x00};

    private volatile long batteryStaleMs=60_000L;
    void configureIntervals(HostSettings settings) {
        batteryStaleMs=settings.intervalMs(WatchInterval.BATTERY);
        charge.configure(settings.intervalMs(WatchInterval.CHARGE),settings.intervalMs(WatchInterval.UNPLUG));
        if (installed && monitorQuery!=null && cachedCharging) {
            try { worker.execute(()->{
                if (!installed) return;
                refreshAndNotify(true);
                scheduleCheck();
            }); } catch (java.util.concurrent.RejectedExecutionException ignored) {}
        }
    }
    private static final long BATTERY_QUERY_COOLDOWN_MS = 2_500L;
    private static final long BATTERY_QUERY_WAIT_MS = 1_200L;

    record CachedIdentity(String cardId, String healthId) {
        static final CachedIdentity EMPTY = new CachedIdentity("", "");

        CachedIdentity forAddress(String address) {
            if (address == null || address.isBlank()) return EMPTY;
            String observedCardId = MyDevicesCardCodec.syntheticDeviceId(address, null);
            // Existing OHealth identities hash the original spelling of the MAC.
            if (observedCardId.equals(cardId) && !healthId.isEmpty()) return this;
            try {
                return new CachedIdentity(observedCardId,
                        HuaweiHealthReader.hash("device:" + address));
            } catch (Exception unavailable) {
                throw new IllegalStateException("Cannot derive watch identity", unavailable);
            }
        }
    }

    record WatchStatusSnapshot(
            boolean connected,
            String watchName,
            String rawMac,
            CachedIdentity identity,
            int batteryPercent,
            boolean charging,
            long updatedAtMs,
            int productType,
            String hiLinkDeviceId,
            String deviceModel,
            String deviceSubModelId) {
        static final WatchStatusSnapshot DISCONNECTED =
                new WatchStatusSnapshot(false, "", "", CachedIdentity.EMPTY, -1, false, 0L, -1, "", "", "");

        @Override public String toString() {
            return "WatchStatusSnapshot(connected=" + connected
                    + ", battery=" + batteryPercent + ", charging=" + charging + ")";
        }
    }

    private final Context app;
    private final ScheduledExecutorService worker;
    private final HealthCooperativeReadiness readiness;
    private final HealthExternalSender sender;

    private BroadcastReceiver statusReceiver;
    private Method batteryReadMethod;
    private Field chargeMapField;
    private volatile byte[] monitorQuery;
    private final ChargeFreshness charge = new ChargeFreshness();
    private volatile CountDownLatch pendingCharge;
    private ScheduledFuture<?> chargeCheck;
    private volatile boolean installed;
    private volatile String lastKnownName = "";
    private volatile HealthCooperativeReadiness.WatchDeviceInfo appearance = HealthCooperativeReadiness.WatchDeviceInfo.DISCONNECTED;
    private volatile String lastKnownMac = "";
    private volatile CachedIdentity identity = CachedIdentity.EMPTY;
    private volatile int cachedBattery = -1;
    private volatile boolean cachedCharging;
    private volatile long lastUpdatedAtMs;
    private volatile long lastQueryElapsedMs;
    private volatile CountDownLatch pendingBatteryLatch;
    private volatile Consumer<WatchStatusSnapshot> changeListener;

    HealthWatchStatusCollector(Context app, ScheduledExecutorService worker,
                               HealthCooperativeReadiness readiness,
                               HealthExternalSender sender) {
        this.app = app;
        this.worker = worker;
        this.readiness = readiness;
        this.sender = sender;
        loadPersistedCache();
    }

    void setChangeListener(Consumer<WatchStatusSnapshot> listener) {
        this.changeListener = listener;
    }

    void install(AlarmObserverInstaller installer, HealthSymbolResolver.Symbols symbols, boolean sdkReady) {
        boolean batteryReady = installBatteryHook(installer, symbols);
        boolean chargeReady;
        if (Health15Support.matches(app)) {
            if (sdkReady && sender != null && sender.directFallbackReady()) {
                try { monitorQuery = Health15Support.chargeQuery(installer); }
                catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                    ProbeLog.failure("HEALTH_WATCH_CHARGE_UNAVAILABLE", failure);
                }
            }
            chargeReady = monitorQuery != null;
            // A cached charge flag may refer to a charger disconnected while the process was gone.
            cachedCharging = false;
        } else chargeReady = installChargeHook(installer, symbols);
        boolean directQueryReady = sender != null && sender.directFallbackReady();
        registerStatusReceiver();
        installed = true;
        worker.execute(() -> refreshAndNotify(true));
        ProbeLog.info((batteryReady || chargeReady || directQueryReady
                ? "HEALTH_WATCH_STATUS_READY" : "HEALTH_WATCH_STATUS_DEGRADED")
                + " source=HEALTH direct_query=" + directQueryReady + " charge_hook=" + chargeReady);
    }

    void close() {
        installed = false;
        resetMonitor();
        changeListener = null;
        CountDownLatch latch = pendingBatteryLatch;
        pendingBatteryLatch = null;
        if (latch != null) latch.countDown();
        if (statusReceiver != null) {
            try { app.unregisterReceiver(statusReceiver); } catch (RuntimeException ignored) {}
            statusReceiver = null;
        }
    }

    /** Fast check for Huawei Service 1 / Command 8 (getBattery) inbound frames. */
    static boolean isBatteryResponseFrame(byte[] frame) {
        return frame != null && frame.length >= 5 && frame[0] == BATTERY_SERVICE_ID && frame[1] == BATTERY_COMMAND_ID;
    }

    /**
     * Parses watch battery percentage (0..100) from a Huawei Service 1 / Command 8 response frame.
     * Matches Health Lnaf.c / Lnaf.b: returns -1 on timeout/error (frame[2] == 0x7F) or invalid data.
     */
    static int parseBatteryResponseFrame(byte[] frame) {
        if (!isBatteryResponseFrame(frame)) return -1;
        // 0x7F is Huawei error-code TLV (e.g., 7F 04 ... timeout/error).
        if ((frame[2] & 0xFF) == 0x7F) return -1;
        int pos = 2;
        while (pos < frame.length) {
            int tag = frame[pos++] & 0xFF;
            if (pos >= frame.length) break;
            int lenByte = frame[pos++] & 0xFF;
            int len;
            if ((lenByte & 0x80) == 0) {
                len = lenByte;
            } else {
                if (pos >= frame.length) break;
                int nextByte = frame[pos++] & 0xFF;
                len = ((lenByte & 0x7F) << 7) | (nextByte & 0x7F);
            }
            if (len < 0 || pos + len > frame.length) break;
            if (tag == 0x01 && len >= 1) {
                int raw = frame[pos] & 0xFF;
                if (raw == 0xFF) return -1;
                return Math.min(raw, 100);
            }
            pos += len;
        }
        return -1;
    }

    /** Called from WatchIngressProbe when an inbound 01 08 battery frame arrives on SDK receive. */
    void observeSdkFrame(String mac, byte[] frame) {
        if (!installed) return;
        if (monitorQuery != null && Health15Support.monitorFrame(frame)) {
            int state = Health15Support.chargeValue(frame);
            if (state >= 0 && mac != null && !mac.isBlank() && mac.equalsIgnoreCase(lastKnownMac)) {
                ProbeLog.info(state == 1 ? "HEALTH_WATCH_CHARGE_ON" : "HEALTH_WATCH_CHARGE_OFF");
                onChargeObserved(mac, state == 1);
            }
            return;
        }
        if (!isBatteryResponseFrame(frame)) return;
        int level = parseBatteryResponseFrame(frame);
        if (level >= 0 && level <= 100) {
            onBatteryObserved(mac, level);
        }
    }

    /** Refreshes watch status, actively querying 1/8 if battery is missing or stale. */
    WatchStatusSnapshot snapshot() {
        return snapshot(true, false);
    }

    WatchStatusSnapshot panelSnapshot() {
        return snapshot(true, false, true);
    }

    /** Refreshes watch status (call on worker thread). */
    WatchStatusSnapshot snapshot(boolean allowActiveQuery, boolean forceQuery) {
        return snapshot(allowActiveQuery, forceQuery, false);
    }

    private WatchStatusSnapshot snapshot(boolean allowActiveQuery, boolean forceQuery, boolean panel) {
        HealthCooperativeReadiness.WatchDeviceInfo info = readiness != null
                ? readiness.readWatchDeviceInfo(true, identity.cardId())
                : HealthCooperativeReadiness.WatchDeviceInfo.DISCONNECTED;
        if (!info.rawMac().isBlank()) {
            appearance = info;
            if (!info.rawMac().equalsIgnoreCase(lastKnownMac)) {
                CachedIdentity current = identity.forAddress(info.rawMac());
                if (!current.cardId().equals(identity.cardId())) {
                    resetMonitor();
                    cachedBattery = -1;
                    cachedCharging = false;
                    lastUpdatedAtMs = 0;
                }
                identity = current;
                lastKnownMac = info.rawMac();
                lastKnownName = info.deviceName();
                persistCache();
            } else if (!info.deviceName().isEmpty()) {
                lastKnownName = info.deviceName();
            }
        }
        if (!info.connected()) {
            if (monitorQuery != null) resetMonitor();
            var a=appearance;
            return new WatchStatusSnapshot(false, lastKnownName, lastKnownMac, identity, cachedBattery, false, lastUpdatedAtMs,
                    a.productType(), a.hiLinkDeviceId(), a.deviceModel(), a.deviceSubModelId());
        }
        String mac = info.rawMac();
        String name = info.deviceName();

        int battery = readBatteryFromCache(mac);
        if (battery >= 0 && battery <= 100) {
            cachedBattery = battery;
            if (lastUpdatedAtMs == 0L) lastUpdatedAtMs = System.currentTimeMillis();
            persistCache();
        }
        Boolean charging = readChargingFromCache(mac);
        if (charging != null) {
            cachedCharging = charging;
        }

        if (allowActiveQuery && mac != null && !mac.isEmpty()) {
            long nowWall = System.currentTimeMillis();
            boolean stale = cachedBattery < 0
                    || lastUpdatedAtMs <= 0L
                    || (nowWall - lastUpdatedAtMs) >= batteryStaleMs;
            if (forceQuery || stale) {
                queryBatteryDirectAndAwait(mac, forceQuery);
            }
            // A pushed battery level can stay fresh for hours without a single charge response.
            if (monitorQuery != null) queryCharge(mac, panel || forceQuery, panel);
        }

        return new WatchStatusSnapshot(
                true,
                name != null && !name.isEmpty() ? name : lastKnownName,
                mac != null ? mac : "",
                identity,
                cachedBattery,
                cachedCharging && !charge.expired(SystemClock.elapsedRealtime()),
                lastUpdatedAtMs,
                info.productType(),
                info.hiLinkDeviceId(),
                info.deviceModel(),
                info.deviceSubModelId());
    }

    private void queryBatteryDirectAndAwait(String mac, boolean force) {
        if (sender == null || !sender.directFallbackReady()) return;
        long nowElapsed = SystemClock.elapsedRealtime();
        long minGap = cachedBattery < 0 ? 1_500L : BATTERY_QUERY_COOLDOWN_MS;
        if (!force && lastQueryElapsedMs > 0L && (nowElapsed - lastQueryElapsedMs) < minGap) {
            return;
        }
        if (force && lastQueryElapsedMs > 0L && (nowElapsed - lastQueryElapsedMs) < 1_000L) {
            return;
        }
        lastQueryElapsedMs = nowElapsed;
        CountDownLatch latch = new CountDownLatch(1);
        pendingBatteryLatch = latch;
        try {
            boolean sent = sender.sendDeviceCommand(mac, BATTERY_SERVICE_ID, BATTERY_COMMAND_ID, BATTERY_QUERY_PAYLOAD);
            if (!sent) return;
            ProbeLog.info("HEALTH_WATCH_BATTERY_QUERY_SENT source=HEALTH");
            latch.await(BATTERY_QUERY_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            if (pendingBatteryLatch == latch) {
                pendingBatteryLatch = null;
            }
        }
    }

    private synchronized void resetMonitor() {
        if (monitorQuery == null) return;
        charge.reset();
        cachedCharging = false;
        if (chargeCheck != null) chargeCheck.cancel(false);
        chargeCheck = null;
        if (pendingCharge != null) pendingCharge.countDown();
    }

    // Only called from the existing serial PhoneService worker. SDK receive runs independently.
    private void queryCharge(String mac, boolean interactive, boolean waitForReply) {
        if (!installed || !mac.equalsIgnoreCase(lastKnownMac)
                || !charge.begin(SystemClock.elapsedRealtime(), interactive)) return;
        CountDownLatch reply = waitForReply ? new CountDownLatch(1) : null;
        pendingCharge = reply;
        try {
            if (!sender.sendDeviceCommand(mac, 53, 2, monitorQuery.clone())) {
                ProbeLog.info("HEALTH_WATCH_CHARGE_UNAVAILABLE");
                return;
            }
            ProbeLog.info("HEALTH_WATCH_CHARGE_QUERY");
            if (reply != null && !reply.await(650, TimeUnit.MILLISECONDS))
                ProbeLog.info("HEALTH_WATCH_CHARGE_TIMEOUT");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            ProbeLog.info("HEALTH_WATCH_CHARGE_UNAVAILABLE");
        } finally {
            pendingCharge = null;
        }
    }

    // While a charger is confirmed, recheck even at 100% where battery events may stop.
    // One missing response expires the indicator; it must not start the usage timer.
    private synchronized void scheduleCheck() {
        if (chargeCheck != null) chargeCheck.cancel(false);
        chargeCheck = null;
        long delay = charge.nextDelay(SystemClock.elapsedRealtime());
        if (!installed || delay < 0) return;
        try {
            chargeCheck = worker.schedule(() -> {
                if (!installed || !cachedCharging) return;
                if (charge.expired(SystemClock.elapsedRealtime())) {
                    ProbeLog.info("HEALTH_WATCH_CHARGE_EXPIRED");
                    notifyListener(snapshot(false, false));
                } else {
                    notifyListener(snapshot(true, false));
                    scheduleCheck();
                }
            }, delay, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {}
    }

    private void refreshAndNotify(boolean forceQuery) {
        if (!installed) return;
        WatchStatusSnapshot snap = snapshot(true, forceQuery);
        notifyListener(snap);
    }

    private void notifyListener(WatchStatusSnapshot snap) {
        Consumer<WatchStatusSnapshot> listener = changeListener;
        if (listener != null && snap != null) {
            try { listener.accept(snap); } catch (RuntimeException ignored) {}
        }
    }

    private boolean installBatteryHook(AlarmObserverInstaller installer, HealthSymbolResolver.Symbols symbols) {
        String className = symbols != null ? symbols.batteryInfoClass() : "";
        if (installer == null || className == null || className.isEmpty()) return false;
        try {
            Class<?> cls = installer.target(className);
            Method readM = null;
            Method writeM = null;
            for (Method m : cls.getDeclaredMethods()) {
                int mod = m.getModifiers();
                if (!Modifier.isStatic(mod) || m.isSynthetic()) continue;
                Class<?>[] p = m.getParameterTypes();
                if (m.getReturnType() == int.class && p.length == 1 && p[0] == String.class) {
                    if (readM == null) readM = m;
                } else if (m.getReturnType() == void.class && p.length == 2
                        && p[0] == String.class && p[1] == int.class) {
                    if (writeM == null) writeM = m;
                }
            }
            if (readM != null) {
                readM.setAccessible(true);
                batteryReadMethod = readM;
            }
            if (writeM != null) {
                installer.observeAround("health.watch.battery", writeM, chain -> {
                    if (installed && chain.getArg(0) instanceof String mac && chain.getArg(1) instanceof Integer level) {
                        if (level >= 0 && level <= 100) {
                            onBatteryObserved(mac, level);
                        }
                    }
                    return null;
                }, (chain, token, result) -> {});
            }
            return readM != null || writeM != null;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private boolean installChargeHook(AlarmObserverInstaller installer, HealthSymbolResolver.Symbols symbols) {
        if (symbols == null || symbols.status().chargeMethod().isEmpty()) {
            ProbeLog.info("HEALTH_WATCH_STATUS_DEGRADED stage=charge_method");
            return false;
        }
        try {
            var status = symbols.status();
            Class<?> cls = installer.target(HealthBatterySymbols.MANAGER);
            Method putCharge = installer.method(cls, status.chargeMethod(), void.class, false, String.class, int.class);
            Field field = cls.getDeclaredField(status.chargeField());
            if (!Modifier.isStatic(field.getModifiers()) || !Map.class.isAssignableFrom(field.getType())) {
                ProbeLog.info("HEALTH_WATCH_STATUS_DEGRADED stage=charge_map");
                return false;
            }
            field.setAccessible(true);
            chargeMapField = field;
            installer.observe("health.watch.charge", putCharge, (chain, result) -> {
                if (installed && chain.getArg(0) instanceof String mac && chain.getArg(1) instanceof Integer value
                        && (value == 0 || value == 1)) {
                    onChargeObserved(mac, value == 1);
                }
            });
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            ProbeLog.failure("HEALTH_WATCH_STATUS_DEGRADED", unavailable);
            return false;
        }
    }

    private void registerStatusReceiver() {
        try {
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    if (!installed || intent == null) return;
                    String action = intent.getAction();
                    if (ACTION_BATTERY_LEVEL.equals(action)) {
                        int level = intent.getIntExtra("BATTERY_LEVEL", -1);
                        String mac = intent.getStringExtra("DEVICE_MAC");
                        if (level >= 0 && level <= 100) {
                            onBatteryObserved(mac, level);
                        } else {
                            try { worker.execute(() -> refreshAndNotify(false)); }
                            catch (RuntimeException ignored) {}
                        }
                    } else if (ACTION_CONNECTION_CHANGED.equals(action)) {
                        try { worker.execute(() -> refreshAndNotify(true)); }
                        catch (RuntimeException ignored) {}
                    }
                }
            };
            IntentFilter filter = new IntentFilter(ACTION_BATTERY_LEVEL);
            filter.addAction(ACTION_CONNECTION_CHANGED);
            app.registerReceiver(r, filter, Context.RECEIVER_EXPORTED);
            statusReceiver = r;
        } catch (RuntimeException ignored) {}
    }

    private boolean matchesKnownWatch(String mac) {
        if (mac == null || mac.isEmpty()) return true;
        if (!lastKnownMac.isEmpty()) return mac.equalsIgnoreCase(lastKnownMac);
        return identity.cardId().isEmpty() || identity.cardId().equals(MyDevicesCardCodec.syntheticDeviceId(mac, null));
    }

    private void onBatteryObserved(String mac, int level) {
        if (!matchesKnownWatch(mac)) {
            // Re-verify primary device asynchronously before overwriting.
            try { worker.execute(() -> refreshAndNotify(false)); } catch (RuntimeException ignored) {}
            return;
        }
        if (mac != null && !mac.isEmpty() && lastKnownMac.isEmpty()) {
            identity = identity.forAddress(mac);
            lastKnownMac = mac;
        }
        boolean changed = cachedBattery != level;
        WatchCurve.record(app,identity.cardId(),level,null);
        cachedBattery = level;
        lastUpdatedAtMs = System.currentTimeMillis();
        CountDownLatch latch = pendingBatteryLatch;
        if (latch != null) latch.countDown();
        persistCache();
        if (changed) {
            ProbeLog.info("HEALTH_WATCH_BATTERY_UPDATED battery=" + level + " charging=" + cachedCharging);
            try { worker.execute(() -> refreshAndNotify(false)); } catch (RuntimeException ignored) {}
        }
    }

    private synchronized void onChargeObserved(String mac, boolean charging) {
        if (!matchesKnownWatch(mac)) {
            try { worker.execute(() -> refreshAndNotify(false)); } catch (RuntimeException ignored) {}
            return;
        }
        boolean changed = cachedCharging != charging || charge.expired(SystemClock.elapsedRealtime());
        cachedCharging = charging;
        if (monitorQuery != null) {
            charge.observe(charging, SystemClock.elapsedRealtime());
            scheduleCheck();
        }
        WatchCurve.record(app,identity.cardId(),cachedBattery,charging);
        CountDownLatch reply = pendingCharge;
        if (reply != null) reply.countDown();
        if (monitorQuery == null) lastUpdatedAtMs = System.currentTimeMillis();
        persistCache();
        if (changed) {
            try { worker.execute(() -> refreshAndNotify(false)); } catch (RuntimeException ignored) {}
        }
    }

    private void loadPersistedCache() {
        try {
            SharedPreferences sp = app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE);
            identity = new CachedIdentity(sp.getString("cardId", ""), sp.getString("healthId", ""));
            if (sp.contains(KEY_MAC)) {
                String legacyMac = sp.getString(KEY_MAC, "");
                if (legacyMac != null && !legacyMac.isBlank()) identity = identity.forAddress(legacyMac);
                sp.edit().remove(KEY_MAC).putString("cardId", identity.cardId())
                        .putString("healthId", identity.healthId()).apply();
            }
            String name = sp.getString(KEY_NAME, "");
            int bat = sp.getInt(KEY_BATTERY, -1);
            boolean chg = sp.getBoolean(KEY_CHARGING, false);
            long at = sp.getLong(KEY_UPDATED_AT, 0L);
            if (name != null) lastKnownName = name;
            if (bat >= 0 && bat <= 100) {
                cachedBattery = bat;
                cachedCharging = chg;
                lastUpdatedAtMs = Math.max(0L, at);
            }
        } catch (RuntimeException ignored) {}
    }

    private void persistCache() {
        try {
            SharedPreferences sp = app.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE);
            sp.edit()
                    .remove(KEY_MAC)
                    .putString("cardId", identity.cardId())
                    .putString("healthId", identity.healthId())
                    .putString(KEY_NAME, lastKnownName)
                    .putInt(KEY_BATTERY, cachedBattery)
                    .putBoolean(KEY_CHARGING, cachedCharging)
                    .putLong(KEY_UPDATED_AT, lastUpdatedAtMs)
                    .apply();
        } catch (RuntimeException ignored) {}
    }

    private int readBatteryFromCache(String mac) {
        Method m = batteryReadMethod;
        if (m == null || mac == null || mac.isEmpty()) return -1;
        try {
            Object raw = m.invoke(null, mac);
            if (raw instanceof Integer level && level >= 0 && level <= 100) return level;
        } catch (Throwable ignored) {}
        return -1;
    }

    private Boolean readChargingFromCache(String mac) {
        Field f = chargeMapField;
        if (f == null || mac == null || mac.isEmpty()) return null;
        try {
            Object raw = f.get(null);
            if (raw instanceof Map<?, ?> map) {
                Object val = map.get(mac);
                if (val instanceof Integer status) return status == 1;
            }
        } catch (Throwable ignored) {}
        return null;
    }
}
