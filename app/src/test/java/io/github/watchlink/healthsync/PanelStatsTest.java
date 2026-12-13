package io.github.watchlink.healthsync;

import java.time.*;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class PanelStatsTest {
    @Test public void mainSleepExcludesAwakeAndLaterNap() {
        var p=new Properties();
        var day=LocalDate.of(2026,1,1);
        long t=day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        PanelStats.merge(p,List.of(
                new SyncRecord(5,t,t+3600000,3,0,0,0,"UTC"),
                new SyncRecord(5,t+3600000,t+4200000,2,0,0,0,"UTC"),
                new SyncRecord(5,t+4200000,t+6000000,4,0,0,0,"UTC"),
                new SyncRecord(5,t+43200000,t+44400000,6,0,0,0,"UTC")),day);
        assertEquals("1 小时 30 分钟",PanelStats.format(p,HealthSyncConfig.BASIC,t+45000000).get("sleep"));
    }
    @Test public void orderAndVisibilitySurviveMissingAndDuplicateKeys() {
        assertTrue(PanelLayout.parse(null).stream().allMatch(PanelLayout::visible));
        var cards=PanelLayout.parse("battery,-steps,steps,obsolete");
        assertEquals(7,cards.size());
        assertEquals("battery",cards.get(0).encode());
        assertEquals("-steps",cards.get(1).encode());
    }
    @Test public void latestOnlyNoMinuteDoubleCountNoStaleDayOrRevokedData() {
        var p=new Properties();
        var date=LocalDate.of(2026,1,1);
        var zone=ZoneId.systemDefault();
        long time=date.atStartOfDay(zone).toInstant().toEpochMilli();
        PanelStats.merge(p,List.of(
            new SyncRecord(1,time,time+120000,350,240,12340,0,zone.getId()),
            new SyncRecord(12,time,time+60000,100,80,900,0,zone.getId()),
            new SyncRecord(3,time+300,time+301,97,0,0,3,zone.getId()),
            new SyncRecord(3,time+200,time+201,98,0,0,3,zone.getId())),date);
        var v=PanelStats.format(p,HealthSyncConfig.ALL,time+120000);
        assertEquals("350 步",v.get("steps"));
        assertEquals("12 千卡",v.get("kcal"));
        assertEquals("97%",v.get("oxygen"));
        assertTrue(PanelStats.format(p,HealthSyncConfig.BASIC,date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()).isEmpty());
    }
}
