// VENDORED VERBATIM from apks/atomix 0.2.75 app/src/test/java/com/eurobuddha/atomix/swap/TradeLimitsTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.content.SharedPreferences;
import android.os.Handler;

import com.eurobuddha.atomix.Handover;
import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.EthHtlc;
import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.comms.CommsIdentity;
import com.eurobuddha.comms.CommsTransport;
import com.eurobuddha.comms.Hex;
import com.eurobuddha.comms.NodeApi;
import com.goterl.lazysodium.LazySodium;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** The owner's rule, 30 Nov 2026: "1 dollar minimum execution, $5 minimum market" — in both markets, at the 6-decimal
 *  USDT grain, exactly $5.000000 and exactly $1.000000 passing. */
public class TradeLimitsTest {
    private TradingContext saved;
    @Before public void save() { saved = TradingContext.active(); }
    @After public void restore() { TradingContext.setActive(saved, null); }

    // A price near 1 for the MxUSD market and a real-world MINIMA price, each with amounts either side of the line.
    // {price, amount worth $4.999999, amount worth $5.000000}
    private static final double[][] FLOOR_EDGES = {
            {1.0, 4.999999, 5}, {0.9985, 5.007511, 5.007512},          // MxUSD
            {0.0028, 1785.714285, 1785.714286}, {0.0025, 1999.9996, 2000}, // MINIMA
    };

    @Test public void theTwoNumbersLiveInOnePlace() {
        assertEquals(0, new BigDecimal("5").compareTo(Order.MAKE_FLOOR_USD));
        assertEquals(0, new BigDecimal("1").compareTo(Order.TAKE_MIN_USD));
        assertEquals("4.999999", Order.usdText(Order.usdWorth(1785.714285, 0.0028)));
        assertEquals("5", Order.usdText(Order.usdWorth(1785.714286, 0.0028)));   // 5.0000000008 truncated, never rounded
        assertEquals("0", Order.usdText(Order.usdWorth(Double.NaN, 1)));
        assertEquals("0", Order.usdText(Order.usdWorth("not a number")));
    }

    // ---------------------------------------------------------------- book side (what takers see and route to)

    private static JSONObject wire(double minimaAvail, double usdtAvail, double[][] bids, double[][] asks) throws Exception {
        JSONObject pair = new JSONObject().put("en", true).put("buy", 0).put("sell", 0).put("min", 0);
        if (bids != null) { JSONArray a = new JSONArray(); for (double[] l : bids) a.put(new JSONObject().put("p", l[0]).put("a", l[1])); pair.put("bids", a); }
        if (asks != null) { JSONArray a = new JSONArray(); for (double[] l : asks) a.put(new JSONObject().put("p", l[0]).put("a", l[1])); pair.put("asks", a); }
        return new JSONObject().put("mpk", "0x1234").put("eth", "0x" + "12".repeat(20)).put("cid", "peer").put("ts", 1)
                .put("bal", new JSONObject().put("u", usdtAvail).put("m", minimaAvail)).put("pairs", new JSONObject().put("USDT", pair));
    }

    @Test public void aLevelUnderFiveDollarsIsNotInTheBookAndFiveDollarsIs() throws Exception {
        for (double[] e : FLOOR_EDGES) {
            double price = e[0], under = e[1], at = e[2];
            Order hidden = Order.fromJson(wire(1e9, 1e9, new double[][]{{price, under}}, new double[][]{{price, under}}));
            assertTrue("bid worth $4.999999 at " + price, hidden.effectiveBids("USDT").isEmpty());
            assertTrue("ask worth $4.999999 at " + price, hidden.effectiveAsks("USDT").isEmpty());
            assertFalse("the sole level gone: the maker is not live to a taker", SwapOrderBook.makerLive(hidden, "USDT", true));
            assertFalse(SwapOrderBook.makerLive(hidden, "USDT", false));
            assertFalse(hidden.hasLiquidity());

            Order shown = Order.fromJson(wire(1e9, 1e9, new double[][]{{price, at}}, new double[][]{{price, at}}));
            assertEquals("bid worth exactly $5.000000 at " + price, 1, shown.effectiveBids("USDT").size());
            assertEquals(1, shown.effectiveAsks("USDT").size());
            assertTrue(SwapOrderBook.makerLive(shown, "USDT", true));
            assertTrue(SwapOrderBook.levelCap(shown, shown.effectiveAsks("USDT").get(0), false) >= at - 1e-9);
        }
    }

    @Test public void onlyTheDustLevelIsDroppedAndTheBestPriceFollows() throws Exception {
        // MINIMA market ladder: best bid is dust (1000 MINIMA at 0.0029 = $2.90), the next two are real.
        Order o = Order.fromJson(wire(1e9, 1e9,
                new double[][]{{0.0029, 1000}, {0.0028, 5000}, {0.0027, 1851.851852}},
                new double[][]{{0.0030, 1666.666667}, {0.0031, 1000}}));
        List<Order.Level> bids = o.effectiveBids("USDT"), asks = o.effectiveAsks("USDT");
        assertEquals(2, bids.size());
        assertEquals(0.0028, bids.get(0).price, 0);
        assertEquals(0.0028, o.pairs.get("USDT").sell, 0);   // legacy scalar = the best level still shown
        assertEquals(1, asks.size());
        assertEquals(0.0030, asks.get(0).price, 0);
        assertEquals("the $2.90 bid and the $3.10 ask", 2, o.floorDropped);
    }

    @Test public void aLevelTakenDownBelowFiveDollarsDisappears() throws Exception {
        // The maker's balance after fills backs only part of the level: the shown size is the backed size, then the floor.
        Order still = Order.fromJson(wire(5, 5, new double[][]{{1.0, 100}}, new double[][]{{1.0, 100}}));
        assertEquals(5, still.effectiveAsks("USDT").get(0).amount, 1e-12);
        assertEquals(5, still.effectiveBids("USDT").get(0).amount, 1e-12);
        Order gone = Order.fromJson(wire(4.999999, 4.999999, new double[][]{{1.0, 100}}, new double[][]{{1.0, 100}}));
        assertTrue(gone.effectiveAsks("USDT").isEmpty());
        assertTrue(gone.effectiveBids("USDT").isEmpty());
        // MINIMA market: 100000 MINIMA advertised at 0.0028, only 1785.714285 MINIMA / $4.999999 USDT still backing it
        Order minima = Order.fromJson(wire(1785.714285, 4.999999, new double[][]{{0.0028, 100000}}, new double[][]{{0.0028, 100000}}));
        assertFalse(minima.hasLiquidity());
    }

    @Test public void aLegacySinglePriceMakerIsJudgedByItsBackedSizeAndNotResurrected() throws Exception {
        JSONObject w = wire(4, 4.999999, null, null);
        w.getJSONObject("pairs").getJSONObject("USDT").put("buy", 1.0).put("sell", 0.99);
        Order dust = Order.fromJson(w);
        assertTrue("synthetic ask: 4 MxUSD at $1", dust.effectiveAsks("USDT").isEmpty());
        assertTrue("synthetic bid: $4.999999 of USDT", dust.effectiveBids("USDT").isEmpty());
        assertEquals(0, dust.pairs.get("USDT").buy, 0);
        assertEquals(0, dust.pairs.get("USDT").sell, 0);
        w = wire(5, 5, null, null);
        w.getJSONObject("pairs").getJSONObject("USDT").put("buy", 1.0).put("sell", 0.99);
        Order live = Order.fromJson(w);
        assertEquals(1, live.effectiveAsks("USDT").size());
        assertEquals(1, live.effectiveBids("USDT").size());
    }

    // ---------------------------------------------------------------- maker side (what is signed and published)

    private static Order mine(TradingContext market) {
        TradingContext.setActive(market, null);
        Order o = new Order(); o.minimaPublicKey = "0x1234"; o.ethAddress = "0x" + "12".repeat(20);
        o.minimaAvail = 1e9; o.usdtAvail = 1e9;
        o.pairs.put("USDT", new Order.Pair(true, 0, 0, 0));
        return o;
    }

    /** Publish through the real chokepoint and return the order as a peer reads it back off the wire. */
    private static Order published(Order o) throws Exception {
        NodeApi node = mock(NodeApi.class);
        LazySodium sodium = mock(LazySodium.class);
        when(sodium.cryptoSignDetached(any(byte[].class), any(byte[].class), anyLong(), any(byte[].class))).thenReturn(true);
        CommsIdentity id = CommsIdentity.fromKeys(new byte[32], new byte[32], new byte[32], new byte[64]);
        CommsTransport.SendCb cb = mock(CommsTransport.SendCb.class);
        final String[] blob = {null};
        try (MockedStatic<CommsTransport> transport = mockStatic(CommsTransport.class)) {
            transport.when(() -> CommsTransport.postBlob(any(), anyString(), anyString(), anyString(), anyString(), any(), any(), any()))
                    .thenAnswer(i -> { blob[0] = i.getArgument(4); ((CommsTransport.SendCb) i.getArgument(7)).onSent("fixture-tx"); return null; });
            SwapOrderBook.publish(node, sodium, id, o, cb);
        }
        verify(cb).onSent("fixture-tx");
        return Order.fromJson(new JSONObject(new String(Hex.from(blob[0]), StandardCharsets.UTF_8)));
    }

    @Test public void publishingLeavesOutLevelsUnderFiveDollarsAndSaysHowMany() throws Exception {
        for (double[] e : FLOOR_EDGES) {
            TradingContext market = e[0] < 0.5 ? TradingContext.MINIMA : TradingContext.MXUSDT;
            double price = e[0];
            Order o = mine(market);
            Order.Pair p = o.pairs.get("USDT");
            p.asks.add(new Order.Level(price * 1.01, e[2] / 1.01 * 2));   // ~$10: kept
            p.asks.add(new Order.Level(price * 1.02, e[1] / 1.02));       // under $5: left out
            p.bids.add(new Order.Level(price, e[1]));                      // $4.999999: left out
            p.bids.add(new Order.Level(price * 0.99, e[2] / 0.99 * 3));   // ~$15: kept
            Order wire = published(o);
            assertEquals(2, o.floorDropped);
            assertEquals("2 levels under $5 are not published.", Order.floorNote(o.floorDropped, false));
            assertEquals(1, wire.effectiveAsks("USDT").size());
            assertEquals(price * 1.01, wire.effectiveAsks("USDT").get(0).price, 0);
            assertEquals(1, wire.effectiveBids("USDT").size());
            assertEquals(price * 0.99, wire.effectiveBids("USDT").get(0).price, 0);
            assertEquals("legacy best-bid scalar follows the level actually published", price * 0.99, wire.pairs.get("USDT").sell, 0);
        }
        assertEquals("1 level under $5 is not published.", Order.floorNote(1, false));
        assertNull(Order.floorNote(0, false));
    }

    @Test public void aMarketWhollyUnderFiveDollarsGoesOutAsTheWithdrawalTombstone() throws Exception {
        for (TradingContext market : TradingContext.values()) {
            Order o = mine(market);
            double price = market == TradingContext.MINIMA ? 0.0028 : 1.0;
            o.pairs.get("USDT").asks.add(new Order.Level(price, market == TradingContext.MINIMA ? 1000 : 2));   // $2.80 / $2
            o.pairs.get("USDT").bids.add(new Order.Level(price, market == TradingContext.MINIMA ? 1785.714285 : 4.999999));
            Order wire = published(o);
            assertFalse("no level and no synthetic fallback survives: peers drop this maker", wire.hasLiquidity());
            assertFalse(o.hasLiquidity());
            assertEquals(2, o.floorDropped);
            assertEquals("Nothing is published: every level is under $5, the smallest a market may show.", Order.floorNote(o.floorDropped, true));
        }
    }

    @Test public void aWithdrawalTombstoneIsUnchanged() throws Exception {
        Order o = mine(TradingContext.MXUSDT);
        o.pairs.get("USDT").asks.add(new Order.Level(1.0, 2));
        o.pairs.get("USDT").enable = false;   // how every withdrawal is published
        Order wire = published(o);
        assertFalse(wire.hasLiquidity());
        assertEquals("a disabled pair is not counted as left out", 0, o.floorDropped);
    }

    // ---------------------------------------------------------------- taker start (the engine chokepoint)

    private SwapEngine engine; private MinimaHtlc minima; private SwapDb db;

    private void engineIn(TradingContext market) {
        TradingContext.setActive(market, null);
        Handover.load(mock(SharedPreferences.class));
        com.eurobuddha.atomix.IdentityWatch.resetForTest();
        minima = mock(MinimaHtlc.class);
        when(minima.ready()).thenReturn(true);
        when(minima.activeToken()).thenReturn(market.tokenId);
        EthWallet wallet = mock(EthWallet.class);
        when(wallet.ready()).thenReturn(true);
        db = mock(SwapDb.class);
        engine = new SwapEngine(mock(NodeApi.class), minima, db, wallet, mock(Handler.class), mock(SwapEngine.Notifier.class));
        engine.gasReadingForTest(java.math.BigInteger.TEN.pow(18));
        engine.setMyMinimaPk("0x" + "bb".repeat(32));
        engine.setMyPubkeys(Collections.singleton("0x" + "bb".repeat(32)));
        engine.setNetwork(mock(EthRpc.class), EthNet.MAINNET);
    }
    @After public void stopEngine() {
        if (engine == null) return;
        SwapEngine.ageStartMarkersForTest(SwapEngine.START_MARKER_TTL_MS + 1);
        SwapEngine.initiatorStarting();
        engine.shutdown();
    }

    /** No secret, no block read, no recovery row, no lock. */
    private void assertNothingStarted() {
        verify(minima, never()).generateSecret(any());
        verify(minima, never()).currentBlock(any());
        verify(minima, never()).lock(any(), any(), any(), any(), any(), any(), anyInt(), any(), any());
        verify(db, never()).prepareInitiator(any(), any(), any(), any());
        verify(db, never()).upsertSwap(any());
    }

    private String start(TradingContext market, boolean sell, String minimaAmount, String usdt) {
        Order maker = new Order();
        maker.market = market; maker.minimaPublicKey = "0x5678"; maker.ethAddress = "0x" + "12".repeat(20);
        final String[] err = {null};
        SwapEngine.StartCb cb = new SwapEngine.StartCb() { public void ok(String h) {} public void err(String m) { err[0] = m; } };
        if (sell) engine.startMinimaToErc20(maker, minimaAmount, "USDT", usdt, cb);
        else engine.startErc20ToMinima(maker, "USDT", usdt, minimaAmount, cb);
        return err[0];
    }

    @Test public void aSwapUnderOneDollarIsRefusedBeforeAnythingIsReservedRecordedOrLocked() {
        for (TradingContext market : TradingContext.values()) for (boolean sell : new boolean[]{true, false}) {
            double price = market == TradingContext.MINIMA ? 0.0028 : 1.0;
            String coins = market == TradingContext.MINIMA ? "357.142857" : "0.999999";
            String usdt = Order.usdWorth(Double.parseDouble(coins), price).toPlainString();   // what the take dialog computes
            assertEquals("0.999999", usdt);
            engineIn(market);
            String err = start(market, sell, coins, usdt);
            assertEquals("Not started, nothing was locked. The smallest swap is $1; this one is worth $0.999999.", err);
            assertNothingStarted();
            assertTrue("the \"sell\" reservation was never taken", SwapEngine.beginConsolidate());
            SwapEngine.endConsolidate();
            assertEquals("worth $0.5", "Not started, nothing was locked. The smallest swap is $1; this one is worth $0.5.", start(market, sell, coins, "0.500000"));
            stopEngine();
        }
    }

    @Test public void exactlyOneDollarStarts() {
        for (TradingContext market : TradingContext.values()) for (boolean sell : new boolean[]{true, false}) {
            String coins = market == TradingContext.MINIMA ? "357.142858" : "1";
            String usdt = Order.usdWorth(Double.parseDouble(coins), market == TradingContext.MINIMA ? 0.0028 : 1.0).toPlainString();
            assertEquals("1.000000", usdt);
            engineIn(market);
            assertNull(start(market, sell, coins, usdt));
            verify(minima).generateSecret(any());   // went on to the normal start
            stopEngine();
        }
    }

    @Test public void anOtcDealUnderOneDollarIsRefusedTheSameWay() {
        engineIn(TradingContext.MXUSDT);
        OtcDb.Deal d = new OtcDb.Deal();
        d.ref = "ab".repeat(16); d.currency = "mxusdt"; d.amount = "0.5"; d.price = "1"; d.side = OtcOffer.LP_BUYS_MINIMA;
        d.peerMinimaPk = "0x5678"; d.peerEthAddr = "0x" + "12".repeat(20);
        final String[] err = {null};
        engine.executeOtcDeal(d, new SwapEngine.StartCb() { public void ok(String h) {} public void err(String m) { err[0] = m; } });
        assertEquals("Not started, nothing was locked. The smallest swap is $1; this one is worth $0.5.", err[0]);
        assertNothingStarted();
    }

    // ---------------------------------------------------------------- maker responder

    private static final String HASH = "0x" + "44".repeat(32), TAKER = "0xTAKERCOMMS", MY_PK = "0x" + "CD".repeat(32);
    private final List<String[]> notices = new ArrayList<>();
    private final List<String> declines = new ArrayList<>();

    private void responder(TradingContext market, Order.Pair pair) {
        TradingContext.setActive(market, null);
        Handover.load(mock(SharedPreferences.class));
        com.eurobuddha.atomix.IdentityWatch.resetForTest();
        Handler ui = mock(Handler.class);
        when(ui.post(any())).thenAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return true; });
        EthWallet wallet = mock(EthWallet.class);
        when(wallet.address()).thenReturn("0x1111111111111111111111111111111111111111");
        try { when(wallet.ethBalanceWei(any())).thenReturn(BigInteger.TEN.pow(18)); }   // 0.2.73 S2b: a counter-leg admits its withdraw gas
        catch (java.io.IOException stubbing) { throw new AssertionError(stubbing); }
        try { com.eurobuddha.atomix.eth.JournalFixture.install(); } catch (Exception e) { throw new AssertionError(e); }   // 0.2.75: an empty journal
        minima = mock(MinimaHtlc.class);
        when(minima.activeToken()).thenReturn(market.tokenId);
        db = mock(SwapDb.class);
        when(db.getEvents(anyString())).thenReturn(new ArrayList<>());
        doAnswer(i -> { if (SwapDb.EV_DECLINED.equals(i.getArgument(1))) declines.add(i.getArgument(4)); return null; })
                .when(db).logEvent(anyString(), anyString(), anyString(), anyString(), anyString());
        engine = new SwapEngine(mock(NodeApi.class), minima, db, wallet, ui, mock(SwapEngine.Notifier.class));
        engine.gasReadingForTest(java.math.BigInteger.TEN.pow(18));
        engine.setNetwork(mock(EthRpc.class), EthNet.MAINNET);
        engine.setMyMinimaPk(MY_PK);
        engine.setNoticeSink((to, h, st, why, m) -> notices.add(new String[]{to, h, st, why}));
        Order mine = new Order(); mine.market = market; mine.pairs.put("USDT", pair); engine.setMyOrder(mine);
    }

    private static EthHtlc.Contract usdtLock(long usdtRaw, BigInteger wantMinimaWei) {
        EthHtlc.Contract c = new EthHtlc.Contract();
        c.contractId = EthHtlc.contractId(HASH); c.owner = "0x" + "11".repeat(20); c.receiver = "0x1111111111111111111111111111111111111111";
        c.tokenContract = "0xdac17f958d2ee523a2206206994597c13d831ec7"; c.hashlock = HASH;
        c.amount = BigInteger.valueOf(usdtRaw); c.requestAmount = wantMinimaWei; c.timelock = System.currentTimeMillis() / 1000 + 7200;
        return c;
    }

    /** A taker locked USDT and asked for my Minima coin (the buy handshake path). */
    private void answerBuy(EthHtlc.Contract c) throws Exception {
        SwapEngine.takerUnderstands13(HASH);
        engine.addIncomingHashlock(HASH, TAKER);
        EthHtlc eth = mock(EthHtlc.class);
        when(eth.getContractOn(anyString(), anyString())).thenReturn(c);
        java.lang.reflect.Method m = SwapEngine.class.getDeclaredMethod("checkCanCollectEth", EthHtlc.class, EthHtlc.Contract.class, int.class);
        m.setAccessible(true);
        try { m.invoke(engine, eth, c, 100); }
        catch (java.lang.reflect.InvocationTargetException androidLogStub) { if (!(androidLogStub.getCause() instanceof RuntimeException)) throw androidLogStub; }
    }

    private static Order.Pair ladder(double price, double amount, double min) {
        Order.Pair p = new Order.Pair(true, 0, 0, min);
        p.asks.add(new Order.Level(price, amount)); p.bids.add(new Order.Level(price, amount)); Order.sanitize(p);
        return p;
    }

    @Test public void theMakerDeclinesABuyUnderOneDollarThroughTheNoticePath() throws Exception {
        try {
            // MINIMA market: the taker locked $0.999999 for 357.142857 MINIMA at 0.0028
            responder(TradingContext.MINIMA, ladder(0.0028, 100000, 0));
            answerBuy(usdtLock(999_999, new BigDecimal("357.142857").movePointRight(18).toBigIntegerExact()));
            String reason = "Maker declined: the smallest swap is $1; this one is worth $0.999999.";
            assertEquals(Collections.singletonList(reason), declines);
            assertEquals(1, notices.size());
            assertArrayEquals(new String[]{TAKER, HASH, SwapEngine.NOTICE_DECLINED, reason}, notices.get(0));
            assertEquals("no coin reserved for the lock", 0, engine.cpInFlightSizeForTest());
            verify(minima, never()).myFreeCoins(any(), any());
        } finally { SwapEngine.HTLC13_TAKERS.clear(); }
    }

    @Test public void aBuyOfExactlyOneDollarIsAnsweredAndTheMakersOwnMinimumStillApplies() throws Exception {
        try {
            responder(TradingContext.MXUSDT, ladder(1.0, 100, 0));
            // the counter-leg's coin read fails: the reservation is released, as on any failed lock
            doAnswer(i -> { ((java.util.function.Consumer<String>) i.getArgument(1)).accept(null); return null; }).when(minima).myFreeCoins(any(), any());
            answerBuy(usdtLock(1_000_000, BigInteger.TEN.pow(18)));
            assertTrue("$1.000000 passes the take minimum: " + declines, declines.isEmpty());
            verify(minima).myFreeCoins(any(), any());   // went on to lock the counter-leg
            assertEquals(0, engine.cpInFlightSizeForTest());
            stopEngine(); declines.clear(); notices.clear(); SwapEngine.HTLC13_TAKERS.clear();
            // My own minimum (5 MxUSD) is larger than $1: a $2 take is still declined, by my ladder, not by the $1 rule.
            responder(TradingContext.MXUSDT, ladder(1.0, 100, 5));
            answerBuy(usdtLock(2_000_000, BigInteger.TEN.pow(18).multiply(BigInteger.valueOf(2))));
            assertEquals(1, declines.size());
            assertTrue(declines.get(0), declines.get(0).contains("didn't fit any level"));
        } finally { SwapEngine.HTLC13_TAKERS.clear(); }
    }

    private static JSONObject minimaLock(TradingContext market, String coins, String usdtWanted) throws Exception {
        return new JSONObject().put("tokenid", market.tokenId).put("amount", coins).put("tokenamount", coins)
                .put("state", new JSONObject().put("0", "0xEF").put("1", usdtWanted).put("2", EthNet.MAINNET.token("USDT").address)
                        .put("3", "1000").put("4", MY_PK).put("5", HASH).put("6", "0x" + "12".repeat(20)).put("7", "FALSE"));
    }

    @Test public void theMakerDeclinesASellUnderOneDollarAndRecordsWhy() throws Exception {
        responder(TradingContext.MINIMA, ladder(0.0028, 100000, 0));
        engine.checkCanSwapCoin(minimaLock(TradingContext.MINIMA, "357.142857", "0.999999"), 100);
        assertEquals(Collections.singletonList("Maker declined: the smallest swap is $1; this one is worth $0.999999."), declines);
        assertTrue("a sell carries no handshake: there is no taker address to send a notice to", notices.isEmpty());
        verify(db, never()).upsertSwap(any());
    }

    @Test public void aSellTheMakerHadAlreadyBegunAnsweringIsNotDeclined() throws Exception {
        responder(TradingContext.MXUSDT, ladder(0.1, 100, 0));   // (a ladder this take misses: the test stops before any lock)
        SwapDb.Swap begun = new SwapDb.Swap(); begun.hash = HASH; begun.role = "RESPONDER"; begun.status = SwapDb.ST_LOCKED;
        when(db.getSwap(HASH)).thenReturn(begun);   // the row lockEthCounterLeg records before its broadcast
        engine.checkCanSwapCoin(minimaLock(TradingContext.MXUSDT, "0.5", "0.5"), 100);
        assertTrue("a swap already in flight is never declined by the new minimum: " + declines, declines.isEmpty());
    }

    @Test public void aBuyAlreadyInFlightIsUntouched() throws Exception {
        try {
            responder(TradingContext.MXUSDT, ladder(1.0, 100, 0));
            SwapDb.Swap begun = new SwapDb.Swap(); begun.hash = HASH; begun.role = "RESPONDER"; begun.status = SwapDb.ST_LOCKED;
            when(db.getSwap(anyString())).thenReturn(begun);
            answerBuy(usdtLock(500_000, BigInteger.TEN.pow(17).multiply(BigInteger.valueOf(5))));
            assertTrue(declines.isEmpty());
            assertTrue(notices.isEmpty());
        } finally { SwapEngine.HTLC13_TAKERS.clear(); }
    }
}
