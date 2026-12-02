package com.eurobuddha.dexicon;

import com.eurobuddha.atomix.swap.OtcDb;
import com.eurobuddha.atomix.swap.OtcOffer;
import com.eurobuddha.atomix.swap.SwapDb;
import com.eurobuddha.atomix.swap.SwapEngine;
import com.eurobuddha.dexicon.doors.DoorForwards;
import com.eurobuddha.dexicon.doors.DoorStatus;

import org.json.JSONObject;

import java.math.BigDecimal;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * BASIC's progress, as pure data (no Views): one {@link Journey} per trade with plain steps, what is happening now,
 * what to expect and what happens if it goes wrong. Built only from amounts, coin names and times — never an address,
 * a transaction id, a key or a block number (Advanced keeps every one of those, in full).
 */
final class BasicJourney {
    private BasicJourney() {}

    /** How a finished trade ended: green when done, calm grey when nothing was lost, red only when the user must act. */
    enum End { DONE, CALM, NEEDS_YOU }

    static final class Journey {
        String key = "", venue = "", title = "", line = "";
        List<String> steps = new ArrayList<>();
        /** The step under way (== steps.size() once all are done). */
        int at;
        String now = "", expect = "", safety = "";
        /** null while it runs. */
        End end;
        String endTitle = "", endBody = "";
        long ts;
        /** The user can act on it in Basic (an OTC deal on their move). */
        boolean yourMove;
        boolean running() { return end == null; }
        /** Every string a screen may show — the id-free guard in the test reads exactly these. */
        List<String> texts() {
            List<String> t = new ArrayList<>(Arrays.asList(title, line, now, expect, safety, endTitle, endBody));
            t.addAll(steps);
            return t;
        }
    }

    static String hhmm(long ms, TimeZone tz) {
        SimpleDateFormat f = new SimpleDateFormat("HH:mm", Locale.US);
        f.setTimeZone(tz);
        return f.format(new Date(ms));
    }

    /** A deadline as a local clock time: unix seconds as is; a block estimated at ~50 s each from now. */
    static String clock(SwapEngine.Deadlines d, long at, int block, long nowSec, TimeZone tz) {
        if (!d.blocks) return hhmm(at * 1000, tz);
        if (block <= 0) return "";
        return hhmm((nowSec + (at - block) * DoorStatus.SECS_PER_BLOCK) * 1000, tz);
    }

    // ---------------------------------------------------------------- ① AtomiX swaps I started

    static String atomixTitle(String sell, String buy) {
        if ("USDT".equals(sell) && "MxUSD".equals(buy)) return "Getting MxUSD with USDT";
        if ("MxUSD".equals(sell) && "USDT".equals(buy)) return "Cashing out MxUSD to USDT";
        if ("USDT".equals(sell)) return "Buying " + buy + " with USDT";
        if ("USDT".equals(buy)) return "Selling " + sell + " for USDT";
        return "Swapping " + sell + " for " + buy;
    }

    static Journey atomix(SwapDb.Swap s, List<SwapDb.Event> events, long nowSec, int block, TimeZone tz) {
        Journey j = new Journey();
        String sell = coin(s.sellToken), buy = coin(s.buyToken), st = s.status == null ? "" : s.status;
        String sellAmt = s.sellAmount + " " + sell, buyAmt = s.buyAmount + " " + buy;
        j.key = "x:" + s.hash; j.venue = "①"; j.ts = s.created;
        j.title = atomixTitle(sell, buy);
        j.line = sellAmt + " → " + (SwapDb.ST_COMPLETE.equals(st) ? "" : "about ") + buyAmt;
        String where = "USDT".equals(buy) ? "your Ethereum wallet" : "your wallet";
        j.steps.add("Your " + sellAmt + " is locked");
        j.steps.add("Waiting for the provider to lock your " + buyAmt);
        j.steps.add("Collecting your " + buy);
        j.steps.add("Done: " + buy + " in " + where);

        if (DoorStatus.neverLocked(s, events) != null) {
            j.end = End.CALM; j.at = 0;
            j.endTitle = "Didn't go through";
            j.endBody = "Nothing of your " + sellAmt + " was sent. Try again whenever you like.";
            return j;
        }
        if (SwapDb.ST_REFUNDED.equals(st)) {
            j.end = End.CALM; j.at = 1;
            j.endTitle = "Nothing was lost";
            j.endBody = "The provider didn't lock in time, so your " + sellAmt + " came back by itself. Try again whenever you like.";
            return j;
        }
        if (SwapDb.ST_COMPLETE.equals(st)) {
            j.end = End.DONE; j.at = j.steps.size();
            j.endTitle = buyAmt + " arrived";
            j.endBody = "It's in " + where + " now.";
            return j;
        }
        if (SwapDb.ST_ERROR.equals(st)) {
            j.end = End.NEEDS_YOU; j.at = 1;
            j.endTitle = "This swap stopped";
            j.endBody = "It needs a look. See what happened in Advanced.";
            return j;
        }
        boolean lockedBoth = SwapDb.ST_LOCKED.equals(st) || SwapDb.ST_CLAIMING.equals(st);
        if (lockedBoth) {
            j.at = 2;
            j.now = "Collecting it for you now.";
            j.expect = "About 2 minutes";
            j.safety = "Keep Dexicon's node running and it finishes this, app open or not.";
            return j;
        }
        // STARTED: my lock is out, waiting on the provider
        j.at = 1;
        SwapEngine.Deadlines d = SwapEngine.deadlines(s);
        long now = d == null ? 0 : d.blocks ? block : nowSec;
        boolean known = d != null && (!d.blocks || block > 0);
        String by = d == null ? "" : clock(d, d.respondBy, block, nowSec, tz), back = d == null ? "" : clock(d, d.refundAt, block, nowSec, tz);
        if (known && now >= d.refundAt) {
            j.now = "The provider didn't lock in time. Your " + sellAmt + " is on its way back.";
            j.expect = "Usually a few minutes";
            j.safety = "It returns by itself, app open or not.";
        } else if (known && now >= d.respondBy) {
            j.now = "The provider didn't lock in time.";
            j.expect = back.isEmpty() ? "Your " + sellAmt + " comes back by itself" : "Your " + sellAmt + " comes back by itself from " + back;
            j.safety = "Nothing is lost. It returns by itself, app open or not.";
        } else {
            j.now = "Waiting for the provider to lock.";
            j.expect = "Usually 2–5 minutes" + (by.isEmpty() ? "" : ". They have until " + by + ".");
            j.safety = "If the provider doesn't lock" + (by.isEmpty() ? " in time" : " by " + by) + ", your " + sellAmt + " comes back by itself"
                    + (back.isEmpty() ? "" : " from " + back) + ", app open or not.";
        }
        return j;
    }

    // ---------------------------------------------------------------- ③ Exchange trades (DexDb `activity` rows)

    static Journey exchange(JSONObject a, long chainBlock, long nowMs) {
        Journey j = new Journey();
        boolean buy = "buy".equals(a.optString("side"));
        String amt = a.optString("amount"), mx = a.optString("mxusd"), stage = a.optString("stage");
        j.key = "e:" + a.optString("id"); j.venue = "③"; j.ts = a.optLong("ts");
        j.title = (buy ? "Buying " : "Selling ") + amt + " MINIMA";
        j.line = mx.isEmpty() ? "" : (buy ? "For " : "For ") + mx + " MxUSD";
        j.steps.add("Your trade is sent");
        j.steps.add("The other side signs");
        j.steps.add("Settled on Minima");
        long depth = ActivityLog.depth(a, chainBlock);
        if (ActivityLog.failedTerminal(a) && !provenUntraded(a)) {   // a relay that said "failed" may still have passed the take on
            j.end = End.NEEDS_YOU; j.at = 1;
            j.endTitle = "Outcome not confirmed";
            j.endBody = "It may still go through. Check your balances before trying again, or see the details in Advanced.";
            return j;
        }
        if (ActivityLog.failedTerminal(a)) {
            j.end = End.CALM; j.at = 1;
            j.endTitle = "Didn't go through";
            j.endBody = "Nothing was traded. Your coins are still yours.";
            return j;
        }
        if (ActivityLog.fastDone(a, depth) || ActivityLog.confirmed(a, chainBlock)) {
            j.end = End.DONE; j.at = j.steps.size();
            j.endTitle = (buy ? "Bought " : "Sold ") + amt + " MINIMA";
            j.endBody = mx.isEmpty() ? "" : (buy ? "Paid " : "Got ") + mx + " MxUSD.";
            return j;
        }
        if (depth >= 0 || ActivityLog.COSIGNED.equals(stage) || ActivityLog.POSTED.equals(stage)) {
            j.at = 2; j.now = "Waiting for the next Minima block."; j.expect = "About 1 minute";
        } else if (ActivityLog.SENT.equals(stage)) {
            j.at = 1; j.now = "Waiting for the other side to sign."; j.expect = "Usually under a minute";
        } else {
            j.at = 0; j.now = "Preparing your trade."; j.expect = "A few seconds";
        }
        j.safety = "If the other side doesn't sign, nothing is traded and your coins stay yours.";
        return j;
    }

    /** Only these endings prove nothing was traded: the maker refused, or the take never left this phone. */
    static boolean provenUntraded(JSONObject a) {
        String st = a.optString("stage"), why = a.optString("reason");
        return ActivityLog.REFUSED.equals(st)
                || ActivityLog.FAILED.equals(st) && (why.startsWith("not sent") || why.startsWith("build failed") || why.startsWith("take failed"));
    }

    /** A resting ③ order: no steps, just how much has filled. */
    static Journey order(String side, String price, String amount, String remaining, long created) {
        Journey j = new Journey();
        boolean buy = "buy".equals(side);
        j.key = "o:" + side + price + amount + created; j.venue = "③"; j.ts = created;
        j.title = (buy ? "Buy order · " : "Sell order · ") + amount + " MINIMA at " + price;
        BigDecimal a = dec(amount), r = dec(remaining);
        int pct = a.signum() > 0 ? a.subtract(r).multiply(BigDecimal.valueOf(100)).divide(a, 0, java.math.RoundingMode.DOWN).intValue() : 0;
        j.line = pct <= 0 ? "Waiting for a match" : pct + "% filled";
        j.now = "Waiting for someone to " + (buy ? "sell" : "buy") + " at " + price + (buy ? " or less." : " or more.");
        j.expect = "When matched";
        j.safety = "You can cancel any time from ③ Exchange.";
        return j;
    }

    // ---------------------------------------------------------------- ② Pools (PandaPools' own receipts)

    /** {@code summary} is PandaPools' receipt line, e.g. "−49.85 MxUSD  ·  +1195.2 MINIMA". */
    static Journey pool(String summary, boolean failed, boolean confirmed, long ts) { return pool(summary, failed, false, confirmed, ts); }

    /** {@code unsure}: the node lost its reply, so the swap may or may not have gone through. */
    static Journey pool(String summary, boolean failed, boolean unsure, boolean confirmed, long ts) {
        return pool(summary, failed, unsure, confirmed ? POOL_CONFIRMS : -1, ts);
    }

    /** Confirmations a pool swap waits for (PandaPools' ActivityLog.CONFIRM_BLOCKS). */
    static final int POOL_CONFIRMS = com.eurobuddha.pandapools.ActivityLog.CONFIRM_BLOCKS;

    /** {@code depth}: the node's confirmations for the swap, -1 before it is seen on chain. Owner (2 Dec 2026): Basic shows them, 1 of 3 … 3 of 3. */
    static Journey pool(String summary, boolean failed, boolean unsure, int depth, long ts) {
        boolean confirmed = depth >= POOL_CONFIRMS;
        Journey j = new Journey();
        j.key = "p:" + ts; j.venue = "②"; j.ts = ts;
        String[] p = summary == null ? new String[0] : summary.split("·");
        String paid = p.length == 2 ? p[0].replace("−", "").replace("-", "").trim() : "", got = p.length == 2 ? p[1].replace("+", "").trim() : "";
        boolean buy = got.endsWith("MINIMA");
        j.title = paid.isEmpty() ? "Pool swap" : buy ? "Buying " + got : "Selling " + paid;
        j.line = paid.isEmpty() ? (summary == null ? "" : summary.trim()) : paid + " → " + got;
        j.steps.add("Your swap is sent");
        j.steps.add("Confirming on Minima");
        j.steps.add("Settled");
        if (failed) {
            j.end = End.CALM; j.at = 1;
            j.endTitle = "Didn't go through";
            j.endBody = "A pool moved before your swap landed. Nothing was spent" + (paid.isEmpty() ? "." : "; your " + paid.replaceAll("^[0-9.,]+ ", "") + " is still here.");
            return j;
        }
        if (unsure && !confirmed) {
            j.end = End.NEEDS_YOU; j.at = 1;
            j.endTitle = "Outcome not confirmed";
            j.endBody = "Your node didn't confirm this swap. Check your balances before trying again, or see the details in Advanced.";
            return j;
        }
        if (confirmed) {
            j.end = End.DONE; j.at = 3;
            j.endTitle = paid.isEmpty() ? "Swap done" : (buy ? "Bought " + got : "Sold " + paid);
            j.endBody = (paid.isEmpty() ? "" : (buy ? "Paid " + paid + ". " : "Got " + got + ". ")) + confirms(depth) + ".";
            return j;
        }
        j.at = depth >= 1 ? 2 : 1;
        j.now = confirms(depth) + (depth >= 1 ? "." : ". Waiting for the first block.");
        j.expect = depth >= 1 ? "About " + (POOL_CONFIRMS - depth) + " more block" + (POOL_CONFIRMS - depth == 1 ? "" : "s") : "About 1 minute";
        j.safety = "You get exactly the amount shown, or the swap doesn't happen and nothing is spent.";
        return j;
    }

    static String confirms(int depth) { return Math.min(Math.max(depth, 0), POOL_CONFIRMS) + " of " + POOL_CONFIRMS + " confirmations"; }

    /** The confirmations in PandaPools' own status line ("2 confirmations · on-chain"), -1 when it has none yet. */
    static int depthOf(String status) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\d+) confirmations? · on-chain").matcher(status == null ? "" : status);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    // ---------------------------------------------------------------- ① private deals (OTC)

    static Journey otc(OtcDb.Deal d, String coin) {
        Journey j = new Journey();
        boolean instig = OtcDb.ROLE_INSTIGATOR.equals(d.role);
        boolean buy = OtcOffer.LP_SELLS_MINIMA.equals(d.side) == instig;
        j.key = "d:" + d.ref; j.venue = "①"; j.ts = d.updated > 0 ? d.updated : d.created;
        j.title = (buy ? "Buy " : "Sell ") + d.amount + " " + coin + " at " + d.price + " USDT";
        j.line = "Private deal";
        j.steps.add("Offer agreed");
        j.steps.add("Settling as a swap");
        j.steps.add("Done");
        String st = d.status == null ? "" : d.status;
        if (OtcDb.ST_PROPOSED.equals(st) || OtcDb.ST_COUNTERED.equals(st)) {
            j.at = 0;
            j.yourMove = OtcDb.TURN_ME.equals(d.whoseTurn);
            j.now = j.yourMove ? "Your move: accept, counter or decline." : "Waiting for the provider's answer.";
            j.expect = j.yourMove ? "Open ① AtomiX › Private deals" : "Usually within a few minutes";
            j.safety = "Nothing moves until you both agree.";
        } else if (OtcDb.ST_AGREED.equals(st) || OtcDb.ST_EXECUTING.equals(st)) {
            j.at = 1;
            j.now = "Agreed. It's settling as a swap now; follow it below.";
            j.expect = "Usually 5–15 minutes";
            j.safety = "If the other side doesn't lock, your funds come back by themselves.";
        } else if (OtcDb.ST_COMPLETE.equals(st)) {
            j.end = End.DONE; j.at = 3;
            j.endTitle = (buy ? "Bought " : "Sold ") + d.amount + " " + coin;
            j.endBody = "Private deal at " + d.price + " USDT each.";
        } else {
            j.end = End.CALM; j.at = 0;
            j.endTitle = OtcDb.ST_REJECTED.equals(st) ? "Declined" : "Expired";
            j.endBody = "Nothing was traded.";
        }
        return j;
    }

    /** A coin's plain name; a token with no real name keeps its WHOLE id, so a look-alike can never pass for MxUSD. */
    static String coin(String token) {
        String l = DoorForwards.label(token);
        return l.isEmpty() ? "tokens" : l;
    }

    static BigDecimal dec(String s) {
        try { return new BigDecimal(s == null ? "0" : s.trim()); } catch (NumberFormatException e) { return BigDecimal.ZERO; }
    }
}
