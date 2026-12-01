// VENDORED VERBATIM from apks/atomix 0.2.57 app/src/main/java/com/eurobuddha/atomix/swap/OrderHistory.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import com.eurobuddha.atomix.TradingContext;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 0.2.56 — port of atomix-mds 0.1.83 / 0.1.84 (maker.js history, responder.js honour / roomFor). Incident 30 Nov 2026,
 * the owner's own pegged maker: a taker sold 4 x 5000 MINIMA into the bids of the order at block 2447553, locking at
 * 2447554/56/58/60, while the peg re-priced at 2447556 and 2447566; judged against its CURRENT order only, the maker never
 * answered two of them and they waited for their refund.
 *
 * <p>The maker's own orders REPLACED by another live order, newest first, at most {@link #HISTORY_MAX}, each with
 * {@code replacedAtBlock} = the chain tip known when the replacing publish STARTED, kept until replacedAtBlock +
 * {@link Order#HONOUR_GRACE_BLOCKS} + {@link Order#HONOUR_KEEP_BLOCKS}. The responder (SwapEngine) answers a lock that fits
 * no current level against one of them: a sell lock whose coin was created at most HONOUR_GRACE_BLOCKS after the
 * replace, a buy lock judged at a tip at most HONOUR_GRACE_BLOCKS after it. A replaced level is filled at most ONCE in
 * total (fills are kept per level price and hashlock, recorded while the order is current too).
 *
 * <p>Stopping means stop: the history is cleared by every tombstone publish (the user's withdraw or disable, the peg's
 * no-price withdraw, a currency switch), a publish that starts while the price is gated (a jump pending / the peg
 * outdated) or while halted, a halt seen by the responder, a market switch, and any responder pass whose current order
 * is not live. Every clear moves a generation; an order enters the history only if it was published in the current
 * generation and was answerable when it was replaced, so a stop never re-admits the order from before it.
 *
 * <p>Process-wide (static): the Activity and the Service engines publish and answer from one wallet. In memory: a
 * restart forgets it (nothing old is honoured after a restart).
 */
final class OrderHistory {
    static final int HISTORY_MAX = 12;

    static final class Entry {
        final Order order;
        final int replacedAtBlock;
        Entry(Order order, int replacedAtBlock) { this.order = order; this.replacedAtBlock = replacedAtBlock; }
    }

    /** What a publish saw when it started: the order it replaces and whether that one may become history. */
    static final class Pending {
        final Order prev; final int tip; final long gen; final boolean keep;
        Pending(Order prev, int tip, long gen, boolean keep) { this.prev = prev; this.tip = tip; this.gen = gen; this.keep = keep; }
    }

    private static final List<Entry> history = new ArrayList<>();
    private static long gen = 0;
    private static int tip = 0;
    private static Order published = null;
    private static long publishedGen = -1;
    // level key (market|side|price) → hashlock → amount filled. ponytail: bounded LRU of 512 levels, enough for 12 orders x
    // 12 levels many times over; an evicted key only forgets fills of a level long out of the history.
    private static final Map<String, Map<String, BigDecimal>> fills = new LinkedHashMap<String, Map<String, BigDecimal>>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Map<String, BigDecimal>> e) { return size() > 512; }
    };

    private OrderHistory() {}

    /** The MEXC price is outdated or a jump is pending: the responder answers nothing, and nothing old is kept. */
    private static boolean priceGated() { return PriceOracle.jumpPending() || PriceOracle.pegOutdated(); }

    static synchronized void clear() { history.clear(); gen++; }

    /** The chain tip as a responder pass last saw it. Drops every entry whose keep window is behind the tip. */
    static synchronized void noteTip(int block) {
        if (block <= 0) return;
        tip = block;
        history.removeIf(h -> h.replacedAtBlock + Order.HONOUR_GRACE_BLOCKS + Order.HONOUR_KEEP_BLOCKS < block);
    }

    /** SwapOrderBook.publish, before anything is signed. A tombstone, a gated price or a halt clears the history (a
     *  withdraw that fails to send still stops honouring). keep = the order being replaced was answerable right now. */
    static synchronized Pending publishing(Order next) {
        boolean live = next != null && next.hasLiquidity();
        if (!live || priceGated() || SwapEngine.halted()) clear();
        boolean keep = live && published != null && publishedGen == gen && tip > 0 && published.hasLiquidity()
                && published.market() == next.market() && published.market() == TradingContext.active();
        return new Pending(published, tip, gen, keep);
    }

    /** The publish went out. A live order replacing the previous live one (with a different ladder) puts it in the
     *  history, if it was answerable when this publish started and nothing cleared since; a tombstone forgets it. */
    static synchronized void published(Pending p, Order next) {
        if (next == null || !next.hasLiquidity()) { published = null; clear(); return; }
        if (p.prev != null && p.prev == published && p.keep && p.gen == gen && !p.prev.ladderSignature().equals(next.ladderSignature())) {
            history.add(0, new Entry(p.prev, p.tip));
            while (history.size() > HISTORY_MAX) history.remove(history.size() - 1);
        }
        published = next; publishedGen = p.gen;   // a clear while it was in flight leaves it in the old generation: never history
    }

    /** The replaced orders a lock may still be honoured against, newest first. Empty, and cleared, while halted or
     *  once the active market is not theirs. */
    static synchronized List<Entry> replaced() {
        TradingContext active = TradingContext.active();
        boolean other = false;
        for (Entry h : history) if (h.order.market() != active) other = true;
        if (other || SwapEngine.halted()) clear();
        return new ArrayList<>(history);
    }

    private static String levelKey(Order o, boolean bid, double price) { return o.market() + (bid ? "|b|" : "|a|") + price; }

    /** Does {@code amt} still fit the level ({@code bid}, {@code price}, {@code size}) of {@code o}, beside every OTHER lock
     *  already filled into a level at that price? Exact decimal. A lock re-judged every poll counts once (by hashlock). */
    static synchronized boolean roomFor(Order o, boolean bid, double price, double size, String hash, BigDecimal amt) {
        Map<String, BigDecimal> f = fills.get(levelKey(o, bid, price));
        BigDecimal sum = amt;
        String k = MinimaHtlc.normKey(hash);
        if (f != null) for (Map.Entry<String, BigDecimal> e : f.entrySet()) if (!e.getKey().equals(k)) sum = sum.add(e.getValue());
        return sum.compareTo(BigDecimal.valueOf(size)) <= 0;
    }

    /** Record that the lock {@code hash} takes {@code amt} from the level at {@code price} (idempotent per hashlock). */
    static synchronized void noteFill(Order o, boolean bid, double price, String hash, BigDecimal amt) {
        if (o == null || hash == null || amt == null) return;
        fills.computeIfAbsent(levelKey(o, bid, price), x -> new HashMap<>()).put(MinimaHtlc.normKey(hash), amt);
    }

    /** TEST SEAM: forget everything (history, fills, the last published order, the tip). */
    static synchronized void resetForTest() { history.clear(); fills.clear(); published = null; publishedGen = -1; tip = 0; gen++; }
    static synchronized List<Entry> entriesForTest() { return Collections.unmodifiableList(new ArrayList<>(history)); }
}
