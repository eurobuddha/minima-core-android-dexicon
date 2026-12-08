package com.eurobuddha.dexicon.doors;

import static org.junit.Assert.*;

import com.eurobuddha.atomix.swap.MinimaHtlc;
import com.eurobuddha.atomix.swap.Order;

import org.junit.Test;

import java.util.Arrays;

/** AtomiX 0.2.50-0.2.55 host rules as Dexicon's DoorHost carries them — the twins of AtomiX's SweepSummaryTest and
 *  KeepAliveCadenceTest, which drive AtomiX's own MainActivity and so are not vendored. */
public class DoorHostSweepTest {
    static final String HASH = "0x" + "ab".repeat(32);

    @Test public void everyPartIsNamedAndAFailedPartIsOnlyItsOwnLine() {
        assertEquals("Sweep finished — 2 of 3 parts sent.\n"
                        + "Part 1 of 3 (5 MxUSD): locked, swap " + HASH + "\n"
                        + "Part 2 of 3 (7 MxUSD): not sent: This swap needs about 0.001 more ETH for gas.\n"
                        + "Part 3 of 3 (9 MxUSD): locked, swap " + HASH,
                DoorHost.sweepSummary(Arrays.asList("Part 1 of 3 (5 MxUSD): locked, swap " + HASH,
                        "Part 2 of 3 (7 MxUSD): not sent: This swap needs about 0.001 more ETH for gas.",
                        "Part 3 of 3 (9 MxUSD): locked, swap " + HASH), true, false));
        // a part that MAY have locked is not counted as locked
        assertEquals("Sweep finished — 1 of 2 parts locked.\nPart 1 of 2 (5 MxUSD): MAY have locked (x): its swap card stays open"
                        + " until the lock is found or refunded\nPart 2 of 2 (5 MxUSD): locked, swap " + HASH,
                DoorHost.sweepSummary(Arrays.asList("Part 1 of 2 (5 MxUSD): MAY have locked (x): its swap card stays open until"
                        + " the lock is found or refunded", "Part 2 of 2 (5 MxUSD): locked, swap " + HASH), true, true));
        assertEquals("Sweeping — 0 of 1 parts locked so far…\nPart 1 of 1 (5 MxUSD): waiting for change to become spendable",
                DoorHost.sweepSummary(Arrays.asList("Part 1 of 1 (5 MxUSD): waiting for change to become spendable"), false, true));
    }

    /** AtomiX 0.2.73: a buy part locks only once its maker was told first, so its "locked" line is a whole part; a part
     *  that could not be told was never locked and alerts the take. */
    @Test public void onlyEveryPartLockedEndsTheTakeWithoutAnAlert() {
        assertFalse(DoorHost.anyPartShort(Arrays.asList("Part 1 of 1 (5 MxUSD): locked, swap " + HASH + " (its maker was told first)")));
        assertTrue(DoorHost.anyPartShort(Arrays.asList("Part 1 of 2 (5 MxUSD): locked, swap " + HASH,
                "Part 2 of 2 (5 MxUSD): not sent: its maker could not be told (no contact id for that maker)")));
        assertTrue(DoorHost.anyPartShort(Arrays.asList()));
    }

    /** The one gas check refused the worst-priced parts: the engine ran "Part k of 2", the take shows "of 3" with the
     *  refused part last, so a part never changes its number between the review and the result. */
    @Test public void partsTheGasCheckRefusedKeepTheirPlaceAndEveryLineCountsTheWholeSweep() {
        assertEquals(Arrays.asList("Part 1 of 3 (5 MINIMA): locked, swap " + HASH, "Part 2 of 3 (6 MINIMA): waiting",
                        "Part 3 of 3 (7 MINIMA): not sent: gas"),
                DoorHost.withRefused(Arrays.asList("Part 1 of 2 (5 MINIMA): locked, swap " + HASH, "Part 2 of 2 (6 MINIMA): waiting"),
                        3, Arrays.asList("Part 3 of 3 (7 MINIMA): not sent: gas")));
        assertEquals("nothing refused: the lines pass unchanged", Arrays.asList("Part 1 of 1 (5 MINIMA): x"),
                DoorHost.withRefused(Arrays.asList("Part 1 of 1 (5 MINIMA): x"), 1, Arrays.asList()));
    }

    /** The maker re-publishes inside its signed ka (900 s) — at 600 s — so takers never drop it; the OTC board keeps 30 min. */
    @Test public void theRepublishCadenceKeepsTheSignedPromise() {
        assertEquals(600_000L, DoorHost.REPUBLISH_INTERVAL_MS);
        assertEquals(Order.KEEPALIVE_SECS * 1000L - Order.REPUBLISH_EARLY_SECS * 1000L, DoorHost.REPUBLISH_INTERVAL_MS);
        assertEquals(12, DoorHost.REPUBLISH_INTERVAL_MS / 1000 / MinimaHtlc.MINIMA_BLOCK_TIME);
        assertEquals(24, Order.liveWindowBlocks(Order.KEEPALIVE_SECS));
        assertEquals(30 * 60_000L, DoorHost.OTC_REPUBLISH_INTERVAL_MS);
        assertEquals("✓ Order published — auto-refreshes every 10 min", DoorHost.publishedNote());
    }

    /** Under Doze the 15-min heartbeat alone runs the publish; it must find it due even after a 3-min publish. */
    @Test public void theDozeHeartbeatFindsTheRepublishDue() {
        assertTrue(Order.KEEPALIVE_SECS * 1000L - 180_000 >= DoorHost.REPUBLISH_INTERVAL_MS);
    }

    @Test public void thePublishResultSaysWhatTheMakeFloorLeftOut() {
        Order o = new Order();
        assertEquals("✓ Order updated", DoorHost.floorStatus(o, "✓ Order updated"));
        o.floorDropped = 2;   // and no liquidity left: it went out as the tombstone
        assertEquals("Nothing is published: every level is under $5, the smallest a market may show.", DoorHost.floorStatus(o, "✓ Order updated"));
    }
}
