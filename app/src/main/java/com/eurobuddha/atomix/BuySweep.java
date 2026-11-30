// VENDORED VERBATIM from apks/atomix 0.2.55 app/src/main/java/com/eurobuddha/atomix/BuySweep.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix;

import com.eurobuddha.atomix.swap.SwapEngine;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A BUY sweep: one part at a time, best price first, each started once the part before it has locked its USDT AND told
 * its maker (the maker notice is a node auto-select MINIMA send that cannot be pinned, so two notices in flight could
 * pick one coin). A part refused before anything was recorded never stops the parts after it.
 *
 * ONE DELIBERATE EXCEPTION to "one part never stops the others" (0.2.54, fund protection, the MDS twin's 0.1.80 rule):
 * a part whose USDT locked (or may have) but whose maker was not told stops the sweep. The reason a notice fails is
 * almost always common to every part (a locked wallet, a refused send, a maker with no contact id), so each later part
 * would lock USDT no maker hears of and sit for the 2-hour refund. The later parts read "not started", nothing locked.
 * UI thread only, except {@link SwapEngine.StartCb#onPrepared}, which the engine calls from its io thread.
 */
final class BuySweep {

    /** A buy part's start callback that also hears whether its maker was told. */
    interface NoticeCb extends SwapEngine.StartCb {
        void told(String hash);
        void untold(String hash, String why);
    }

    interface Host {
        /** Start part {@code part} (0-based): MainActivity.startLeg, with the maker notice reported to {@code cb}. */
        void start(int part, NoticeCb cb);
        /** Every part's line so far, best price first; {@code finished} once the sweep is over. */
        void report(List<String> lines, boolean finished);
    }

    private final List<String> heads;
    private final Host host;
    private final List<String> lines = new ArrayList<>();   // final lines, one per part settled
    private String current;   // the running part's line, null when none runs
    private boolean over;

    /** {@code heads}: each part's "Part n of N (amount): " prefix. */
    BuySweep(List<String> heads, Host host) { this.heads = new ArrayList<>(heads); this.host = host; }

    void start() { next(); }

    boolean over() { return over; }

    /** The running part never answered (the host's watchdog): stop here; later parts were not sent. */
    void stalled() {
        if (over) return;
        String locked = current != null && current.startsWith("locked") ? current.substring(0, current.indexOf(", telling")) : null;
        lines.add(heads.get(lines.size()) + (locked != null ? locked + ", but its maker notice never answered" : "no answer")
                + " — stopped here; later parts were not sent");
        end();
    }

    private void next() {
        final int i = lines.size();
        if (i >= heads.size()) { end(); return; }
        current = "locking…";
        report();
        final AtomicBoolean recorded = new AtomicBoolean();   // onPrepared: the row exists, the lock may follow
        host.start(i, new NoticeCb() {
            @Override public boolean onPrepared(String hash) { recorded.set(true); return true; }
            @Override public void ok(String hash) {
                if (stale(i)) return;
                current = "locked, swap " + hash + ", telling its maker…";
                report();
            }
            @Override public void told(String hash) {
                if (stale(i)) return;
                settle("locked, swap " + hash);
                next();
            }
            @Override public void untold(String hash, String why) {
                if (stale(i)) return;
                stop("locked, but its maker could not be told (" + why + ") — swap " + hash + " refunds by itself after its timelock",
                        "the maker of part " + (i + 1) + " could not be told (" + why + "), so no further USDT was locked");
            }
            @Override public void err(String m) {
                if (stale(i)) return;
                if (!recorded.get()) { settle("not sent: " + m); next(); return; }   // refused before anything was recorded
                stop("MAY have been sent (" + m + "): its swap card stays open until the lock is found or refunded",
                        "part " + (i + 1) + " may have locked USDT its maker was never told of, so no further USDT was locked");
            }
        });
    }

    private boolean stale(int part) { return over || lines.size() != part; }

    private void settle(String line) { lines.add(heads.get(lines.size()) + line); current = null; }

    private void stop(String line, String laterWhy) {
        settle(line);
        while (lines.size() < heads.size()) lines.add(heads.get(lines.size()) + "not started: " + laterWhy);
        end();
    }

    private void end() { over = true; current = null; report(); }

    private void report() {
        List<String> out = new ArrayList<>(lines);
        if (current != null) out.add(heads.get(lines.size()) + current);
        host.report(out, over);
    }
}
