package io.github.watchlink.setup;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Immutable settings shared by the UI and Health processes. Defaults never opt in. */
public record HealthPurificationConfig(boolean releaseMain, boolean disableMonitors,
        boolean disableTelemetry, boolean throttlePeriodic, boolean trimStartupSdks,
        boolean releaseOnTaskRemoved, int cloudHours, int tokenHours) {
    public static final String LEGACY_VERSION = "15.1.4.340";
    public static final String VERIFIED_HEALTH_VERSION = "17.0.10.330";
    public static final String OHEALTH_RELEASE_IMAGES = "ohealth_release_images";
    public static final String RELEASE_MAIN = "health_release_main";
    public static final String DISABLE_MONITORS = "health_disable_monitors";
    public static final String DISABLE_TELEMETRY = "health_disable_telemetry";
    public static final String THROTTLE_PERIODIC = "health_throttle_periodic";
    public static final String TRIM_STARTUP_SDKS = "health_trim_startup_sdks";
    public static final String RELEASE_ON_TASK_REMOVED = "health_release_on_task_removed";
    public static final String CLOUD_HOURS = "health_cloud_interval_hours";
    public static final String TOKEN_HOURS = "health_token_interval_hours";
    public static final List<String> OVERHEAD_KEYS = List.of(
            DISABLE_MONITORS, DISABLE_TELEMETRY, TRIM_STARTUP_SDKS);
    public static final List<String> SWITCH_KEYS = List.of(RELEASE_MAIN, DISABLE_MONITORS,
            DISABLE_TELEMETRY, THROTTLE_PERIODIC, TRIM_STARTUP_SDKS, RELEASE_ON_TASK_REMOVED);
    public static final int UI_SWITCH_COUNT = 4;
    public static final int MIN_HOURS = 1;
    public static final int MAX_HOURS = 168;
    public static final int DEFAULT_CLOUD_HOURS = 6;
    public static final int DEFAULT_TOKEN_HOURS = 1;
    public static final HealthPurificationConfig DEFAULT = new HealthPurificationConfig(
            false, false, false, false, false, false, DEFAULT_CLOUD_HOURS, DEFAULT_TOKEN_HOURS);

    public HealthPurificationConfig {
        cloudHours = normalizeHours(cloudHours, DEFAULT_CLOUD_HOURS);
        tokenHours = normalizeHours(tokenHours, DEFAULT_TOKEN_HOURS);
    }

    public static boolean isHoursKey(String key) {
        return CLOUD_HOURS.equals(key) || TOKEN_HOURS.equals(key);
    }

    public static boolean isKey(String key) {
        return SWITCH_KEYS.contains(key) || isHoursKey(key);
    }

    public static boolean validHours(int hours) { return hours >= MIN_HOURS && hours <= MAX_HOURS; }

    public static Integer parseHours(String input) {
        if (input == null || !input.trim().matches("[0-9]{1,3}")) return null;
        int hours = Integer.parseInt(input.trim());
        return validHours(hours) ? hours : null;
    }

    private static int normalizeHours(int hours, int fallback) { return validHours(hours) ? hours : fallback; }

    public boolean enabled(String key) {
        return switch (key) {
            case RELEASE_MAIN -> releaseMain;
            case DISABLE_MONITORS -> disableMonitors;
            case DISABLE_TELEMETRY -> disableTelemetry;
            case THROTTLE_PERIODIC -> throttlePeriodic;
            case TRIM_STARTUP_SDKS -> trimStartupSdks;
            case RELEASE_ON_TASK_REMOVED -> releaseOnTaskRemoved;
            default -> false;
        };
    }

    public int enabledCount() { return (int) SWITCH_KEYS.stream().filter(this::enabled).count(); }
    public boolean overheadAnyEnabled() { return disableMonitors || disableTelemetry || trimStartupSdks; }
    public boolean overheadAllEnabled() { return disableMonitors && disableTelemetry && trimStartupSdks; }
    public boolean overheadPartial() { return overheadAnyEnabled() && !overheadAllEnabled(); }
    public boolean anySwitchEnabled() { return enabledCount() > 0; }
    public boolean allSwitchesEnabled() {
        return releaseMain && releaseOnTaskRemoved && throttlePeriodic && overheadAllEnabled();
    }
    public int uiEnabledCount() {
        return (releaseMain ? 1 : 0) + (releaseOnTaskRemoved ? 1 : 0)
                + (throttlePeriodic ? 1 : 0) + (overheadAnyEnabled() ? 1 : 0);
    }
    public long cloudIntervalMillis() { return TimeUnit.HOURS.toMillis(cloudHours); }
    public long tokenIntervalMillis() { return TimeUnit.HOURS.toMillis(tokenHours); }

    public static HealthPurificationConfig read(Map<String, ?> values) {
        return new HealthPurificationConfig(Boolean.TRUE.equals(values.get(RELEASE_MAIN)),
                Boolean.TRUE.equals(values.get(DISABLE_MONITORS)), Boolean.TRUE.equals(values.get(DISABLE_TELEMETRY)),
                Boolean.TRUE.equals(values.get(THROTTLE_PERIODIC)), Boolean.TRUE.equals(values.get(TRIM_STARTUP_SDKS)),
                Boolean.TRUE.equals(values.get(RELEASE_ON_TASK_REMOVED)),
                integer(values.get(CLOUD_HOURS), DEFAULT_CLOUD_HOURS), integer(values.get(TOKEN_HOURS), DEFAULT_TOKEN_HOURS));
    }

    private static int integer(Object value, int fallback) { return value instanceof Integer n ? n : fallback; }
}
