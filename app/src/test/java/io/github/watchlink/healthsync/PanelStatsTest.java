package io.github.watchlink.healthsync;

import java.time.*;
import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class PanelStatsTest {
    @Test public void scaleUsesOriginalSideAndRespectsNativeInsets() {
        assertEquals(180,PanelLayout.side(412,12,16,100));
        assertEquals(144,PanelLayout.side(412,12,16,80));
        assertEquals(184,PanelLayout.side(412,12,16,120));
        assertEquals(134,PanelLayout.side(312,12,16,120));
        assertEquals(0,PanelLayout.side(0,12,16,100));
        assertEquals(100,PanelLayout.scale(0));
        assertEquals(100,PanelLayout.scale(123));
    }
    @Test public void gridPreservesOrderAndIsolatesChart() {
        var defaults=PanelLayout.rows(null);
        assertEquals(List.of(2,2,2,1),defaults.stream().map(List::size).toList());
        var rows=PanelLayout.rows("heart,-oxygen,battery,steps,kcal,sleep,-stress");
        assertEquals(List.of(1,1,2,1),rows.stream().map(List::size).toList());
        assertEquals("battery",rows.get(1).get(0).key());
        assertEquals("heart",rows.get(0).get(0).key());
        assertTrue(PanelLayout.rows("-steps,-kcal,-sleep,-heart,-oxygen,-stress,-battery").isEmpty());
    }
    @Test public void signedInAccountOnlyAndNoDayDoubleCounting() {
        long now=Instant.parse("2026-01-01T17:00:00Z").toEpochMilli();
        var values=PanelStats.read((kind,sql,args)->{
            assertEquals("account",args[0]);
            assertTrue(sql.startsWith("SELECT "));
            assertTrue(sql.contains("ssoid=?"));
            if (sql.contains("DBSportDataStat")) {
                assertEquals("20260102",args[1]);
                assertTrue(sql.contains("ORDER BY sport_mode DESC"));
                return new long[]{1034,52100};
            }
            if (sql.contains("DBSleepDayStat")) return new long[]{now-5000,433};
            if (sql.contains("DBHeartRate")) return new long[]{now-2000,68};
            if (sql.contains("DBStressTable")) return new long[]{now,32};
            if (sql.contains("DBBloodOxygenSaturation")) return new long[]{now,98};
            throw new AssertionError(sql);
        },"account",Set.of("steps","kcal","sleep","heart","stress","oxygen"),now,ZoneId.of("Asia/Shanghai"));
        assertEquals("1034 步",values.get("steps"));
        assertEquals("52 千卡",values.get("kcal"));
        assertEquals("7 小时 13 分钟",values.get("sleep"));
        assertEquals("68 次/分",values.get("heart"));
        assertEquals("32 分",values.get("stress"));
        assertEquals("98%",values.get("oxygen"));
    }
    @Test public void hiddenCardsAreNotQueriedAndInvalidSamplesAreNotShown() {
        long now=1700000000000L;
        assertTrue(PanelStats.read((kind,sql,args)->{
            if (sql.contains("DBHeartRate")) return new long[]{now-9L*86400000,80};
            if (sql.contains("DBBloodOxygenSaturation")) return new long[]{now,101};
            throw new AssertionError(sql);
        },"account",Set.of("heart","oxygen"),now,ZoneOffset.UTC).isEmpty());
    }
    @Test public void orderAndVisibilitySurviveDuplicates() {
        assertTrue(PanelLayout.parse(null).stream().allMatch(PanelLayout::visible));
        var cards=PanelLayout.parse("battery,-steps,steps,obsolete");
        assertEquals(7,cards.size());
        assertEquals("battery",cards.get(0).encode());
        assertEquals("-steps",cards.get(1).encode());
    }
    @Test public void fallbackOnlyFillsMissingVisibleValuesAndKeepsSampleTimeTogether() {
        var ui=new HashMap<>(Map.of("heart","a","heartTime","t1"));
        PanelStats.fillMissing(ui,Map.of("heart","b","heartTime","t2","steps","c","oxygen","d","oxygenTime","t3"),
                Set.of("heart","oxygen"));
        assertEquals(Map.of("heart","a","heartTime","t1","oxygen","d","oxygenTime","t3"),ui);
    }
    @Test public void daemonProofIsBoundToRequestGrantAndAccount() throws Exception {
        String proof=PanelReadWire.proof("n","g","a");
        assertEquals(proof,PanelReadWire.proof("n","g","a"));
        assertNotEquals(proof,PanelReadWire.proof("n2","g","a"));
        assertNotEquals(proof,PanelReadWire.proof("n","g2","a"));
        assertNotEquals(proof,PanelReadWire.proof("n","g","a2"));
    }
}
