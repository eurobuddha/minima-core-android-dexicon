// VENDORED VERBATIM from apks/atomix 0.2.55 app/src/test/java/com/eurobuddha/atomix/BuySweepTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix;

import static org.junit.Assert.*;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 0.2.54 (review of 0.2.53): a buy sweep goes on to the next part only once the part before it TOLD its maker; a part
 *  whose USDT locked (or may have) but whose maker was not told stops the sweep, so no further USDT is locked for a
 *  maker who will never hear of it. A part refused before anything was recorded never stops the rest. */
public class BuySweepTest {
    static final String H1 = "0x" + "a1".repeat(32), H2 = "0x" + "a2".repeat(32);
    final List<BuySweep.NoticeCb> cbs = new ArrayList<>();
    List<String> lines; boolean finished; int reports;

    BuySweep sweep(int parts) {
        List<String> heads = new ArrayList<>();
        for (int k = 0; k < parts; k++) heads.add("Part " + (k + 1) + " of " + parts + " (5 MxUSD): ");
        BuySweep s = new BuySweep(heads, new BuySweep.Host() {
            public void start(int part, BuySweep.NoticeCb cb) { assertEquals("one at a time, in order", cbs.size(), part); cbs.add(cb); }
            public void report(List<String> l, boolean done) { lines = l; finished = done; reports++; }
        });
        s.start();
        return s;
    }

    @Test public void theNextPartStartsOnlyOnceTheMakerWasTold() {
        sweep(2);
        assertEquals(1, cbs.size());
        assertTrue(cbs.get(0).onPrepared(H1));
        cbs.get(0).ok(H1);
        assertEquals("locked is not enough: the notice has not gone out", 1, cbs.size());
        assertEquals("Part 1 of 2 (5 MxUSD): locked, swap " + H1 + ", telling its maker…", lines.get(0));
        cbs.get(0).told(H1);
        assertEquals(2, cbs.size());
        cbs.get(1).onPrepared(H2); cbs.get(1).ok(H2); cbs.get(1).told(H2);
        assertTrue(finished);
        assertEquals(Arrays.asList("Part 1 of 2 (5 MxUSD): locked, swap " + H1, "Part 2 of 2 (5 MxUSD): locked, swap " + H2), lines);
    }

    @Test public void aMakerThatCouldNotBeToldStopsTheSweep() {
        sweep(3);
        cbs.get(0).onPrepared(H1); cbs.get(0).ok(H1);
        cbs.get(0).untold(H1, "send: Insufficient funds");
        assertEquals("no further USDT was locked", 1, cbs.size());
        assertTrue(finished);
        assertEquals(Arrays.asList(
                "Part 1 of 3 (5 MxUSD): locked, but its maker could not be told (send: Insufficient funds) — swap " + H1
                        + " refunds by itself after its timelock",
                "Part 2 of 3 (5 MxUSD): not started: the maker of part 1 could not be told (send: Insufficient funds), so no further USDT was locked",
                "Part 3 of 3 (5 MxUSD): not started: the maker of part 1 could not be told (send: Insufficient funds), so no further USDT was locked"),
                lines);
        int before = reports;
        cbs.get(0).told(H1);   // a late answer changes nothing
        assertEquals(before, reports);
    }

    @Test public void aPartRefusedBeforeAnythingWasRecordedDoesNotStopTheRest() {
        sweep(2);
        cbs.get(0).err("This swap needs about 0.001 more ETH for gas.");   // no onPrepared: nothing recorded or locked
        assertEquals(2, cbs.size());
        assertEquals("Part 1 of 2 (5 MxUSD): not sent: This swap needs about 0.001 more ETH for gas.", lines.get(0));
        cbs.get(1).onPrepared(H2); cbs.get(1).ok(H2); cbs.get(1).told(H2);
        assertTrue(finished);
    }

    /** An error AFTER the row was recorded: newContract may have broadcast. Said so, and the sweep stops the same way. */
    @Test public void anErrorAfterTheRowWasRecordedMayHaveBeenSentAndStopsTheSweep() {
        sweep(2);
        assertTrue(cbs.get(0).onPrepared(H1));
        cbs.get(0).err("read timed out");
        assertEquals(1, cbs.size());
        assertTrue(finished);
        assertEquals(Arrays.asList(
                "Part 1 of 2 (5 MxUSD): MAY have been sent (read timed out): its swap card stays open until the lock is found or refunded",
                "Part 2 of 2 (5 MxUSD): not started: part 1 may have locked USDT its maker was never told of, so no further USDT was locked"),
                lines);
    }

    @Test public void aStalledPartStopsTheSweepSayingWhetherItLocked() {
        BuySweep s = sweep(2);
        s.stalled();
        assertTrue(finished);
        assertEquals(Arrays.asList("Part 1 of 2 (5 MxUSD): no answer — stopped here; later parts were not sent"), lines);
        cbs.clear();
        s = sweep(2);
        cbs.get(0).ok(H1);
        s.stalled();
        assertEquals("Part 1 of 2 (5 MxUSD): locked, swap " + H1 + ", but its maker notice never answered — stopped here;"
                + " later parts were not sent", lines.get(0));
        assertEquals(1, cbs.size());
    }
}
