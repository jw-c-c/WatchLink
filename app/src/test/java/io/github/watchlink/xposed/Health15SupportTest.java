package io.github.watchlink.xposed;

import org.junit.Test;
import static org.junit.Assert.*;

public class Health15SupportTest {
    @Test public void onlyChargeReportsAndReadResponsesChangeState() {
        assertEquals(1, Health15Support.chargeValue(new byte[]{53,2,1,1,5,2,1,7,3,1,1}));
        assertEquals(0, Health15Support.chargeValue(new byte[]{53,2,1,1,3,2,1,7,3,4,0,0,0,0}));
        for (byte[] bad : new byte[][]{null, {1,8,1,1,5,2,1,7,3,1,1}, {53,2,1,1,1,2,1,7,3,1,1},
                {53,2,1,1,5,2,1,6,3,1,1}, {53,2,1,1,5,2,1,7,3,1,2},
                {53,2,1,1,5,2,1,7,3,1,1,3,1,0}, {53,2,1,1,5,2,1,7,3,1,1,127,1,1},
                {53,2,1,1,5,2,1,7,3,2,1}, {53,2,1,1,4,2,1,7}})
            assertEquals(-1, Health15Support.chargeValue(bad));
    }

    @Test public void voidReturnOrAnEqualButDifferentCommandIsNotSubmission() {
        Object command = new String("cmd");
        var witness = new HealthNotificationRemovalBridge.Handoff(command);
        assertFalse(witness.submitted(command));
        witness.observe("cmd");
        assertFalse(witness.submitted(command));
        witness.observe(command);
        assertTrue(witness.submitted(command));
        assertFalse(witness.submitted("cmd"));
    }
}
