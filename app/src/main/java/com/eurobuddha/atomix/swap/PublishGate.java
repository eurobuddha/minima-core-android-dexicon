// VENDORED VERBATIM from apks/atomix 0.2.75 app/src/main/java/com/eurobuddha/atomix/swap/PublishGate.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import android.os.SystemClock;

/**
 * Cross-host publish coordination. The Activity and the Service share one process (same convention as
 * {@code MainActivity.FOREGROUND}), so statics are the correct scope — and deliberately in-memory: no
 * publish survives a dead process, so neither should the guard.
 *
 * IN-FLIGHT GUARD — one publish per slot (order book / OTC board) at a time, with a timeout so a lost
 * node callback can never wedge the keep-alive.
 *
 * SUPERSEDE GENERATION — user actions (manual publish, edit, withdraw) and the peg-tombstone safety path
 * bump {@link #bumpGen()}. An AUTO publish captures {@link #gen()} before sending; if the generation has
 * moved by the time its onSent fires, the result is stale and must be dropped (no ok-stamp, no
 * {@code engine.setMyOrder}) — a stale auto result can never overwrite fresher user or safety intent.
 */
public final class PublishGate {

    public static final int ORDER = 0, OTC = 1;

    /** Longer than the worst publish pipeline: ladder coin read + balance read + the 180s txnpost write timeout. */
    private static final long TIMEOUT_MS = 5 * 60_000;

    private static final long[] since = new long[2];
    private static long gen = 0;

    private PublishGate() {}

    /** Claim the slot; false while another publish is in flight (and hasn't timed out). */
    public static synchronized boolean tryAcquire(int slot) {
        // MI-4: elapsedRealtime (monotonic) — a backwards wall-clock jump (NTP correction) under
        // System.currentTimeMillis() could make (now - since) negative, satisfying < TIMEOUT_MS and wedging the
        // slot until the skew passed; a forward jump could release it early and allow a duplicate publish.
        long now = SystemClock.elapsedRealtime();
        if (since[slot] != 0 && now - since[slot] < TIMEOUT_MS) return false;
        since[slot] = now;
        return true;
    }

    public static synchronized void release(int slot) { since[slot] = 0; }

    /** Capture before an AUTO publish; compare in its onSent — drop the result if it moved. */
    public static synchronized long gen() { return gen; }

    /** User/safety intent changed — every in-flight AUTO publish result is now stale. */
    public static synchronized void bumpGen() { gen++; }

    // ---- 0.2.56 (port of atomix-mds 0.1.88 offSent): a withdraw must be the newest thing on the book ----
    // After the user's withdraw the market stayed LIVE on the book, answered by nobody and withdrawn by nobody, when the
    // tombstone's own send failed: takers who locked on it waited for their timelock. owed = the market whose tombstone
    // must be sent again (null = none); both hosts' keep-alive sends it while the user's market is off (auto_publish
    // false). The donor's second case (an auto publish in flight landing after the withdraw) cannot happen here: the
    // book keeps the freshest order per signer BY ITS SIGNED ts, and an auto publish is signed before the user's withdraw
    // (one signed after it fails PublishGate's generation check and is never posted).
    private static com.eurobuddha.atomix.TradingContext owed = null;

    /** SwapOrderBook.publish's outcome. A tombstone that failed to send: owed. A tombstone on the wire, or a live order a
     *  current action published: settled. */
    static synchronized void noteSent(com.eurobuddha.atomix.TradingContext market, boolean live, boolean sent, boolean current) {
        if (!live && !sent) owed = market;
        else if (sent && (!live || current) && owed == market) owed = null;
    }
    /** A tombstone of {@code market} the keep-alive must still send (and clear on success). */
    public static synchronized boolean tombstoneOwed(com.eurobuddha.atomix.TradingContext market) { return market != null && owed == market; }
    static synchronized void resetOwedForTest() { owed = null; }
}
