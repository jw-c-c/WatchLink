package io.github.watchlink.healthsync;

import android.content.SharedPreferences;

/** Bind an explicit enable action to the first successful source/target handshake, across restarts. */
public final class SyncBinding {
    private static final String KEY = "watchlink_account_binding_v1";
    private SyncBinding() {}

    public static boolean matches(SharedPreferences prefs, String grant, String target, String source) {
        return grant != null && !grant.isBlank() && (grant + ":" + target + ":" + source).equals(prefs.getString(KEY, ""));
    }

    public static void check(SharedPreferences prefs, String grant, String target, String source) {
        if (grant == null || grant.isBlank() || !target.matches("[0-9a-f]{64}") || !source.matches("[0-9a-f]{64}"))
            throw new IllegalStateException("SYNC_DISABLED");
        String current = prefs.getString(KEY, "");
        String expected = grant + ":" + target + ":" + source;
        if (expected.equals(current)) return;
        if (current.startsWith(grant + ":")) throw new IllegalStateException("SYNC_ACCOUNT_CHANGED");
        if (!prefs.edit().putString(KEY, expected).commit()) throw new IllegalStateException("SYNC_BINDING_FAILED");
    }
}
