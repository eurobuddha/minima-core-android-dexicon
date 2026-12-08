// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/BuySweepTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix;

import static org.junit.Assert.*;

import com.eurobuddha.atomix.swap.SwapEngine;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 0.2.73 (owner, 7 Dec 2026: "Every part of a sweep is an independent swap, started at once, best price first. No part
 *  waits on another part's confirmations, failures or refusals."): each part tells its maker before its own USDT locks
 *  (the engine), so one part's untold maker, refusal or error never stops another. The starts are staggered on the node
 *  post only (lead's decision h): the next part starts once the part before it has had its notice post answered. */
public class BuySweepTest {
    static final String H1 = "0x" + "a1".repeat(32), H2 = "0x" + "a2".repeat(32), H3 = "0x" + "a3".repeat(32);
    final List<SwapEngine.StartCb> cbs = new ArrayList<>();
    final List<Runnable> posted = new ArrayList<>();
    final List<Integer> startedParts = new ArrayList<>();
    List<String> lines; boolean finished; int reports;

    BuySweep sweep(int parts) {
        List<String> heads = new ArrayList<>();
        for (int k = 0; k < parts; k++) heads.add("Part " + (k + 1) + " of " + parts + " (5 MxUSD): ");
        return new BuySweep(heads, new BuySweep.Host() {
            public void start(int part, Runnable p, SwapEngine.StartCb cb) { startedParts.add(part); posted.add(p); cbs.add(cb); }
            public void report(List<String> l, boolean done) { lines = l; finished = done; reports++; }
        });
    }

    /** Lead's decision (h): part k+1 starts the moment part k's notice post is answered — never on a lock, a maker or a
     *  confirmation; all three run at once from then on. */
    @Test public void eachPartStartsOnceThePartBeforeItHasPostedItsNotice() {
        sweep(3).startAll();
        assertEquals("one transaction build on the node at a time", Arrays.asList(0), startedParts);
        assertEquals("Part 2 of 3 (5 MxUSD): queued: starts once the part before it has posted its notice", lines.get(1));
        posted.get(0).run();
        assertEquals("part 1's notice answered: part 2 starts, part 1 still unlocked", Arrays.asList(0, 1), startedParts);
        posted.get(0).run();
        assertEquals("a repeated signal starts nothing more", Arrays.asList(0, 1), startedParts);
        posted.get(1).run();
        assertEquals(Arrays.asList(0, 1, 2), startedParts);
        assertFalse(finished);
        for (String l : lines) assertTrue(l, l.endsWith("telling its maker, then locking…"));
        cbs.get(2).onPrepared(H3); cbs.get(2).ok(H3);   // answers in any order
        cbs.get(0).onPrepared(H1); cbs.get(0).ok(H1);
        assertFalse(finished);
        cbs.get(1).onPrepared(H2); cbs.get(1).ok(H2);
        assertTrue(finished);
        assertEquals(Arrays.asList(
                "Part 1 of 3 (5 MxUSD): locked, swap " + H1 + " (its maker was told first)",
                "Part 2 of 3 (5 MxUSD): locked, swap " + H2 + " (its maker was told first)",
                "Part 3 of 3 (5 MxUSD): locked, swap " + H3 + " (its maker was told first)"), lines);
    }

    /** The 0.2.54 rule ("a maker that could not be told stops the sweep") is gone: under notice-before-lock an untold maker
     *  means that part locked nothing, so the others go on. */
    @Test public void aMakerThatCouldNotBeToldLocksNothingAndStopsNoOtherPart() {
        sweep(3).startAll();
        cbs.get(0).onPrepared(H1);
        posted.get(0).run();   // its notice post was answered (refused)
        cbs.get(0).err("Not started, nothing was locked. The maker could not be told about this buy (send: Insufficient funds), so no USDT was locked.");
        assertFalse("the other parts are still running", finished);
        cbs.get(1).onPrepared(H2); cbs.get(1).ok(H2);   // an answer also lets the next part start
        cbs.get(2).onPrepared(H3); cbs.get(2).ok(H3);
        assertTrue(finished);
        assertEquals("Part 1 of 3 (5 MxUSD): not sent: Not started, nothing was locked. The maker could not be told about this"
                + " buy (send: Insufficient funds), so no USDT was locked.", lines.get(0));
        assertTrue(lines.get(1), lines.get(1).contains(": locked, swap " + H2));
        assertTrue(lines.get(2), lines.get(2).contains(": locked, swap " + H3));
    }

    @Test public void aRefusalBeforeTheRowIsNotSentAndStartsTheNextPart() {
        sweep(2).startAll();
        cbs.get(0).err("This swap needs about 0.001 more ETH for gas.");   // no onPrepared: nothing recorded or locked
        assertEquals("Part 1 of 2 (5 MxUSD): not sent: This swap needs about 0.001 more ETH for gas.", lines.get(0));
        assertEquals("a part that ends before its notice never holds up the next", Arrays.asList(0, 1), startedParts);
        assertFalse(finished);
        cbs.get(1).onPrepared(H2); cbs.get(1).ok(H2);
        assertTrue(finished);
    }

    /** An error AFTER the row and NOT a "nothing was locked" refusal: newContract may have broadcast. Said so — and the
     *  other parts are not stopped. */
    @Test public void anErrorAfterTheRowMayHaveBeenSentAndStopsNothing() {
        sweep(2).startAll();
        assertTrue(cbs.get(0).onPrepared(H1));
        posted.get(0).run();
        cbs.get(0).err("read timed out");
        assertEquals("Part 1 of 2 (5 MxUSD): MAY have been sent (read timed out): its swap card stays open until the lock is found or refunded", lines.get(0));
        assertFalse(finished);
        cbs.get(1).onPrepared(H2); cbs.get(1).ok(H2);
        assertTrue(finished);
    }

    /** The gas check refuses the worst-priced parts before anything starts; only the covered ones start. */
    @Test public void partsTheGasDoesNotCoverAreRefusedBeforeAnyStart() {
        BuySweep s = sweep(3);
        s.refuse(2, "not sent, nothing was locked: the Ethereum wallet's ETH covers the gas of 2 of 3 parts");
        s.startAll();
        posted.get(0).run(); posted.get(0).run();
        assertEquals(Arrays.asList(0, 1), startedParts);
        assertEquals("Part 3 of 3 (5 MxUSD): not sent, nothing was locked: the Ethereum wallet's ETH covers the gas of 2 of 3 parts", lines.get(2));
        posted.get(1).run();
        assertEquals("the refused part is never started", Arrays.asList(0, 1), startedParts);
        cbs.get(0).ok(H1); cbs.get(1).ok(H2);
        assertTrue(finished);
    }

    @Test public void allPartsRefusedFinishesWithoutStartingAny() {
        BuySweep s = sweep(2);
        s.refuse(0, "no gas"); s.refuse(1, "no gas");
        assertTrue(finished); assertTrue(s.over());
        s.startAll();
        assertTrue(startedParts.isEmpty());
    }

    @Test public void theWatchdogLeavesUnansweredPartsToTheirCardsAndLateAnswersChangeNothing() {
        BuySweep s = sweep(3);
        s.startAll();
        posted.get(0).run();
        cbs.get(0).onPrepared(H1); cbs.get(0).ok(H1);
        s.stalled();
        assertTrue(finished);
        assertEquals("Part 2 of 3 (5 MxUSD): no answer yet — if it locked, its swap card shows it and it settles or refunds by itself", lines.get(1));
        assertEquals("a part never started says so", "Part 3 of 3 (5 MxUSD): not sent: the sweep stopped before this part started, nothing was locked", lines.get(2));
        int before = reports;
        cbs.get(1).ok(H2);
        posted.get(1).run();
        assertEquals(before, reports);
        assertEquals("nothing starts after the sweep stopped", Arrays.asList(0, 1), startedParts);
    }

    @Test public void waitingShowsOnEveryOpenPart() {
        BuySweep s = sweep(2);
        s.refuse(1, "no gas");
        s.waiting("splitting MINIMA");
        assertEquals("Part 1 of 2 (5 MxUSD): waiting: splitting MINIMA", lines.get(0));
        assertEquals("Part 2 of 2 (5 MxUSD): no gas", lines.get(1));
    }
}
