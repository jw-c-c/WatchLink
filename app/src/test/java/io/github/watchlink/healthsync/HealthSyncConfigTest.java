package io.github.watchlink.healthsync;

import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class HealthSyncConfigTest {
    private SharedPreferences preferences(Set<String> enabled) {
        return (SharedPreferences) Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(), new Class<?>[]{SharedPreferences.class},
                (p,m,args) -> { if(m.getName().equals("getBoolean"))return enabled.contains(args[0]); throw new UnsupportedOperationException(m.getName()); });
    }
    @Test public void backgroundRequiresSeparateConsentAndMaster() {
        Set<String> keys = new HashSet<>(Set.of(HealthSyncConfig.ENABLED, HealthSyncConfig.AUTO));
        var prefs = preferences(keys);
        assertTrue(HealthSyncConfig.autoEnabled(prefs,false));
        assertFalse(HealthSyncConfig.autoEnabled(prefs,true));
        keys.remove(HealthSyncConfig.AUTO);
        keys.add(HealthSyncConfig.BACKGROUND);
        assertTrue(HealthSyncConfig.autoEnabled(prefs,true));
        assertFalse(HealthSyncConfig.autoEnabled(prefs,false));
        keys.remove(HealthSyncConfig.ENABLED);
        assertFalse(HealthSyncConfig.autoEnabled(prefs,true));
    }
    @Test public void panelDefaultsOffAndRemainsOutsideEveryMetricCombination() {
        List<String> metrics=List.of(HealthSyncConfig.ACTIVITY,HealthSyncConfig.HEART,HealthSyncConfig.OXYGEN,
                HealthSyncConfig.STRESS,HealthSyncConfig.SLEEP,HealthSyncConfig.HRV,HealthSyncConfig.WORKOUT,
                HealthSyncConfig.SCALE,HealthSyncConfig.WRIST,HealthSyncConfig.ECG);
        assertFalse(HealthSyncConfig.option(null,HealthSyncConfig.NATIVE_PANEL,false));
        assertEquals(HealthSyncConfig.NATIVE_PANEL,HealthSyncConfig.KEYS.get(HealthSyncConfig.KEYS.size()-1));
        assertEquals(0,HealthSyncConfig.mask(preferences(Set.of(HealthSyncConfig.NATIVE_PANEL))));
        for(int bits=0;bits<(1<<metrics.size());bits++) {
            Set<String> enabled=new HashSet<>(); enabled.add(HealthSyncConfig.ENABLED);
            for(int i=0;i<metrics.size();i++)if((bits&(1<<i))!=0)enabled.add(metrics.get(i));
            int before=HealthSyncConfig.mask(preferences(enabled));
            assertEquals((1 << SyncRecord.ACTIVITY) | (1 << SyncRecord.HEART) | (1 << SyncRecord.SLEEP), before);
            for(String metric:metrics) assertEquals(Set.of(HealthSyncConfig.ACTIVITY, HealthSyncConfig.HEART, HealthSyncConfig.SLEEP).contains(metric), HealthSyncConfig.option(preferences(enabled),metric,false));
            enabled.add(HealthSyncConfig.NATIVE_PANEL);
            assertEquals("Mask "+bits,before,HealthSyncConfig.mask(preferences(enabled)));
        }
    }
    @Test public void extraMetricsNeedFreshConsentAndStopOnRevocation() {
        Set<String> keys = new HashSet<>(Set.of(HealthSyncConfig.ENABLED, HealthSyncConfig.AUTO));
        var prefs = preferences(keys);
        assertEquals(HealthSyncConfig.BASIC, HealthSyncConfig.mask(prefs));
        keys.add(HealthSyncConfig.MANUAL_OXYGEN);
        assertEquals(HealthSyncConfig.BASIC | (1 << SyncRecord.OXYGEN), HealthSyncConfig.mask(prefs));
        keys.add(HealthSyncConfig.MANUAL_STRESS);
        assertEquals(HealthSyncConfig.BASIC, HealthSyncConfig.automaticMask(prefs));
        keys.add(HealthSyncConfig.AUTO_STRESS);
        assertEquals(HealthSyncConfig.BASIC | 1 << SyncRecord.STRESS, HealthSyncConfig.automaticMask(prefs));
        keys.add(HealthSyncConfig.AUTO_OXYGEN);
        assertEquals(HealthSyncConfig.mask(prefs), HealthSyncConfig.automaticMask(prefs));
        HealthSyncConfig.requireEnabled(prefs, 1 << SyncRecord.STRESS);
        keys.remove(HealthSyncConfig.MANUAL_STRESS);
        assertEquals(HealthSyncConfig.BASIC | 1 << SyncRecord.OXYGEN, HealthSyncConfig.automaticMask(prefs));
        assertThrows(IllegalStateException.class, () -> HealthSyncConfig.requireEnabled(prefs, 1 << SyncRecord.STRESS));
        keys.remove(HealthSyncConfig.ENABLED);
        assertEquals(0, HealthSyncConfig.mask(prefs));
    }
    @Test public void theNextWriteChecksTheMasterSwitch() throws Exception {
        Set<String> enabled = new HashSet<>(List.of(HealthSyncConfig.ENABLED, HealthSyncConfig.HRV, HealthSyncConfig.HEART));
        var prefs = preferences(enabled);
        HealthSyncConfig.requireEnabled(prefs, 1 << SyncRecord.HEART);
        enabled.remove(HealthSyncConfig.ENABLED);
        assertThrows(IllegalStateException.class, () -> HealthSyncConfig.requireEnabled(prefs, 1 << SyncRecord.HEART));
    }
    @Test public void legacyGrantsDoNotExpandAndCloudIsIndependent() {
        var old = preferences(Set.of("health_sync_enabled",HealthSyncConfig.HEART,HealthSyncConfig.CLOUD));
        assertEquals(0,HealthSyncConfig.mask(old));
        assertFalse(HealthSyncConfig.option(old,HealthSyncConfig.HEART,false));
        var active = preferences(Set.of(HealthSyncConfig.ENABLED));
        assertFalse(HealthSyncConfig.option(old, HealthSyncConfig.CLOUD, true));
        assertEquals(0, HealthSyncConfig.mask(preferences(Set.of("health_sync_all_enabled"))));
        assertThrows(IllegalStateException.class, () -> HealthSyncConfig.requireEnabled(active, 1 << SyncRecord.HRV));
        assertFalse(HealthSyncConfig.option(active,HealthSyncConfig.CLOUD,false));
        assertThrows(IllegalStateException.class, () -> HealthSyncConfig.requireEnabled(active, 1<<31));
    }
}
