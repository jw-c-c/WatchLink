package io.github.watchlink.healthsync;

import java.util.List;

/** A single data grant includes every supported metric. No health data is stored in module preferences. */
public final class HealthSyncConfig {
    public static final String HUAWEI = "com.huawei.health";
    public static final String OHEALTH = "com.heytap.health";
    // Legacy per-metric opt-ins must not silently authorize a complete history import.
    public static final String ENABLED = "watchlink_local_manual_v1";
    public static final String GRANT = "health_sync_grant";
    public static final boolean CLOUD_DEFAULT = false;
    public static final String ACTIVITY = "health_sync_activity";
    public static final String HEART = "health_sync_heart";
    public static final String OXYGEN = "health_sync_oxygen";
    public static final String STRESS = "health_sync_stress";
    public static final String SLEEP = "health_sync_sleep";
    public static final String HRV = "health_sync_hrv";
    public static final String WORKOUT = "health_sync_workout";
    public static final String WRIST = "health_sync_wrist";
    public static final String DEVICE = "health_sync_device";
    public static final String NATIVE_PANEL = "health_sync_native_panel";
    public static final String CLOUD = "health_sync_cloud";
    public static final String ECG = "health_sync_ecg";
    public static final int ECG_BIT = 16;
    public static final String SCALE = "health_sync_scale";
    public static final int SCALE_BIT = 10;
    public static final int WORKOUT_BIT = 9;
    public static final String AUTO = "watchlink_foreground_v1";
    public static final String BACKGROUND = "watchlink_background_v1";
    public static boolean autoEnabled(android.content.SharedPreferences prefs, boolean background) {
        return option(prefs, ENABLED, false) && option(prefs, background ? BACKGROUND : AUTO, false);
    }
    public static final String MANUAL_OXYGEN = "watchlink_manual_spo2_v1";
    public static final String MANUAL_STRESS = "watchlink_manual_stress_v1";
    public static final String AUTO_OXYGEN = "watchlink_auto_spo2_v1";
    public static final String AUTO_STRESS = "watchlink_auto_stress_v1";
    public static int automaticMask(android.content.SharedPreferences prefs) {
        return mask(prefs) & (BASIC | (option(prefs, AUTO_OXYGEN, false) ? 1 << SyncRecord.OXYGEN : 0)
                | (option(prefs, AUTO_STRESS, false) ? 1 << SyncRecord.STRESS : 0));
    }
    public static final List<String> KEYS = List.of(ENABLED, DEVICE, CLOUD, AUTO, BACKGROUND, MANUAL_OXYGEN, MANUAL_STRESS, AUTO_OXYGEN, AUTO_STRESS, NATIVE_PANEL);
    public static final int BASIC = (1 << SyncRecord.ACTIVITY) | (1 << SyncRecord.HEART) | (1 << SyncRecord.SLEEP);
    public static int plannedMask(boolean enabled, boolean oxygen, boolean stress, boolean automatic) {
        if (!enabled) return 0;
        if (automatic) return BASIC;
        return BASIC | (oxygen ? 1 << SyncRecord.OXYGEN : 0) | (stress ? 1 << SyncRecord.STRESS : 0);
    }
    private static final java.util.Set<String> METRICS = java.util.Set.of(
            ACTIVITY, HEART, OXYGEN, STRESS, SLEEP, HRV, WORKOUT, SCALE, WRIST, ECG);
    public static final int ALL = (1 << SyncRecord.ACTIVITY) | (1 << SyncRecord.HEART)
            | (1 << SyncRecord.OXYGEN) | (1 << SyncRecord.STRESS) | (1 << SyncRecord.SLEEP)
            | (1 << SyncRecord.BREATH) | (1 << SyncRecord.HRV) | (1 << SyncRecord.WRIST)
            | (1 << WORKOUT_BIT) | (1 << SCALE_BIT) | (1 << ECG_BIT);

    public static boolean option(android.content.SharedPreferences settings, String key, boolean fallback) {
        if (settings == null) return false;
        // Card and detail routes still use metric identifiers, never legacy preference values.
        if (CLOUD.equals(key)) return false;
        if (OXYGEN.equals(key) || STRESS.equals(key))
            return settings.getBoolean(ENABLED, false) && settings.getBoolean(OXYGEN.equals(key) ? MANUAL_OXYGEN : MANUAL_STRESS, false);
        if (!METRICS.contains(key)) return settings.getBoolean(key, fallback);
        return (ACTIVITY.equals(key) || HEART.equals(key) || SLEEP.equals(key))
                && settings.getBoolean(ENABLED, false);
    }

    public static boolean installed(android.content.Context context) {
        try { return context.getPackageManager().getApplicationInfo(OHEALTH, 0).enabled; }
        catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) { return false; }
    }
    public static int mask(android.content.Context context, android.content.SharedPreferences prefs) {
        return installed(context) ? mask(prefs) : 0;
    }
    public static int mask(android.content.SharedPreferences prefs) {
        return plannedMask(option(prefs, ENABLED, false), option(prefs, MANUAL_OXYGEN, false),
                option(prefs, MANUAL_STRESS, false), false);
    }

    public static void requireEnabled(android.content.SharedPreferences prefs, int requested) {
        if (requested == 0 || (mask(prefs) & requested) != requested)
            throw new IllegalStateException("SYNC_DISABLED");
    }
    private HealthSyncConfig() {}
}
