// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/main/java/com/eurobuddha/atomix/swap/SwapOrderBook.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import com.goterl.lazysodium.LazySodium;
import com.goterl.lazysodium.interfaces.Sign;

import org.json.JSONArray;
import org.json.JSONObject;
import com.eurobuddha.comms.CommsIdentity;
import com.eurobuddha.comms.CommsTransport;
import com.eurobuddha.comms.Hex;
import com.eurobuddha.comms.NodeApi;
import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.SwapLog;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The native order book — the Maxima-free replacement for the bridge's maxsign coin-state book.
 * Orders are broadcast as coin-state at the shared {@link #address()} sentinel: the order JSON in
 * state[99], the maker's Ed25519 public key in state[1], and an Ed25519 signature over the JSON in
 * state[2]. Any peer scans the address, verifies the signature with libsodium (not Maxima maxverify),
 * and builds a local book — freshest order per signer wins.
 */
public final class SwapOrderBook {

    /** The active currency's order-book sentinel (per-currency hex board — MINIMASWAP / USDTSWAP), so AtomiX's
     *  orders land on the SAME shared book the corresponding legacy app used. */
    public static String address() { return TradingContext.active().orderBookAddr; }

    /** ~1 hour of Minima blocks: how far back the book is READ. Whether an order is live is decided per order by
     *  {@link #liveAt} (at most 42 blocks); older coins are still read so a maker's newest coin decides. */
    public static final int SCAN_DEPTH = (60 * 60) / MinimaHtlc.MINIMA_BLOCK_TIME;
    public static final String TIP_ERROR = "could not read the chain tip, so no order can be judged live yet";

    public static final String MARKET_ERROR = "Market changed; refresh and try again.";
    private static boolean current(Order order, long generation) {
        return order != null && order.market != null && order.market == TradingContext.active()
                && generation == PublishGate.gen();
    }
    private SwapOrderBook() {}

    /** Re-read the live SENDABLE Minima balance, stamp it onto {@code base}, then publish — so the advertised
     *  liquidity is never stale (contract-locked coins, e.g. casino, are excluded by the node's `sendable`). */
    public static void publishFresh(NodeApi node, LazySodium ls, CommsIdentity id, Order base, CommsTransport.SendCb cb) {
        publishFresh(node, ls, id, base, PublishGate.gen(), cb);
    }
    /** Keep the caller's generation through ladder preparation and the balance read. */
    public static void publishFresh(NodeApi node, LazySodium ls, CommsIdentity id, Order base, long generation, CommsTransport.SendCb cb) {
        publishFresh(node,ls,id,base,generation,()->true,cb);
    }
    static void publishFresh(NodeApi node, LazySodium ls, CommsIdentity id, Order base, long generation,
                             java.util.function.BooleanSupplier authorized, CommsTransport.SendCb cb) {
        if (!current(base, generation) || !authorized.getAsBoolean()) { cb.onFailed(MARKET_ERROR); return; }
        final String token=TradingContext.active().tokenId;
        node.cmd("balance tokenid:" + token, new NodeApi.Cb() {
            @Override public void onResult(JSONObject j) {
                if (!current(base, generation) || !authorized.getAsBoolean()) { cb.onFailed(MARKET_ERROR); return; }
                final java.math.BigDecimal available;
                try { available=spendableBalance(j,token); requireBoundedCoins(j,token,available); }
                catch(RuntimeException invalid) { cb.onFailed(BALANCE_ERROR);return; }
                if(available.signum()==0) { base.minimaAvail=0; base.clampAsksToBalance(available); publish(node, ls, id, base, generation, authorized, cb); return; }
                node.cmd("coins relevant:true sendable:true tokenid:"+token+" coinage:1 checkmempool:true",new NodeApi.Cb() {
                    @Override public void onResult(JSONObject coins) {
                        if (!current(base, generation) || !authorized.getAsBoolean()) { cb.onFailed(MARKET_ERROR);return; }
                        try {
                            java.math.BigDecimal free=available.min(freeCoinBalance(coins,token));
                            if("0x00".equals(token))free=free.subtract(new java.math.BigDecimal(CommsTransport.MESSAGE_AMOUNT)).max(java.math.BigDecimal.ZERO);
                            // review 7 Nov (R3-3, HTLC v1.3): USDT-paid takes are answered only for v1.3 takers, so the ask
                            // balance goes out as bal.m13 — older clients see no asks instead of locking USDT into a decline
                            base.asksNeedHtlc13=SwapEngine.ETH_FIRST_PAUSED;
                            base.minimaAvail=free.doubleValue();base.clampAsksToBalance(free);
                        } catch(RuntimeException invalid) { cb.onFailed(BALANCE_ERROR);return; }
                        publish(node, ls, id, base, generation, authorized, cb);
                    }
                    @Override public void onError(String message) { if (!current(base, generation) || !authorized.getAsBoolean()) { cb.onFailed(MARKET_ERROR);return; } cb.onFailed(BALANCE_ERROR); }
                });
            }
            @Override public void onError(String m) { if (!current(base, generation) || !authorized.getAsBoolean()) { cb.onFailed(MARKET_ERROR); return; } cb.onFailed(BALANCE_ERROR); }
        });
    }

    public static final String BALANCE_ERROR = "Could not verify spendable funds. Order was not refreshed.";
    /** Reuse MinimaHtlc.tokenBalance's strict reply shape, requested token and decimal checks. */
    static java.math.BigDecimal spendableBalance(JSONObject reply,String token) {
        try {
            if(reply==null||!Boolean.TRUE.equals(reply.opt("status")))throw new IllegalArgumentException();
            Object response=reply.opt("response");JSONObject row;
            if(response instanceof JSONArray) {
                JSONArray rows=(JSONArray)response;
                if(rows.length()==0)return java.math.BigDecimal.ZERO;
                if(rows.length()!=1)throw new IllegalArgumentException();
                row=rows.getJSONObject(0);
            } else if(response instanceof JSONObject)row=(JSONObject)response;
            else throw new IllegalArgumentException();
            if(!token.equalsIgnoreCase(row.getString("tokenid")))throw new IllegalArgumentException();
            Object raw=row.opt("sendable");
            if(!(raw instanceof String)||((String)raw).length()>128||!((String)raw).matches("[0-9]+(?:\\.[0-9]+)?"))throw new IllegalArgumentException();
            java.math.BigDecimal value=new java.math.BigDecimal((String)raw);
            if(!Double.isFinite(value.doubleValue()))throw new IllegalArgumentException();
            return value;
        } catch(Exception invalid) { throw new IllegalArgumentException(BALANCE_ERROR); }
    }


    /** Same preflight limit as MinimaHtlc.myFreeCoins, before asking a node for coin bodies. */
    private static void requireBoundedCoins(JSONObject reply,String token,java.math.BigDecimal balance) {
        if(balance.signum()==0)return;
        try {
            Object response=reply.get("response");
            JSONObject row=response instanceof JSONArray?((JSONArray)response).getJSONObject(0):(JSONObject)response;
            int count=new java.math.BigDecimal(row.get("coins").toString()).intValueExact();
            if(count<1||count>MinimaHtlc.maxSafeCoinRows(token))throw new IllegalArgumentException();
        }catch(Exception invalid){throw new IllegalArgumentException(BALANCE_ERROR);}
    }
    static java.math.BigDecimal freeCoinBalance(JSONObject reply,String token) {
        try {
            if(reply==null||!Boolean.TRUE.equals(reply.opt("status")))throw new IllegalArgumentException();
            JSONArray coins=reply.getJSONArray("response");
            if(coins.length()>MinimaHtlc.maxSafeCoinRows(token))throw new IllegalArgumentException();
            java.util.Set<String> ids=new java.util.HashSet<>();java.math.BigDecimal sum=java.math.BigDecimal.ZERO;
            for(int i=0;i<coins.length();i++) {
                JSONObject coin=coins.getJSONObject(i);Object rawId=coin.opt("coinid");
                if(!(rawId instanceof String)||!((String)rawId).matches("0x[0-9a-fA-F]{64}")
                        ||new java.math.BigInteger(((String)rawId).substring(2),16).signum()==0
                        ||!ids.add(((String)rawId).toLowerCase(java.util.Locale.ROOT))
                        ||!token.equalsIgnoreCase(coin.getString("tokenid")))throw new IllegalArgumentException();
                Object raw=coin.opt("0x00".equals(token)?"amount":"tokenamount");
                if(!(raw instanceof String)||((String)raw).length()>128||!((String)raw).matches("[0-9]+(?:\\.[0-9]+)?"))throw new IllegalArgumentException();
                java.math.BigDecimal value=new java.math.BigDecimal((String)raw);
                if(value.signum()<=0)throw new IllegalArgumentException();sum=sum.add(value);
            }
            return sum;
        }catch(Exception invalid){throw new IllegalArgumentException(BALANCE_ERROR);}
    }

    /** 0.2.56 (port of atomix-mds 0.1.88): the user's market is off (auto_publish false) but its withdraw never went out
     *  (PublishGate.tombstoneOwed): send the tombstone again, quietly, from the keep-alive of either host. {@code saved}
     *  = the saved order (its pairs are disabled here). Nothing while another publish holds the slot (next tick). */
    public static void resendOwedTombstone(NodeApi node, LazySodium ls, CommsIdentity id, Order saved, String minimaPk, String ethAddress) {
        if (saved == null || id == null || minimaPk == null || !PublishGate.tombstoneOwed(com.eurobuddha.atomix.TradingContext.active())
                || !PublishGate.tryAcquire(PublishGate.ORDER)) return;
        for (Order.Pair p : saved.pairs.values()) p.enable = false;
        saved.minimaPublicKey = minimaPk; saved.ethAddress = ethAddress;
        SwapLog.w("user withdraw not on the book — sending the tombstone again");
        publish(node, ls, id, saved, new CommsTransport.SendCb() {
            @Override public void onSent(String txpowid) { PublishGate.release(PublishGate.ORDER); SwapLog.d("owed tombstone OK " + txpowid); }
            @Override public void onFailed(String message) { PublishGate.release(PublishGate.ORDER); SwapLog.w("owed tombstone FAIL: " + message); }
        });
    }

    /** Sign {@code order} with my comms key and broadcast it to the book. */
    public static void publish(NodeApi node, LazySodium ls, CommsIdentity id, Order order, CommsTransport.SendCb cb) {
        publish(node, ls, id, order, PublishGate.gen(), cb);
    }
    private static void publish(NodeApi node, LazySodium ls, CommsIdentity id, Order order, long generation, CommsTransport.SendCb cb) {
        publish(node,ls,id,order,generation,()->true,cb);
    }
    private static void publish(NodeApi node, LazySodium ls, CommsIdentity id, Order order, long generation,
                                java.util.function.BooleanSupplier authorized, CommsTransport.SendCb cb) {
        if (!current(order, generation) || !authorized.getAsBoolean()) { cb.onFailed(MARKET_ERROR); return; }
        final String destination = order.market.orderBookAddr;
        try {
            // The make floor, at the one place every order is signed (after publishFresh's balance clamps): a level
            // worth under $5 is not published; an order left with none goes out as the no-liquidity tombstone.
            order.dropUnderFloor();
            // 0.2.56 (port of atomix-mds 0.1.83): clean decimal prices, in place, so the order the maker keeps answering
            // against IS the one signed here (0.0029105999999999997 → 0.0029106)
            order.cleanPrices();
            order.ts = System.currentTimeMillis();
            order.keepAliveSecs = Order.KEEPALIVE_SECS;   // the promise every publish keeps (MainActivity.REPUBLISH_INTERVAL_MS)
            order.commsPublicId = id.publicId();
            byte[] msg = order.toJson().toString().getBytes(StandardCharsets.UTF_8);
            byte[] sig = new byte[Sign.BYTES];
            if (!ls.cryptoSignDetached(sig, msg, msg.length, id.signSk)) {
                PublishGate.noteSent(order.market(), order.hasLiquidity(), false, false);
                cb.onFailed("sign failed"); return;
            }
            JSONObject extra = new JSONObject();
            extra.put("1", "0x" + Hex.to(id.signPk));
            extra.put("2", "0x" + Hex.to(sig));
            if (!current(order, generation) || !authorized.getAsBoolean()) { cb.onFailed(MARKET_ERROR); return; }
            // 0.2.56: the order this publish replaces, and whether it may be honoured once replaced (OrderHistory)
            final OrderHistory.Pending replacing = OrderHistory.publishing(order);
            final boolean live = order.hasLiquidity();
            CommsTransport.postBlob(node, destination, CommsTransport.MESSAGE_AMOUNT, CommsTransport.NATIVE,
                    Hex.to(msg), extra, () -> current(order, generation) && authorized.getAsBoolean(), new CommsTransport.SendCb() {
                        @Override public void onSent(String txpowid) {
                            OrderHistory.published(replacing, order);   // it IS on the wire, superseded or not
                            boolean ok = current(order, generation) && authorized.getAsBoolean();
                            PublishGate.noteSent(order.market(), live, true, ok);   // 0.2.56 (atomix-mds 0.1.88): a tombstone owed is settled
                            if (!ok) { cb.onFailed(MARKET_ERROR); return; }
                            cb.onSent(txpowid);
                        }
                        @Override public void onFailed(String message) {
                            PublishGate.noteSent(order.market(), live, false, false);   // a withdraw that did not go out is owed
                            cb.onFailed(message);
                        }
                    });
        } catch (Exception e) {
            PublishGate.noteSent(order.market(), order.hasLiquidity(), false, false);
            cb.onFailed("publish: " + e.getMessage());
        }
    }

    /**
     * Bounded one-shot scan of the order book; verifies signatures and returns freshest-per-signer.
     *
     * The book lives at a SHARED address nobody owns, so Minima returns 0 coins for {@code relevant:false}
     * there until the address is tracked. We therefore {@code coinnotify}-add it first (idempotent), then
     * query BARE (no {@code relevant} flag) — the same pattern the comms scanner uses for the Mail address.
     * The query stays bounded by {@code depth:} (a shared address can be heavy; an unbounded read can crash
     * the node).
     */
    public static void scan(NodeApi node, LazySodium ls, Consumer<Map<String, Order>> ok, Consumer<String> err) {
        final TradingContext market = TradingContext.active();
        node.cmd("coinnotify action:add address:" + market.orderBookAddr, new NodeApi.Cb() {
            @Override public void onResult(JSONObject j) { doScan(node, ls, market, ok, err); }
            @Override public void onError(String m) { doScan(node, ls, market, ok, err); }   // proceed regardless
        });
    }

    private static void doScan(NodeApi node, LazySodium ls, TradingContext market, Consumer<Map<String, Order>> ok, Consumer<String> err) {
        if (market != TradingContext.active()) { err.accept(MARKET_ERROR); return; }
        node.cmd("coins order:desc depth:" + SCAN_DEPTH + " address:" + market.orderBookAddr, new NodeApi.Cb() {
            @Override public void onResult(JSONObject j) {
                if (market != TradingContext.active()) { err.accept(MARKET_ERROR); return; }
                Object resp = j.opt("response");
                final JSONArray coins = resp instanceof JSONArray ? (JSONArray) resp : new JSONArray();
                // The tip is read AFTER the coins, so every coin read is at or below it: the age test uses the tip this
                // scan was made at, never a cached block. No tip, no book — an order that cannot be dated is not live.
                node.cmd("block", new NodeApi.Cb() {
                    @Override public void onResult(JSONObject b) {
                        if (market != TradingContext.active()) { err.accept(MARKET_ERROR); return; }
                        long tip = tipOf(b);
                        if (tip <= 0) { err.accept(TIP_ERROR); return; }
                        Map<String, Order> book = new LinkedHashMap<>();
                        for (int i = 0; i < coins.length(); i++) {
                            Order o = verifyCoin(ls, coins.optJSONObject(i));
                            if (o == null) continue;
                            o.market = market;
                            mergeFreshest(book, o);
                        }
                        dropStale(book, tip);
                        if (market != TradingContext.active()) { err.accept(MARKET_ERROR); return; }
                        ok.accept(book);
                    }
                    @Override public void onError(String m) { err.accept(TIP_ERROR); }
                });
            }
            @Override public void onError(String m) { err.accept(m); }
        });
    }

    /** The {@code block} reply's tip: {@code response.block} as a whole number, else 0 (unreadable). */
    static long tipOf(JSONObject reply) {
        JSONObject r = reply == null ? null : reply.optJSONObject("response");
        return r == null ? 0 : wholeBlock(r.opt("block"));
    }
    /** A block number from node JSON ("2447190" or 2447190), else -1. */
    private static long wholeBlock(Object v) {
        String s = v == null ? "" : v.toString().trim();
        if (!s.matches("[0-9]{1,18}")) return -1;
        return Long.parseLong(s);
    }

    /** THE stale-maker rule, applied where the verified book is built — AFTER the freshest-per-signer merge, so a
     *  maker's newest coin decides: when it has aged out the maker is gone, and an older coin can never resurface.
     *  Stamps every kept order with the tip it was judged at (the take dialog's "last seen"). */
    static void dropStale(Map<String, Order> book, long tip) {
        for (java.util.Iterator<Order> it = book.values().iterator(); it.hasNext(); ) {
            Order o = it.next();
            o.scanTip = tip;
            if (!liveAt(o, tip)) it.remove();
        }
    }

    /** True iff the coin carrying {@code o} is at most {@link Order#liveWindowBlocks} blocks old at {@code tip}. An
     *  undated order, or an unknown tip, is never live. A coin above the tip (read just after it) is age 0. */
    public static boolean liveAt(Order o, long tip) {
        if (o == null || tip <= 0 || o.createdBlock < 0) return false;
        return tip - o.createdBlock <= Order.liveWindowBlocks(o.keepAliveSecs);
    }

    /** Freshest-per-signer merge: keep {@code o} only if it's newer (by {@code ts}) than the order already held
     *  for its signer. A withdrawal tombstone (no liquidity) published with the newest ts therefore SUPPRESSES
     *  the maker's older live orders — that is exactly how a maker withdraws from the shared book. */
    static void mergeFreshest(Map<String, Order> book, Order o) {
        Order prev = book.get(o.signerPk);
        if (prev == null || o.ts > prev.ts) book.put(o.signerPk, o);
    }

    /** True iff a maker's CURRENT freshest order still advertises effective liquidity on the side a taker needs
     *  ({@code sellMinima} → the maker's BIDS; a buy → its ASKS). False for a missing or withdrawn/tombstoned
     *  maker. The take-time guard uses this to refuse locking a leg against a maker that has left the book. */
    public static boolean makerLive(Order cur, String sym, boolean sellMinima) {
        if (cur == null) return false;
        return !(sellMinima ? cur.effectiveBids(sym) : cur.effectiveAsks(sym)).isEmpty();
    }
    /** The take-time guard: {@link #makerLive(Order, String, boolean)} AND still young enough at the chain tip read
     *  right before the lock ({@link #liveAt}) — a maker that aged out after the book was shown is refused. */
    public static boolean makerLive(Order cur, String sym, boolean sellMinima, long tip) {
        return liveAt(cur, tip) && makerLive(cur, sym, sellMinima);
    }

    /** 0.2.73 (investigation Part 2 item 3: a part that waited still locked at the price from review, and a maker that had
     *  re-priced since declined it — a sell lock then sat two hours to refund). null when the maker's CURRENT levels still
     *  take this part by the fit its responder applies (sellFit / buyFit, exact decimals): a level whose size covers the
     *  {@code minimaAmt} and whose price covers the {@code usdtAmt}, and the pair's minimum met. Otherwise why not, with
     *  the figures. Checked just before each part locks; nothing is reserved, recorded or locked for a part it refuses. */
    public static String levelCovers(Order cur, String sym, boolean sellMinima, String minimaAmt, String usdtAmt) {
        if (cur == null) return "that maker is no longer on the book";
        BigDecimal minima, usdt;
        try { minima = new BigDecimal(minimaAmt.trim()); usdt = new BigDecimal(usdtAmt.trim()); }
        catch (RuntimeException bad) { return "this part's amounts are not readable"; }
        Order.Pair p = cur.pairs.get(sym);
        String label = cur.market == null ? "" : " " + com.eurobuddha.atomix.TradingContext.shown(cur.market.coinLabel);
        if (p != null && p.min > 0 && Double.isFinite(p.min) && minima.compareTo(BigDecimal.valueOf(p.min)) < 0)
            return "that maker's minimum is now " + BigDecimal.valueOf(p.min).stripTrailingZeros().toPlainString() + label;
        java.util.List<Order.Level> levels = sellMinima ? cur.effectiveBids(sym) : cur.effectiveAsks(sym);
        Order.Level best = null;
        for (Order.Level l : levels) {
            if (l == null || !(l.price > 0) || !(l.amount > 0) || !Double.isFinite(l.price) || !Double.isFinite(l.amount)) continue;
            if (best == null) best = l;
            if (minima.compareTo(BigDecimal.valueOf(l.amount)) > 0) continue;   // the level's per-take cap
            BigDecimal at = minima.multiply(BigDecimal.valueOf(l.price));
            if (sellMinima ? usdt.compareTo(at) <= 0 : usdt.compareTo(at) >= 0) return null;
        }
        String px = usdt.divide(minima.signum() > 0 ? minima : BigDecimal.ONE, 8, java.math.RoundingMode.HALF_EVEN).stripTrailingZeros().toPlainString();
        if (best == null) return "that maker no longer " + (sellMinima ? "buys" : "sells") + label;
        return "that maker's levels moved: this part " + (sellMinima ? "sells " : "buys ") + minima.stripTrailingZeros().toPlainString() + label
                + " at " + px + " USDT each, and its best " + (sellMinima ? "bid" : "ask") + " is now "
                + BigDecimal.valueOf(best.price).stripTrailingZeros().toPlainString() + " for up to "
                + BigDecimal.valueOf(best.amount).stripTrailingZeros().toPlainString() + label + " per take";
    }

    /** Balance-clamped take cap of a single level, in mxUSDT — how much a taker can actually lift from THIS level
     *  given the maker's advertised balance. A sell (taker sells mxUSDT → maker BUYS with USDT) caps by
     *  {@code usdtAvail/price}; a buy (maker SELLS mxUSDT) caps by {@code minimaAvail}. 0 for a non-positive price.
     *  Used to rank equal-price makers largest-first so a fillable amount uses the fewest swap legs. */
    public static double levelCap(Order o, Order.Level l, boolean sell) {
        if (o == null || l == null || l.price <= 0) return 0;
        return sell ? Math.min(l.amount, o.usdtAvail / l.price) : Math.min(l.amount, o.minimaAvail);
    }

    /** Quantized price key (8dp) so makers quoting the SAME price tie exactly — the basis for ranking equal-price
     *  makers by depth, and it keeps {@link #compareForFill} transitive against float-noise near-ties. */
    public static long pxKey(double price) { return Math.round(price * 1e8); }

    /** Taker's fill order for two book levels: best price first (sell → highest bid, buy → lowest ask), then the
     *  DEEPEST maker first at an EQUAL price so a fillable amount uses the fewest swap legs. Price is never
     *  sacrificed for size. Negative → {@code (oa,la)} ranks before {@code (ob,lb)}. */
    public static int compareForFill(Order oa, Order.Level la, Order ob, Order.Level lb, boolean sell) {
        long ka = la == null ? 0 : pxKey(la.price);   // null-safe like levelCap — a null level ranks worst
        long kb = lb == null ? 0 : pxKey(lb.price);
        int byPrice = sell ? Long.compare(kb, ka) : Long.compare(ka, kb);
        if (byPrice != 0) return byPrice;
        return Double.compare(levelCap(ob, lb, sell), levelCap(oa, la, sell));   // larger cap first
    }

    /** Parse + verify a single order coin. Returns null if missing fields or the signature is invalid. */
    public static Order verifyCoin(LazySodium ls, JSONObject coin) {
        if (coin == null) return null;
        try {
            String orderHex = stateVal(coin, 99);
            String pkHex = stateVal(coin, 1);
            String sigHex = stateVal(coin, 2);
            if (orderHex == null || pkHex == null || sigHex == null) return null;
            byte[] msg = Hex.from(orderHex);
            byte[] pk = Hex.from(pkHex);
            byte[] sig = Hex.from(sigHex);
            if (sig.length != Sign.BYTES || pk.length != Sign.PUBLICKEYBYTES) return null;
            if (!ls.cryptoSignVerifyDetached(sig, msg, msg.length, pk)) return null;
            Order o = Order.fromJson(new JSONObject(new String(msg, StandardCharsets.UTF_8)));
            o.signerPk = "0x" + Hex.to(pk);
            o.coinid = coin.optString("coinid", "");
            o.createdBlock = wholeBlock(coin.opt("created"));   // -1 when absent or malformed: never live
            return o;
        } catch (Exception e) {
            return null;
        }
    }

    /** Read a coin state value by port, handling both [{port,data}] arrays and simplestate maps. */
    private static String stateVal(JSONObject coin, int port) {
        // simplestate:true → "state" is a JSON object keyed by port string
        JSONObject sm = coin.optJSONObject("state");
        if (sm != null) {
            String v = sm.optString(String.valueOf(port), null);
            return v == null || v.isEmpty() ? null : v;
        }
        JSONArray sa = coin.optJSONArray("state");
        if (sa != null) {
            for (int i = 0; i < sa.length(); i++) {
                JSONObject e = sa.optJSONObject(i);
                if (e != null && e.optInt("port", -1) == port) {
                    String d = e.optString("data", "");
                    return d.isEmpty() ? null : d;
                }
            }
        }
        return null;
    }
}
