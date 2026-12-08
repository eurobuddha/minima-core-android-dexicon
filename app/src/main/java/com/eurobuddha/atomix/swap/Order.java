// VENDORED VERBATIM from apks/atomix 0.2.74 app/src/main/java/com/eurobuddha/atomix/swap/Order.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A standing swap offer broadcast to the order book. Carries the maker's identities (Minima HTLC key,
 * ETH receiving address, comms publicId for the sealed handshake) and their rates per token pair.
 * The maker signs the canonical JSON with their Ed25519 comms key; takers verify before trusting it.
 *
 * Since 0.9.0 a pair can carry a DEPTH LADDER — up to {@link #MAX_LEVELS} bid tranches and ask tranches,
 * each with its own price (USDT per mxUSDT) and amount (mxUSDT, the per-take cap). The legacy scalars
 * stay populated with the ladder's best prices so 0.8.x clients keep seeing a valid single-level quote
 * (their fromJson reads buy/sell/min via no-default optDouble — a missing key would be NaN and poison them).
 *
 * NAMING INVERSION (historical, wire-compatible — carry it everywhere): the scalar {@code buy} is the
 * ASK (maker SELLS mxUSDT, the higher price); {@code sell} is the BID (maker BUYS mxUSDT, the lower price).
 * The ladder lists use honest names: {@code asks} pairs with {@code buy}, {@code bids} pairs with {@code sell}.
 */
public final class Order {

    /** The single trading pair today. Shared by MainActivity + SwapService so config parsing has one home. */
    public static final String[] PAIR_TOKENS = {"USDT"};

    public static final String POOL_PAIR = "PandaPools-MINIMA-USDT-1";
    // A pool's advertised sizes are alternatives. Its firm quote uses a separate
    // initiator-funded handshake, so these levels never enter the legacy sweep.
    private Pair advertisedPool;
    private PoolReview.Snapshot signedPool;
    public PoolReview.Snapshot poolSnapshot() { return confirmedPool() == null ? null : signedPool; }

    public Pair confirmedPool() {
        if (advertisedPool == null || market != com.eurobuddha.atomix.TradingContext.MINIMA
                || minimaAvail != 0 || usdtAvail != 0 || hasLiquidity()
                || createdBlock < 0 || scanTip - createdBlock < 3 || !SwapOrderBook.liveAt(this, scanTip)
                || !minimaPublicKey.matches("0x[0-9a-fA-F]{64}") || !ethAddress.matches("0x[0-9a-fA-F]{40}")
                || !commsPublicId.matches("0x[0-9a-fA-F]{128}")
                || !("0x" + commsPublicId.substring(66)).equalsIgnoreCase(signerPk)) return null;
        return advertisedPool;
    }

    public static final int MAX_LEVELS = 6;   // max ladder tranches per side

    /** The owner's rule (30 Nov 2026, "1 dollar minimum execution, $5 minimum market"), in USDT. A book level worth
     *  less than {@link #MAKE_FLOOR_USD} is neither published by a maker nor shown to / routed to by a taker; a swap
     *  worth less than {@link #TAKE_MIN_USD} is neither started by a taker nor answered by a maker. "Worth" is the
     *  USDT side: Minima-side amount × price (USDT per coin), truncated to the 6-decimal USDT grain. */
    public static final java.math.BigDecimal MAKE_FLOOR_USD = new java.math.BigDecimal("5");
    public static final java.math.BigDecimal TAKE_MIN_USD = new java.math.BigDecimal("1");

    /** USDT worth of {@code amount} coins at {@code price} USDT per coin, truncated to 6 decimals (never rounded up).
     *  Anything non-finite or non-positive is worth 0. */
    public static java.math.BigDecimal usdWorth(double amount, double price) {
        if (!validPos(amount) || !validPos(price)) return java.math.BigDecimal.ZERO.setScale(6);
        return java.math.BigDecimal.valueOf(amount).multiply(java.math.BigDecimal.valueOf(price)).setScale(6, java.math.RoundingMode.DOWN);
    }
    /** A USDT amount string (the USDT leg of a swap) truncated to 6 decimals; unparseable or negative is 0. */
    public static java.math.BigDecimal usdWorth(String usdt) {
        try {
            java.math.BigDecimal v = new java.math.BigDecimal(usdt.trim());
            return v.signum() > 0 ? v.setScale(6, java.math.RoundingMode.DOWN) : java.math.BigDecimal.ZERO.setScale(6);
        } catch (RuntimeException invalid) { return java.math.BigDecimal.ZERO.setScale(6); }
    }
    /** "$" text for a worth: exact to 6 decimals, trailing zeros stripped ("0.7", "4.999999", "0"). */
    public static String usdText(java.math.BigDecimal worth) {
        java.math.BigDecimal w = worth == null ? java.math.BigDecimal.ZERO : worth.setScale(6, java.math.RoundingMode.DOWN);
        return w.signum() == 0 ? "0" : w.stripTrailingZeros().toPlainString();
    }
    public static boolean underMakeFloor(double amount, double price) { return usdWorth(amount, price).compareTo(MAKE_FLOOR_USD) < 0; }
    /** Null when a swap whose USDT leg is {@code usdt} meets the take minimum; otherwise the reason, as both the taker
     *  start gate and the maker's decline state it: "the smallest swap is $1; this one is worth $X." */
    public static String takeTooSmall(java.math.BigDecimal usdt) {
        java.math.BigDecimal w = usdt == null ? java.math.BigDecimal.ZERO : usdt.setScale(6, java.math.RoundingMode.DOWN);
        if (w.compareTo(TAKE_MIN_USD) >= 0) return null;
        return "the smallest swap is $" + usdText(TAKE_MIN_USD) + "; this one is worth $" + usdText(w) + ".";
    }
    /** The taker's start refusal (before anything is reserved, recorded or locked), or null when the swap is big enough. */
    public static String takeStartError(String usdt) {
        String why = takeTooSmall(usdWorth(usdt));
        return why == null ? null : "Not started, nothing was locked. T" + why.substring(1);
    }
    /** The maker screen's plain statement of what the floor left out; null when nothing was. */
    public static String floorNote(int dropped, boolean nothingLeft) {
        if (nothingLeft) return "Nothing is published: every level is under $" + usdText(MAKE_FLOOR_USD) + ", the smallest a market may show.";
        if (dropped <= 0) return null;
        return dropped + (dropped == 1 ? " level" : " levels") + " under $" + usdText(MAKE_FLOOR_USD) + (dropped == 1 ? " is" : " are") + " not published.";
    }

    /** The stale-maker rule (owner, 30 Nov 2026: "fix the stale maker problem" — a maker gone at block 2447118 was taken at
     *  2447190, 72 blocks later, and the taker's lock sat until its refund). A maker promises in its signed order how often
     *  it re-publishes: {@code ka}, in seconds. This app promises, and keeps, {@link #KEEPALIVE_SECS}. A taker counts an
     *  order live only while the coin carrying it is at most {@link #liveWindowBlocks} blocks old at the scan's chain tip:
     *  ceil(ka / block time) + {@link #FRESH_GRACE_BLOCKS}. No {@code ka}, or one outside {@link #KEEPALIVE_MIN_SECS}..
     *  {@link #KEEPALIVE_MAX_SECS}, is the legacy 30-min cadence with its own grace, {@link #LEGACY_FRESH_GRACE_BLOCKS}:
     *  900 s → 24 blocks, a valid ka of 1800 s → 42 blocks, legacy → 60 blocks.
     *  Freshness is judged in blocks, never by the maker's {@code ts} (device clocks drift; blocks do not). */
    public static final int KEEPALIVE_SECS = 900;
    public static final int LEGACY_KEEPALIVE_SECS = 1800;
    public static final int KEEPALIVE_MIN_SECS = 300, KEEPALIVE_MAX_SECS = 1800;
    public static final int FRESH_GRACE_BLOCKS = 6;
    /** 0.2.54 (review of 0.2.53): a maker with no {@code ka} promised nothing exact — a dozing legacy Android maker was
     *  measured re-publishing about every 45 min (~54 blocks), past the 42 blocks one shared grace of 6 gave it, so it
     *  blinked out of every book between publishes. 24 blocks of grace make its window 60 blocks (50 min), still inside
     *  {@link SwapOrderBook#SCAN_DEPTH} (72). The MDS twin carries the same number (lib/order.js LEGACY_FRESH_GRACE_BLOCKS). */
    public static final int LEGACY_FRESH_GRACE_BLOCKS = 24;
    /** A maker re-publishes this much BEFORE its promise runs out (every 600 s against ka 900), so a healthy maker's
     *  newest coin is normally ~12 blocks old against its 24-block window and never blinks out between publishes. */
    public static final int REPUBLISH_EARLY_SECS = 300;

    /** 0.2.56 (port of atomix-mds 0.1.83, incident 30 Nov 2026 on the owner's own pegged maker): a taker sold 4 x 5000
     *  MINIMA into the bids of the order at block 2447553; the peg re-priced at 2447556 and 2447566 and the maker judged
     *  each lock against its CURRENT order only, so two locks priced on the replaced bids were never answered. A maker now
     *  also honours a lock priced on one of its own orders REPLACED by another live order (never one it withdrew) when the
     *  lock's coin was created at most this many blocks after the replacing publish started (OrderHistory). */
    public static final int HONOUR_GRACE_BLOCKS = 12;
    /** 0.2.56 (port of atomix-mds 0.1.84, item 9): a replaced order is KEPT this many blocks after its grace, so a SELL lock
     *  created inside the grace is still answered when the maker is slow; the CP_BLOCKS_CHECK timelock gate is then the
     *  only "too late" rule. A BUY lock is judged at the tip (tip <= replacedAtBlock + HONOUR_GRACE_BLOCKS). */
    public static final int HONOUR_KEEP_BLOCKS = 60;
    /** 0.2.56 (port of atomix-mds 0.1.83): every PUBLISHED level price is a clean decimal of at most this many places (a
     *  pegged ladder computed 0.0029105999999999997 for 0.0029106, so a lock priced on one order missed the next by noise). */
    public static final int PRICE_DP = 10;

    /** A price as the nearest decimal of at most {@link #PRICE_DP} places (moves it by at most 5e-11; ties away from
     *  zero, as JavaScript's toFixed does on the exact binary value). A price that would round to 0, or is not a
     *  positive finite number, is left as it is. Prices only, never an amount. */
    public static double cleanPrice(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v) || !(v > 0)) return v;
        double r = new java.math.BigDecimal(v).setScale(PRICE_DP, java.math.RoundingMode.HALF_UP).doubleValue();
        return r > 0 ? r : v;
    }

    /** Clean every level price and the best-price scalars in place (publish side only: SwapOrderBook.publish and the
     *  peg's saved ladder), so the signed JSON, a taker's quote and this maker's accept gate read the same number.
     *  Never applied to an order read from the book: a taker must price exactly what its maker signed. */
    public Order cleanPrices() {
        for (Pair p : pairs.values()) {
            for (Level l : p.bids) l.price = cleanPrice(l.price);
            for (Level l : p.asks) l.price = cleanPrice(l.price);
            p.buy = cleanPrice(p.buy); p.sell = cleanPrice(p.sell);
        }
        return this;
    }

    /** The ladder this order offers, as one string (market, every pair's enable / min / scalars / levels). Two published
     *  orders with the same signature are the same offer (a keep-alive that changed nothing). */
    String ladderSignature() {
        StringBuilder sb = new StringBuilder(String.valueOf(market));
        for (Map.Entry<String, Pair> e : new java.util.TreeMap<>(pairs).entrySet()) {
            Pair p = e.getValue();
            sb.append('|').append(e.getKey()).append(':').append(p.enable).append(':').append(p.min)
              .append(':').append(p.buy).append(':').append(p.sell).append(":b");
            for (Level l : p.bids) sb.append(',').append(l.price).append('x').append(l.amount);
            sb.append(":a");
            for (Level l : p.asks) sb.append(',').append(l.price).append('x').append(l.amount);
        }
        return sb.toString();
    }

    /** The window, in blocks, in which an order promising {@code ka} seconds is live. */
    public static int liveWindowBlocks(int ka) {
        boolean promised = ka >= KEEPALIVE_MIN_SECS && ka <= KEEPALIVE_MAX_SECS;
        int secs = promised ? ka : LEGACY_KEEPALIVE_SECS;
        int block = MinimaHtlc.MINIMA_BLOCK_TIME;
        return (secs + block - 1) / block + (promised ? FRESH_GRACE_BLOCKS : LEGACY_FRESH_GRACE_BLOCKS);
    }

    /** {@code ka} on the wire: the maker's re-publish promise in seconds; 0 = absent (every maker before 0.2.51). */
    public int keepAliveSecs;
    /** Receive side, not signed: the block of the coin that carried this order (-1 = undated, never live) and the chain
     *  tip the book scan read it at (-1 = not from a scan). Set by {@code SwapOrderBook} only. */
    public long createdBlock = -1, scanTip = -1;
    /** Whole minutes between the order's coin and the scan's tip (blocks × block time, truncated); -1 if undated. */
    public long seenMinutesAgo() {
        if (createdBlock < 0 || scanTip < 0) return -1;
        return Math.max(0, scanTip - createdBlock) * MinimaHtlc.MINIMA_BLOCK_TIME / 60;
    }

    /** Levels {@link #dropUnderFloor()} has removed from THIS order object (not serialized; the maker screen reads it). */
    public int floorDropped;

    public String minimaPublicKey;   // maker's Minima public key (the HTLC counterparty field)
    public String ethAddress;        // maker's ETH receiving address
    public String commsPublicId;     // 0x + boxPk + signPk — used to seal the handshake to the maker
    public long ts;                  // maker's timestamp (ms) — freshest order per signer wins
    public double minimaAvail;       // maker's available mxUSDT at publish time (liquidity, ask side)
    public double usdtAvail;         // maker's available USDT at publish time (liquidity, bid side)
    /** HTLC v1.3 (review 7 Nov): this maker answers USDT-paid takes (its asks) only with a v1.3 lock, for v1.3 takers.
     *  On the wire the ask-side balance then travels as {@code bal.m13} and {@code bal.m} is 0, so an older client — which
     *  shows nothing on a side with no advertised funds — never offers a take this maker would decline. */
    public boolean asksNeedHtlc13;
    public final Map<String, Pair> pairs = new LinkedHashMap<>();   // "USDT" -> rate

    // Local creation/scan market. Peer JSON cannot choose this attribution.
    com.eurobuddha.atomix.TradingContext market = com.eurobuddha.atomix.TradingContext.active();
    public com.eurobuddha.atomix.TradingContext market() { return market; }

    // set on receive (not part of the signed payload)
    public String signerPk;          // 0x + Ed25519 pk recovered from the coin (verified signer)
    public String coinid;            // source coin id (dedup / expiry)

    /** One ladder tranche: a price and the maximum mxUSDT a single take may fill at it. */
    public static final class Level {
        public double price;    // USDT per mxUSDT
        public double amount;   // mxUSDT at this level (per-take cap)
        public Level() {}
        public Level(double price, double amount) { this.price = price; this.amount = amount; }
    }

    public static final class Pair {
        public boolean enable;
        public double buy;     // legacy scalar = ASK: price where the maker SELLS mxUSDT (higher)
        public double sell;    // legacy scalar = BID: price where the maker BUYS mxUSDT (lower)
        public double min;     // minimum mxUSDT per trade (global, applies to every level)
        public final List<Level> bids = new ArrayList<>();   // maker BUYS mxUSDT — sorted price DESC (best first)
        public final List<Level> asks = new ArrayList<>();   // maker SELLS mxUSDT — sorted price ASC (best first)
        public Pair() {}
        public Pair(boolean enable, double buy, double sell, double min) {
            this.enable = enable; this.buy = buy; this.sell = sell; this.min = min;
        }
    }

    private static boolean validPos(double d) { return !Double.isNaN(d) && !Double.isInfinite(d) && d > 0; }

    /**
     * THE single normalizer — called after every parse and before every serialize so the ladder is
     * always: valid levels only (finite, >0 price and amount), at most MAX_LEVELS per side, bids sorted
     * price-DESC / asks price-ASC (best first), and the legacy scalars derived from the best levels.
     * A side with NO ladder levels leaves its scalar UNTOUCHED (legacy single-price behaviour; 0 = side off),
     * so a no-op Save on a pre-ladder config changes nothing.
     */
    public static void sanitize(Pair p) {
        if (p == null) return;
        norm(p.bids, true);
        norm(p.asks, false);
        if (!p.bids.isEmpty()) p.sell = p.bids.get(0).price;   // best (highest) bid
        if (!p.asks.isEmpty()) p.buy = p.asks.get(0).price;    // best (lowest) ask
        if (Double.isNaN(p.buy) || Double.isInfinite(p.buy)) p.buy = 0;
        if (Double.isNaN(p.sell) || Double.isInfinite(p.sell)) p.sell = 0;
        if (Double.isNaN(p.min) || Double.isInfinite(p.min)) p.min = 0;
    }

    private static void norm(List<Level> levels, boolean desc) {
        for (Iterator<Level> it = levels.iterator(); it.hasNext(); ) {
            Level l = it.next();
            if (l == null || !validPos(l.price) || !validPos(l.amount)) it.remove();
        }
        Collections.sort(levels, (a, b) -> desc ? Double.compare(b.price, a.price) : Double.compare(a.price, b.price));
        while (levels.size() > MAX_LEVELS) levels.remove(levels.size() - 1);
    }

    /** Crossed market: best bid at-or-above best ask (maker would sell cheaper than they buy). Warn-only. */
    public static boolean crossed(Pair p) {
        return p != null && !p.bids.isEmpty() && !p.asks.isEmpty()
                && p.bids.get(0).price >= p.asks.get(0).price;
    }

    /**
     * The maker's bid levels (maker BUYS mxUSDT), or a single synthetic level from the legacy scalar for
     * pre-ladder orders — so display/take code has ONE uniform per-level path. Synthetic size = the
     * balance-derived formula the old UI used (usdtAvail / price).
     */
    public List<Level> effectiveBids(String sym) {
        Pair p = pairs.get(sym);
        if (p == null || !p.enable) return Collections.emptyList();
        if (!p.bids.isEmpty()) return p.bids;
        if (validPos(p.sell)) {
            List<Level> one = new ArrayList<>(1);
            one.add(new Level(p.sell, usdtAvail > 0 ? usdtAvail / p.sell : 0));
            return one;
        }
        return Collections.emptyList();
    }

    /** The maker's ask levels (maker SELLS mxUSDT), or a synthetic single level (size = minimaAvail). */
    public List<Level> effectiveAsks(String sym) {
        Pair p = pairs.get(sym);
        if (p == null || !p.enable) return Collections.emptyList();
        if (!p.asks.isEmpty()) return p.asks;
        if (validPos(p.buy)) {
            List<Level> one = new ArrayList<>(1);
            one.add(new Level(p.buy, minimaAvail));
            return one;
        }
        return Collections.emptyList();
    }

    /** True if any enabled pair currently advertises at least one bid or ask level (real or synthetic). A saved
     *  order with this false is effectively withdrawn — publishing it acts as a tombstone in the freshest-per-
     *  signer book (peers drop my liquidity on their next scan). */
    public boolean hasLiquidity() {
        for (String sym : pairs.keySet())
            if (!effectiveBids(sym).isEmpty() || !effectiveAsks(sym).isEmpty()) return true;
        return false;
    }

    /** Largest ask per-take cap across a symbol's enabled tranches (0 if none) — one coin ≥ this backs any tranche. */
    public double maxAskAmount(String sym) {
        double m = 0;
        for (Level l : effectiveAsks(sym)) if (l.amount > m) m = l.amount;
        return m;
    }

    /** Trim a symbol's advertised ask ladder to its first {@code k} (best-price) tranches — so a maker never
     *  advertises a tranche it has too few spendable coins to lock. No-op for a synthetic single-level order. */
    public void trimAsks(String sym, int k) {
        Pair p = pairs.get(sym);
        if (p == null || p.asks.isEmpty() || k < 0) return;
        while (p.asks.size() > k) p.asks.remove(p.asks.size() - 1);
        // If we trimmed the ladder to nothing, also clear the legacy best-ask scalar — else effectiveAsks would
        // resurrect a SYNTHETIC single ask for the whole balance (exactly the unbacked tranche we're avoiding).
        if (p.asks.isEmpty()) p.buy = 0;
    }

    /** Reuse checkLadderCoins' best-price prefix and trimAsks' scalar suppression at final publication.
     *  Exact decimal accounting: a tolerance must not fund an otherwise unbacked tranche.
     *  Only the outgoing/received order is changed; saved market configuration is left intact. */
    public void clampAsksToBalance(java.math.BigDecimal available) { clampAsksToBalance(available, false); }
    /** {@code partial} (READERS only): the first tranche the balance can't fully cover is TRIMMED to what it can,
     *  when that still meets the pair minimum, instead of dropped — what takers saw before 2026-10-19 (levelCap).
     *  Publication keeps the strict prefix: a maker never advertises a tranche it can't fully back. */
    public void clampAsksToBalance(java.math.BigDecimal available, boolean partial) {
        if(available==null||available.signum()<0)available=java.math.BigDecimal.ZERO;
        java.math.BigDecimal remaining=available;
        for(Map.Entry<String,Pair> entry:pairs.entrySet()) {
            Pair pair=entry.getValue();if(pair==null||!pair.enable)continue;
            sanitize(pair);
            if(!pair.asks.isEmpty()) {
                int keep=0;
                for(Level level:pair.asks) {
                    java.math.BigDecimal size=java.math.BigDecimal.valueOf(level.amount);
                    if(level.amount<pair.min)break;
                    if(size.compareTo(remaining)>0) {
                        if(partial&&remaining.signum()>0&&remaining.doubleValue()>=pair.min){level.amount=remaining.doubleValue();remaining=java.math.BigDecimal.ZERO;keep++;}
                        break;
                    }
                    remaining=remaining.subtract(size);keep++;
                }
                trimAsks(entry.getKey(),keep);
            } else if(validPos(pair.buy)) {
                if(remaining.signum()==0||remaining.compareTo(java.math.BigDecimal.valueOf(Math.max(0,pair.min)))<0)pair.buy=0;
                else remaining=java.math.BigDecimal.ZERO;
            }
        }
    }

    /** Best-price prefix, as for asks; a bid spends amount * price USDT. */
    public void clampBidsToBalance(java.math.BigDecimal available) { clampBidsToBalance(available, false); }
    /** {@code partial}: as {@link #clampAsksToBalance(java.math.BigDecimal, boolean)} — readers trim the first partly
     *  backed bid to remaining/price (if it meets the pair minimum) rather than hide the whole bid side. */
    public void clampBidsToBalance(java.math.BigDecimal available, boolean partial) {
        java.math.BigDecimal remaining=available==null?java.math.BigDecimal.ZERO:available.max(java.math.BigDecimal.ZERO);
        for(Pair pair:pairs.values()) {
            if(pair==null||!pair.enable)continue;
            sanitize(pair);
            if(!pair.bids.isEmpty()) {
                int keep=0;
                for(Level level:pair.bids) {
                    java.math.BigDecimal cost=java.math.BigDecimal.valueOf(level.amount).multiply(java.math.BigDecimal.valueOf(level.price));
                    if(level.amount<pair.min)break;
                    if(cost.compareTo(remaining)>0) {
                        double affordable=affordableBid(remaining,level.price);
                        if(partial&&affordable>0&&affordable>=pair.min){level.amount=affordable;remaining=java.math.BigDecimal.ZERO;keep++;}
                        break;
                    }
                    remaining=remaining.subtract(cost);keep++;
                }
                while(pair.bids.size()>keep)pair.bids.remove(pair.bids.size()-1);
                if(pair.bids.isEmpty())pair.sell=0;
            } else if(validPos(pair.sell)) {
                java.math.BigDecimal minimum=java.math.BigDecimal.valueOf(Math.max(0,pair.min)).multiply(java.math.BigDecimal.valueOf(pair.sell));
                if(remaining.signum()==0||remaining.compareTo(minimum)<0)pair.sell=0;
                else remaining=java.math.BigDecimal.ZERO;
            }
        }
    }

    /** 0.2.54 (review of 0.2.53): the coins a bid backed by {@code usdt} can buy at {@code price}, as the double whose
     *  {@link #usdWorth(double, double)} is EXACTLY {@code usdt} truncated to 6 decimals — never a grain more (it would
     *  advertise USDT the maker does not have), never a grain less. Dividing in double landed one ulp under usdt/price
     *  about half the time, so a bid backed by exactly $5 read $4.999999 and the make floor hid it. 0 when unaffordable. */
    static double affordableBid(java.math.BigDecimal usdt, double price) {
        if (usdt == null || usdt.signum() <= 0 || !validPos(price)) return 0;
        java.math.BigDecimal cap = usdt.setScale(6, java.math.RoundingMode.DOWN);
        double d = usdt.divide(java.math.BigDecimal.valueOf(price), java.math.MathContext.DECIMAL128).doubleValue();
        for (int k = 0; k < 4 && usdWorth(d, price).compareTo(cap) < 0; k++) d = Math.nextUp(d);   // within an ulp or two of usdt/price
        for (int k = 0; k < 4 && usdWorth(d, price).compareTo(cap) > 0; k++) d = Math.nextDown(d);
        return usdWorth(d, price).compareTo(cap) > 0 ? 0 : d;   // never worth more than backs it
    }

    /** THE make floor, in one place for both sides of the book: drop every enabled level worth less than
     *  {@link #MAKE_FLOOR_USD} at its CURRENT size. Run after the balance clamps, so a size is what the maker's
     *  balance actually backs — called at the end of {@link #fromJson} (every order a taker displays, routes to or
     *  sweeps) and by {@code SwapOrderBook.publish} (every order a maker signs). A legacy single-price side is judged
     *  by its synthetic size (ask: minimaAvail; bid: usdtAvail / price, i.e. worth usdtAvail). A side emptied here gets
     *  its legacy scalar zeroed so {@link #effectiveBids}/{@link #effectiveAsks} cannot resurrect a synthetic level;
     *  an order left with no level is the existing no-liquidity tombstone. Returns how many levels it dropped. */
    public int dropUnderFloor() {
        int dropped = 0;
        for (Pair p : pairs.values()) {
            if (p == null || !p.enable) continue;
            sanitize(p);
            if (!p.bids.isEmpty()) {
                dropped += dropDust(p.bids);
                p.sell = p.bids.isEmpty() ? 0 : p.bids.get(0).price;
            } else if (validPos(p.sell) && usdWorth(usdtAvail, 1).compareTo(MAKE_FLOOR_USD) < 0) { p.sell = 0; dropped++; }
            if (!p.asks.isEmpty()) {
                dropped += dropDust(p.asks);
                p.buy = p.asks.isEmpty() ? 0 : p.asks.get(0).price;
            } else if (validPos(p.buy) && underMakeFloor(minimaAvail, p.buy)) { p.buy = 0; dropped++; }
        }
        floorDropped += dropped;
        return dropped;
    }

    private static int dropDust(List<Level> levels) {
        int n = 0;
        for (Iterator<Level> it = levels.iterator(); it.hasNext(); ) {
            Level l = it.next();
            if (underMakeFloor(l.amount, l.price)) { it.remove(); n++; }
        }
        return n;
    }

    // ---- (de)serialization — ONE pair codec shared by the signed wire format AND the local config ----

    /** Pair → JSON. Always writes en/buy/sell/min (0.8.x compat) + bids/asks when present. */
    static JSONObject pairToJson(Pair v) throws JSONException {
        sanitize(v);
        JSONObject j = new JSONObject()
                .put("en", v.enable).put("buy", v.buy).put("sell", v.sell).put("min", v.min);
        if (!v.bids.isEmpty()) j.put("bids", levelsToJson(v.bids));
        if (!v.asks.isEmpty()) j.put("asks", levelsToJson(v.asks));
        return j;
    }

    private static JSONArray levelsToJson(List<Level> levels) throws JSONException {
        JSONArray a = new JSONArray();
        for (Level l : levels) a.put(new JSONObject().put("p", l.price).put("a", l.amount));
        return a;
    }

    /** JSON → Pair. {@code scalarDefault} = 0 for wire orders (0 = side off), 1.0 for local config (legacy). */
    static Pair pairFromJson(JSONObject v, double scalarDefault) {
        Pair p = new Pair(v.optBoolean("en", false),
                v.optDouble("buy", scalarDefault), v.optDouble("sell", scalarDefault), v.optDouble("min", scalarDefault));
        readLevels(v.optJSONArray("bids"), p.bids);
        readLevels(v.optJSONArray("asks"), p.asks);
        sanitize(p);
        return p;
    }

    private static void readLevels(JSONArray a, List<Level> out) {
        if (a == null) return;
        for (int i = 0; i < a.length(); i++) {
            JSONObject l = a.optJSONObject(i);
            if (l != null) out.add(new Level(l.optDouble("p", 0), l.optDouble("a", 0)));
        }
    }

    /** Canonical JSON that gets signed (the order without receive-side fields). */
    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("mpk", minimaPublicKey);
        o.put("eth", ethAddress);
        o.put("cid", commsPublicId);
        o.put("ts", ts);
        if (keepAliveSecs > 0) o.put("ka", keepAliveSecs);   // after ts — the MDS engine writes it in the same place
        JSONObject bal = new JSONObject().put("u", usdtAvail);
        if (asksNeedHtlc13) bal.put("m", 0).put("m13", minimaAvail); else bal.put("m", minimaAvail);
        o.put("bal", bal);
        JSONObject p = new JSONObject();
        for (Map.Entry<String, Pair> e : pairs.entrySet()) p.put(e.getKey(), pairToJson(e.getValue()));
        o.put("pairs", p);
        return o;
    }

    /** A maker self-signs its own order, so its advertised balance is untrusted input: a NaN/Infinity would poison
     *  {@code SwapOrderBook.levelCap} (NaN sorts as the LARGEST cap under Double.compare, so a griefer's order would
     *  route first and crash the sweep planner). Clamp anything non-finite or negative to 0. */
    private static double finite(double v) { return (Double.isFinite(v) && v > 0) ? v : 0; }

    public static Order fromJson(JSONObject o) {
        Order r = new Order();
        r.market = null; // only a verified board scan can attribute a received order
        r.minimaPublicKey = o.optString("mpk", "");
        r.ethAddress = o.optString("eth", "");
        // A maker self-signs its own order, so mpk/eth are untrusted input: the Ed25519 signature proves
        // AUTHORSHIP, not well-formedness. Drop any non-hex value so a hostile maker can't smuggle a
        // node-command-injecting string (e.g. "0x.. tokenid:EVIL") through to MinimaHtlc.lock (MA-19 — defence
        // in depth alongside the lock/claim/refund guards). A blanked key makes the order un-tradeable, not fatal.
        if (!r.minimaPublicKey.isEmpty() && !MinimaHtlc.isHex(r.minimaPublicKey)) r.minimaPublicKey = "";
        if (!r.ethAddress.isEmpty() && !MinimaHtlc.isHex(r.ethAddress)) r.ethAddress = "";
        r.commsPublicId = o.optString("cid", "");
        r.signedPool = PoolReview.Snapshot.parse(o.optJSONObject("pool"));
        r.ts = o.optLong("ts", 0);
        r.keepAliveSecs = o.optInt("ka", 0);   // anything absent, non-numeric or out of range is judged as legacy
        JSONObject bal = o.optJSONObject("bal");
        if (bal != null) {
            r.asksNeedHtlc13 = bal.has("m13");
            r.minimaAvail = finite(bal.optDouble(r.asksNeedHtlc13 ? "m13" : "m", 0)); r.usdtAvail = finite(bal.optDouble("u", 0));
        }
        JSONObject p = o.optJSONObject("pairs");
        if (p != null) {
            for (Iterator<String> it = p.keys(); it.hasNext(); ) {
                String k = it.next();
                JSONObject v = p.optJSONObject(k);
                if (v == null) continue;
                Pair pair = pairFromJson(v, 0);
                if (POOL_PAIR.equals(k)) {
                    dropDust(pair.bids);
                    dropDust(pair.asks);
                    if (pair.enable && (!pair.bids.isEmpty() || !pair.asks.isEmpty())) r.advertisedPool = pair;
                } else {
                    r.pairs.put(k, pair);
                }
            }
        }
        // Received orders: a side with NO advertised funds shows nothing (2026-10-19); a partly backed best level is
        // trimmed to the balance, not hidden — the regression that emptied the MxUSD bid side (owner, 2026-10-22).
        r.clampAsksToBalance(java.math.BigDecimal.valueOf(r.minimaAvail), true);
        r.clampBidsToBalance(java.math.BigDecimal.valueOf(r.usdtAvail), true);
        // …and a level worth under the make floor at that backed size is not in the book at all (owner, 30 Nov 2026):
        // an older maker still publishes dust; a level taken down below the floor by fills disappears.
        r.dropUnderFloor();
        return r;
    }

    // ---- local persisted config ("order_config" prefs) — same pair schema as the wire ----

    /** Serialize an order's pairs for the local prefs config. */
    public static String toConfigJson(Order o) {
        try {
            JSONObject cfg = new JSONObject();
            for (Map.Entry<String, Pair> e : o.pairs.entrySet()) cfg.put(e.getKey(), pairToJson(e.getValue()));
            return cfg.toString();
        } catch (Exception e) { return "{}"; }
    }

    /** Load an order from the local prefs config — always yields a Pair per PAIR_TOKENS symbol. */
    public static Order fromConfigJson(String raw) {
        Order o = new Order();
        JSONObject cfg = null;
        try { if (raw != null && !raw.isEmpty()) cfg = new JSONObject(raw); } catch (Exception ignore) {}
        for (String sym : PAIR_TOKENS) {
            JSONObject v = cfg != null ? cfg.optJSONObject(sym) : null;
            o.pairs.put(sym, v != null ? pairFromJson(v, 1.0) : new Pair(false, 1.0, 1.0, 1.0));
        }
        return o;
    }
}
