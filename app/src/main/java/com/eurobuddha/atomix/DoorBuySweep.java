package com.eurobuddha.atomix;

import com.eurobuddha.atomix.swap.SwapEngine;

import java.util.List;

/**
 * DEXICON-OWNED SHIM (not vendored): the vendored {@link BuySweep} is package-private because AtomiX's own MainActivity
 * drives it from this package. Dexicon's host ({@code dexicon.doors.DoorHost}) lives elsewhere, so this opens exactly
 * BuySweep's surface to it and adds nothing: every rule (AtomiX 0.2.73: each part tells its maker BEFORE its USDT locks;
 * the next part starts once this part's notice post was answered; no part waits on another's maker or confirmations)
 * stays in AtomiX's bytes.
 */
public final class DoorBuySweep {

    /** {@link BuySweep.Host}. */
    public interface Host {
        /** Start part {@code part} (0-based), telling its maker before the lock; {@code posted} runs once the node answered
         *  that part's notice post. */
        void start(int part, Runnable posted, SwapEngine.StartCb cb);
        void report(List<String> lines, boolean finished);
    }

    private final BuySweep sweep;

    /** {@code heads}: each part's "Part n of N (amount): " prefix. */
    public DoorBuySweep(List<String> heads, Host host) {
        sweep = new BuySweep(heads, new BuySweep.Host() {
            @Override public void start(int part, Runnable posted, SwapEngine.StartCb cb) { host.start(part, posted, cb); }
            @Override public void report(List<String> lines, boolean finished) { host.report(lines, finished); }
        });
    }

    /** Every part has its outcome. */
    public boolean over() { return sweep.over(); }

    /** Before the start: part {@code part} is not sent, nothing of it locked ({@code why} says it all). */
    public void refuse(int part, String why) { sweep.refuse(part, why); }

    /** Every part not yet answered shows {@code why} (the gas check, the approval, the notice-coin split). */
    public void waiting(String why) { sweep.waiting(why); }

    /** Start the parts not refused, best price first, each once the part before it posted its notice. */
    public void startAll() { sweep.startAll(); }

    /** The host's watchdog: parts that never answered are left to their swap cards; the sweep stops watching. */
    public void stalled() { sweep.stalled(); }
}
