// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/main/java/com/eurobuddha/atomix/BuySweep.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix;

import com.eurobuddha.atomix.swap.SwapEngine;

import java.util.ArrayList;
import java.util.List;

/**
 * A BUY sweep (0.2.73): every part is an independent swap, best price first (owner, 7 Dec 2026: "No part waits on
 * another part's confirmations, failures or refusals"). The starts are staggered: each part starts once the part before
 * it has had its notice post answered by the node (or ended before posting one) — one transaction build on the node at
 * a time, never a wait on a maker or a confirmation.
 *
 * Before 0.2.73 the parts ran one at a time and the first maker that could not be told stopped the sweep, because the
 * USDT locked BEFORE the maker was told. Now each part tells its maker first and locks only once that notice was
 * accepted ({@link SwapEngine#startErc20ToMinima(com.eurobuddha.atomix.swap.Order, String, String, String,
 * SwapEngine.TakeNotice, SwapEngine.StartCb)}): a part whose maker cannot be told locks nothing, so it never needs to stop
 * another. The host runs the one gas check (parts it does not cover are refused here before anything starts) and gives
 * each part its own MINIMA notice coin, then calls {@link #startAll}. UI thread only.
 */
final class BuySweep {

    interface Host {
        /** Start part {@code part} (0-based): MainActivity.startLeg, telling the maker before the lock. {@code posted}
         *  runs once the node answered that part's notice post (accepted or not). */
        void start(int part, Runnable posted, SwapEngine.StartCb cb);
        /** Every part's line, best price first; {@code finished} once every part has its outcome. */
        void report(List<String> lines, boolean finished);
    }

    private final List<String> heads;
    private final Host host;
    private final String[] line;
    private final boolean[] done;
    private boolean over;
    private int nextPart;   // the next part startAll's chain looks at

    /** {@code heads}: each part's "Part n of N (amount): " prefix. */
    BuySweep(List<String> heads, Host host) {
        this.heads = new ArrayList<>(heads); this.host = host;
        line = new String[heads.size()]; done = new boolean[heads.size()];
        for (int i = 0; i < line.length; i++) line[i] = "planning";
    }

    boolean over() { return over; }

    /** Before the start: part {@code part} is not sent ({@code why} says it all), nothing of it was reserved or locked. */
    void refuse(int part, String why) {
        if (over || done[part]) return;
        done[part] = true; line[part] = why;
        report();
    }

    /** Every part not yet answered shows {@code why} (the gas check, the notice-coin split). */
    void waiting(String why) {
        if (over) return;
        for (int i = 0; i < line.length; i++) if (!done[i]) line[i] = "waiting: " + why;
        report();
    }

    /** Start every part not refused, best price first, each once the one before it has posted its notice. */
    void startAll() {
        if (over) return;
        for (int i = 0; i < line.length; i++) if (!done[i]) line[i] = "queued: starts once the part before it has posted its notice";
        report();
        startNext();
    }

    private void startNext() {
        while (!over && nextPart < line.length && done[nextPart]) nextPart++;
        if (over || nextPart >= line.length) return;
        start(nextPart++);
    }

    /** The host's watchdog: parts that never answered are left to their swap cards; the sweep stops watching. */
    void stalled() {
        if (over) return;
        for (int i = 0; i < line.length; i++) if (!done[i]) {
            done[i] = true;
            line[i] = i >= nextPart ? "not sent: the sweep stopped before this part started, nothing was locked"
                    : "no answer yet — if it locked, its swap card shows it and it settles or refunds by itself";
        }
        report();
    }

    private void start(final int i) {
        final boolean[] recorded = {false};   // onPrepared: the row exists; a later error may follow a broadcast
        final boolean[] chained = {false};
        final Runnable posted = () -> { if (!chained[0]) { chained[0] = true; startNext(); } };
        line[i] = "telling its maker, then locking…";
        report();
        host.start(i, posted, new SwapEngine.StartCb() {
            @Override public boolean onPrepared(String hash) { recorded[0] = true; return true; }
            @Override public void ok(String hash) { answer(i, "locked, swap " + hash + " (its maker was told first)"); posted.run(); }
            @Override public void err(String m) {
                // A refusal before the row, or any "Not started, nothing was locked." (the maker could not be told, the
                // gas, the price moved) sent nothing. Anything else after the row MAY have broadcast the USDT lock.
                if (!recorded[0] || m != null && m.startsWith(SwapEngine.NOT_STARTED_PREFIX)) answer(i, "not sent: " + m);
                else answer(i, "MAY have been sent (" + m + "): its swap card stays open until the lock is found or refunded");
                posted.run();
            }
        });
    }

    private void answer(int i, String outcome) {
        if (over || done[i]) return;   // a late answer after the watchdog changes nothing
        done[i] = true; line[i] = outcome;
        report();
    }

    private void report() {
        boolean all = true;
        for (boolean d : done) all &= d;
        List<String> out = new ArrayList<>();
        for (int i = 0; i < line.length; i++) out.add(heads.get(i) + line[i]);
        if (all) over = true;
        host.report(out, all);
    }
}
