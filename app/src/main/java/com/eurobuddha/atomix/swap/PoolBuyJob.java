package com.eurobuddha.atomix.swap;

import android.content.SharedPreferences;

import java.util.Collections;
import java.util.List;

/**
 * DEXICON-OWNED SHIM (not vendored): AtomiX 0.2.58+ {@code PoolBuyJob} runs a pool buy started from AtomiX's own
 * MainActivity, which Dexicon does not vendor, so Dexicon never has one. The vendored {@link com.eurobuddha.atomix.Handover}
 * names only {@link #unfinished}: here there is never an unfinished one.
 */
public final class PoolBuyJob {
    private PoolBuyJob() {}

    /** AtomiX's list of unfinished pool buys: always empty in Dexicon, which never starts one. */
    public static List<String> unfinished(SharedPreferences prefs) { return Collections.emptyList(); }
}
