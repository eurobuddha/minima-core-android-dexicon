package com.eurobuddha.dexicon;

import static org.junit.Assert.*;

import org.junit.Test;

/** AtomiX 0.2.73 forced change (g), in Dexicon's own sweep dialog: it said "Parts run one at a time. If one can't start
 *  we stop", the opposite of what the sweep does. It now says what AtomiX's dialog says, for each direction. */
public class DoorsTabPolicyTextTest {
    @Test public void theSweepDialogDescribesTheParallelPolicy() {
        for (boolean sell : new boolean[] {true, false}) {
            String text = DoorsTab.sweepPolicy(sell);
            assertFalse(text, text.contains("one at a time"));
            assertFalse(text, text.contains("we stop"));
            assertTrue(text, text.contains("Every part is its own swap, best price first."));
            assertTrue(text, text.contains("none waits for another to settle"));
            assertTrue(text, text.contains("the others go on"));
        }
        assertTrue(DoorsTab.sweepPolicy(true).contains("locks as soon as the one before it has posted its lock"));
        assertTrue(DoorsTab.sweepPolicy(false).contains("tells its maker first and locks its USDT only once that notice is accepted"));
    }
}
