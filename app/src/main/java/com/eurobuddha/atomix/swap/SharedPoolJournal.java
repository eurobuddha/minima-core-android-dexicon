package com.eurobuddha.atomix.swap;

import android.content.SharedPreferences;

import java.util.Collections;
import java.util.List;

/**
 * DEXICON-OWNED SHIM (not vendored): AtomiX 0.2.58+ {@code SharedPoolJournal} records shared-pool trades started from
 * AtomiX's own MainActivity, which Dexicon does not vendor, so Dexicon never has one. The vendored
 * {@link com.eurobuddha.atomix.Handover} names only {@link #unfinished}: here there is never an unfinished one.
 */
public final class SharedPoolJournal {
    private SharedPoolJournal() {}

    /** AtomiX's list of unfinished shared-pool trades: always empty in Dexicon, which never starts one. */
    public static List<String> unfinished(SharedPreferences preferences) { return Collections.emptyList(); }
}
