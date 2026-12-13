package io.github.watchlink.xposed;

import org.junit.Test;
import static org.junit.Assert.*;

public class WatchCurveTest {
    @Test public void boundedAndThinnedWithClockRollback() {
        long[] p=new long[0];
        for(int i=1;i<=500;i++) p=WatchCurve.append(p,i*60000L,i%100);
        assertEquals(240,p.length);
        assertSame(p,WatchCurve.append(p,500*60000L+1,0));
        assertSame(p,WatchCurve.append(p,501*60000L,-1));
        assertEquals(1,WatchCurve.append(p,1234,50).length);
    }
}
