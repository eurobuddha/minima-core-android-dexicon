package com.eurobuddha.atomix;

import com.eurobuddha.atomix.swap.SwapEngine;

import java.util.List;

/**
 * DEXICON-OWNED SHIM (not vendored): the vendored {@link BuySweep} (AtomiX 0.2.54) is package-private because AtomiX's own
 * MainActivity drives it from this package. Dexicon's host ({@code dexicon.doors.DoorHost}) lives elsewhere, so this
 * opens exactly BuySweep's surface to it and adds nothing: every rule (one part at a time, the next part only once the
 * maker of the last one was TOLD, the sweep stops when a maker could not be told) stays in AtomiX's bytes.
 */
public final class DoorBuySweep {

    /** {@link BuySweep.NoticeCb}: a buy part's start callback that also hears whether its maker was told. */
    public interface Notice extends SwapEngine.StartCb {
        void told(String hash);
        void untold(String hash, String why);
    }

    /** {@link BuySweep.Host}. */
    public interface Host {
        void start(int part, Notice cb);
        void report(List<String> lines, boolean finished);
    }

    private final BuySweep sweep;

    /** {@code heads}: each part's "Part n of N (amount): " prefix. */
    public DoorBuySweep(List<String> heads, Host host) {
        sweep = new BuySweep(heads, new BuySweep.Host() {
            @Override public void start(int part, BuySweep.NoticeCb cb) {
                host.start(part, new Notice() {
                    @Override public boolean onPrepared(String hash) { return cb.onPrepared(hash); }
                    @Override public void ok(String hash) { cb.ok(hash); }
                    @Override public void err(String msg) { cb.err(msg); }
                    @Override public void told(String hash) { cb.told(hash); }
                    @Override public void untold(String hash, String why) { cb.untold(hash, why); }
                });
            }
            @Override public void report(List<String> lines, boolean finished) { host.report(lines, finished); }
        });
    }

    public void start() { sweep.start(); }

    /** The running part never answered (the host's watchdog): stop here; later parts were not sent. */
    public void stalled() { sweep.stalled(); }
}
