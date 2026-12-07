package com.eurobuddha.dexicon;

import static org.junit.Assert.*;

import org.junit.Test;

/** AtomiX 0.2.73 review, finding 13 (low), in Dexicon's own sweep dialog: it said "Parts run one at a time. If one can't
 *  start we stop", the opposite of what the sweep does. It now says what AtomiX's dialog says. */
public class DoorsTabPolicyTextTest {
    @Test public void theSweepDialogStatesTheIndependentPartsPolicy() {
        String text = DoorsTab.SWEEP_POLICY_TEXT;
        assertFalse(text, text.contains("one at a time"));
        assertFalse(text, text.toLowerCase(java.util.Locale.ROOT).contains("we stop"));
        assertTrue(text, text.contains("All parts start at once, each on its own"));
        assertTrue(text, text.contains("the other parts go ahead"));
        assertTrue(text, text.contains("refunds automatically after its timelock"));
    }
}
