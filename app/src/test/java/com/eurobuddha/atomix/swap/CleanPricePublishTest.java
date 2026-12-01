// VENDORED VERBATIM from apks/atomix 0.2.57 app/src/test/java/com/eurobuddha/atomix/swap/CleanPricePublishTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import android.content.SharedPreferences;
import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.EthHtlc;
import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.comms.*;
import com.goterl.lazysodium.LazySodium;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.JSONObject;
import org.junit.*;
import org.mockito.MockedStatic;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 0.2.56 — port of atomix-mds 0.1.83 (clean decimal prices; honour.test.js part 2) and 0.1.88 (offSent: a user's
 * withdraw is the newest thing on the book; userwithdraw.test.js 1a). The publish path is the real
 * SwapOrderBook.publish with the transport stubbed.
 */
public class CleanPricePublishTest {
    static final String USDT = EthNet.MAINNET.token("USDT").address;
    TradingContext saved;
    @Before public void before() {
        saved = TradingContext.active(); TradingContext.setActive(TradingContext.MINIMA, null);
        OrderHistory.resetForTest(); PublishGate.resetOwedForTest(); PublishGate.release(PublishGate.ORDER); SwapEngine.ETH_FIRST_PAUSED = false;
    }
    @After public void after() {
        TradingContext.setActive(saved, null); OrderHistory.resetForTest(); PublishGate.resetOwedForTest(); PublishGate.release(PublishGate.ORDER);
        SwapEngine.ETH_FIRST_PAUSED = true;
        SharedPreferences p = mock(SharedPreferences.class); SharedPreferences.Editor ed = mock(SharedPreferences.Editor.class);
        when(p.edit()).thenReturn(ed); when(ed.remove(anyString())).thenReturn(ed); PriceOracle.resetForSwitch(p);
    }

    @Test public void cleanPriceIsTheNearestTenPlaceDecimalAndNeverTouchesAnythingElse() {
        assertEquals(0.0029106, Order.cleanPrice(0.0029105999999999997), 0);
        assertEquals(0.0028518, Order.cleanPrice(0.0028518000000000003), 0);
        assertEquals(1.0, Order.cleanPrice(1.0000000000000002), 0);
        assertEquals("a 10-dp price is unchanged", 0.0029106123, Order.cleanPrice(0.0029106123), 0);
        assertEquals("a price that would round to 0 is left as it is", 3e-11, Order.cleanPrice(3e-11), 0);
        assertTrue(Double.isNaN(Order.cleanPrice(Double.NaN)));
        assertEquals(-1.0, Order.cleanPrice(-1.0), 0);
    }

    static Order ladderOf(double[] bids, double[] asks) {
        Order o = new Order(); o.market = TradingContext.MINIMA; o.minimaPublicKey = "0x" + "cd".repeat(32); o.ethAddress = "0x" + "12".repeat(20);
        Order.Pair p = new Order.Pair(true, 0, 0, 0);
        for (double b : bids) p.bids.add(new Order.Level(b, 5000));
        for (double a : asks) p.asks.add(new Order.Level(a, 5000));
        Order.sanitize(p); o.pairs.put("USDT", p); return o;
    }
    static JSONObject sell(String usdt) throws Exception {
        return new JSONObject().put("tokenamount", "5000").put("state", new JSONObject().put("1", usdt));
    }
    static EthHtlc.Contract buy(String usdt) {
        EthHtlc.Contract c = new EthHtlc.Contract(); c.tokenContract = USDT;
        c.requestAmount = new BigInteger("5000").multiply(BigInteger.TEN.pow(18));
        c.amount = new BigDecimal(usdt).movePointRight(6).toBigIntegerExact(); return c;
    }
    /** a taker's USDT for 5000 coins at a price: a sell is truncated, a buy rounded up (MainActivity's leg math) */
    static String sellUsdt(String price) { return new BigDecimal("5000").multiply(new BigDecimal(price)).setScale(6, RoundingMode.DOWN).toPlainString(); }
    static String buyUsdt(String price) { return new BigDecimal("5000").multiply(new BigDecimal(price)).setScale(6, RoundingMode.UP).toPlainString(); }

    /** The sweep (donor: mids 0.0020000..0.0040000 in 1e-7 steps x 6 levels a side, step 1 %): a lock priced on a
     *  level's DECIMAL price (as the previous order or another client carries it) is accepted by the maker's own gate
     *  once published prices are clean; a lock priced on the published number is accepted before and after. */
    @Test public void sweepEveryPeggedLadderPrice() throws Exception {
        try (HonourReplacedOrderTest.Maker m = new HonourReplacedOrderTest.Maker()) {
            SwapEngine e = m.engine;
            int n = 0, moved = 0, decBefore = 0, decAfter = 0, sameBefore = 0, sameAfter = 0; double maxMove = 0;
            for (int k = 20000; k <= 40000; k++) {
                double mid = k / 1e7;
                for (int i = 1; i <= 6; i++) for (boolean bid : new boolean[]{true, false}) {
                    double raw = mid * (bid ? 1 - i * 1.0 / 100.0 : 1 + i * 1.0 / 100.0);   // PriceOracle.applyPeg's formula (bias 0)
                    double clean = Order.cleanPrice(raw);
                    n++; if (clean != raw) moved++; maxMove = Math.max(maxMove, Math.abs(clean - raw));
                    String dec = BigDecimal.valueOf(clean).toPlainString(), pub = BigDecimal.valueOf(raw).toPlainString();
                    String dTake = bid ? sellUsdt(dec) : buyUsdt(dec), rTake = bid ? sellUsdt(pub) : buyUsdt(pub);
                    e.setMyOrder(bid ? ladderOf(new double[]{raw}, new double[0]) : ladderOf(new double[0], new double[]{raw}));
                    boolean okRawD = bid ? e.acceptTakerSellMinima(sell(dTake), USDT) : e.acceptTakerBuyMinima(buy(dTake));
                    if (!(bid ? e.acceptTakerSellMinima(sell(rTake), USDT) : e.acceptTakerBuyMinima(buy(rTake)))) sameBefore++;
                    if (!okRawD) decBefore++;
                    if (clean == raw) { if (!okRawD) decAfter++; continue; }
                    e.setMyOrder(bid ? ladderOf(new double[]{clean}, new double[0]) : ladderOf(new double[0], new double[]{clean}));
                    if (!(bid ? e.acceptTakerSellMinima(sell(dTake), USDT) : e.acceptTakerBuyMinima(buy(dTake)))) decAfter++;
                    String cTake = bid ? sellUsdt(dec) : buyUsdt(dec);
                    if (!(bid ? e.acceptTakerSellMinima(sell(cTake), USDT) : e.acceptTakerBuyMinima(buy(cTake)))) sameAfter++;
                }
            }
            System.out.println("price sweep: " + n + " ladder prices, " + moved + " carried float noise (max move " + maxMove + "); a lock priced on the decimal price: "
                    + decBefore + " declined before cleaning, " + decAfter + " after; priced on the published number itself: " + sameBefore + " / " + sameAfter);
            assertEquals("20001 mids x 12 prices", 240012, n);
            assertTrue("no price moves by more than 1e-10", maxMove <= 1e-10);
            assertTrue("before cleaning a measurable share of decimal-priced locks was declined (" + decBefore + ")", decBefore > 1000);
            assertEquals("after cleaning every decimal-priced lock is accepted, both sides", 0, decAfter);
            assertEquals("a lock priced on the published number is accepted before and after", Arrays.asList(0, 0), Arrays.asList(sameBefore, sameAfter));
        }
    }

    @Test public void thePegSavesTheCleanLadderTheResponderArmsWith() {
        Map<String, Object> v = new HashMap<>();
        v.put(PriceOracle.P_ENABLE, Boolean.TRUE); v.put(PriceOracle.P_STEP, "1"); v.put(PriceOracle.P_SIZE, "5000"); v.put(PriceOracle.P_LEVELS, "6");
        v.put(PriceOracle.P_LAST_OK, System.currentTimeMillis()); v.put(PriceOracle.P_LAST_PRICE, "0.00294");
        SharedPreferences p = mock(SharedPreferences.class); SharedPreferences.Editor ed = mock(SharedPreferences.Editor.class);
        when(p.edit()).thenReturn(ed);
        when(ed.putString(anyString(), nullable(String.class))).thenAnswer(i -> { v.put(i.getArgument(0), i.getArgument(1)); return ed; });
        when(ed.remove(anyString())).thenReturn(ed); when(ed.putLong(anyString(), anyLong())).thenReturn(ed); when(ed.putBoolean(anyString(), anyBoolean())).thenReturn(ed);
        when(p.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> v.get(i.<String>getArgument(0)) instanceof Boolean ? v.get(i.<String>getArgument(0)) : i.getArgument(1));
        when(p.getString(anyString(), nullable(String.class))).thenAnswer(i -> v.get(i.<String>getArgument(0)) instanceof String ? v.get(i.<String>getArgument(0)) : i.getArgument(1));
        when(p.getLong(anyString(), anyLong())).thenAnswer(i -> v.get(i.<String>getArgument(0)) instanceof Long ? v.get(i.<String>getArgument(0)) : i.getArgument(1));
        PriceOracle.resetForSwitch(p); v.put(PriceOracle.P_LAST_OK, System.currentTimeMillis()); v.put(PriceOracle.P_LAST_PRICE, "0.00294"); PriceOracle.init(p);
        Order o = new Order(); o.pairs.put("USDT", new Order.Pair(true, 0, 0, 0));
        assertEquals(PriceOracle.PEG_APPLIED, PriceOracle.applyPeg(o, p));
        Order armed = Order.fromConfigJson((String) v.get("order_config"));
        for (Order.Level l : armed.pairs.get("USDT").bids) assertEquals("saved bid " + l.price + " is clean", Order.cleanPrice(l.price), l.price, 0);
        for (Order.Level l : armed.pairs.get("USDT").asks) assertEquals("saved ask " + l.price + " is clean", Order.cleanPrice(l.price), l.price, 0);
        boolean noisy = false;
        for (int i = 1; i <= 6; i++) { double raw = 0.00294 * (1 - i / 100.0); noisy |= Order.cleanPrice(raw) != raw; }
        assertTrue("(the raw ladder at this mid does carry float noise)", noisy);
    }

    private static final class Pub {
        final NodeApi node = mock(NodeApi.class); final LazySodium sodium = mock(LazySodium.class);
        final CommsIdentity identity = CommsIdentity.fromKeys(new byte[32], new byte[32], new byte[32], new byte[64]);
        final List<String> posted = new ArrayList<>(); final List<CommsTransport.SendCb> pending = new ArrayList<>();
        Pub() { when(sodium.cryptoSignDetached(any(byte[].class), any(byte[].class), anyLong(), any(byte[].class))).thenReturn(true); }
        void stub(MockedStatic<CommsTransport> t) {
            t.when(() -> CommsTransport.postBlob(any(), anyString(), anyString(), anyString(), anyString(), any(), any(), any()))
                    .thenAnswer(i -> { posted.add(new String(Hex.from(i.getArgument(4)), StandardCharsets.UTF_8)); pending.add(i.getArgument(7)); return null; });
        }
        CommsTransport.SendCb publish(Order o) { CommsTransport.SendCb r = mock(CommsTransport.SendCb.class); SwapOrderBook.publish(node, sodium, identity, o, r); return r; }
    }

    @Test public void theSignedOrderCarriesCleanPricesAndTheOrderInMemoryIsTheOneSigned() throws Exception {
        Pub p = new Pub();
        Order o = ladderOf(new double[]{0.0029105999999999997, 0.0028518000000000003}, new double[]{1.0000000000000002});
        o.pairs.get("USDT").bids.get(0).amount = 4999.123456789; o.usdtAvail = 1e9; o.minimaAvail = 1e9;
        try (MockedStatic<CommsTransport> t = mockStatic(CommsTransport.class)) {
            p.stub(t); p.publish(o);
        }
        String signed = p.posted.get(0);
        assertTrue(signed, signed.contains("\"p\":0.0029106") && signed.contains("\"p\":0.0028518") && !signed.contains("0.00291059999")
                && !signed.contains("0.0028518000000000003") && !signed.contains("1.0000000000000002"));
        assertTrue("amounts are never rounded", signed.contains("4999.123456789"));
        assertEquals("the scalars follow", 0.0029106, o.pairs.get("USDT").sell, 0);
        assertEquals("the order kept in memory IS the one signed", 0.0029106, o.pairs.get("USDT").bids.get(0).price, 0);
    }

    @Test public void aPublishRemembersTheOrderItReplacedOnlyOnceItWentOut() throws Exception {
        Pub p = new Pub();
        try (MockedStatic<CommsTransport> t = mockStatic(CommsTransport.class)) {
            p.stub(t);
            OrderHistory.noteTip(100);
            Order a = ladderOf(new double[]{0.003}, new double[0]); a.usdtAvail = 1e9; p.publish(a); p.pending.get(0).onSent("tx-a");
            OrderHistory.noteTip(103);
            Order b = ladderOf(new double[]{0.0029}, new double[0]); b.usdtAvail = 1e9; p.publish(b);
            assertTrue("in flight: nothing remembered yet", OrderHistory.replaced().isEmpty());
            p.pending.get(1).onSent("tx-b");
            assertEquals(1, OrderHistory.replaced().size());
            assertSame(a, OrderHistory.replaced().get(0).order);
            assertEquals("replaced at the tip the replacing publish started at", 103, OrderHistory.replaced().get(0).replacedAtBlock);
            Order tomb = ladderOf(new double[]{0.0029}, new double[0]); tomb.pairs.get("USDT").enable = false; p.publish(tomb);
            assertTrue("a withdraw clears it before it is even sent", OrderHistory.replaced().isEmpty());
        }
    }

    @Test public void aUserWithdrawThatDidNotGoOutIsSentAgainByTheKeepAliveOnceQuietly() throws Exception {
        Pub p = new Pub();
        try (MockedStatic<CommsTransport> t = mockStatic(CommsTransport.class); MockedStatic<android.os.SystemClock> clock = mockStatic(android.os.SystemClock.class)) {
            clock.when(android.os.SystemClock::elapsedRealtime).thenReturn(1_000_000L);
            p.stub(t);
            Order live = ladderOf(new double[]{0.003}, new double[0]); live.usdtAvail = 1e9; p.publish(live); p.pending.get(0).onSent("tx-live");
            assertFalse(PublishGate.tombstoneOwed(TradingContext.MINIMA));
            Order tomb = ladderOf(new double[]{0.003}, new double[0]); tomb.pairs.get("USDT").enable = false;
            p.publish(tomb); p.pending.get(1).onFailed("node busy");                 // the user's withdraw: its send failed
            assertTrue("the book still shows the market live: a tombstone is owed", PublishGate.tombstoneOwed(TradingContext.MINIMA));
            assertFalse("owed only for that market", PublishGate.tombstoneOwed(TradingContext.MXUSDT));
            Order saved = ladderOf(new double[]{0.003}, new double[0]);
            SwapOrderBook.resendOwedTombstone(p.node, p.sodium, p.identity, saved, "0x" + "cd".repeat(32), "0x" + "12".repeat(20));
            assertEquals("the keep-alive sends it again", 3, p.posted.size());
            assertFalse("as a tombstone", new JSONObject(p.posted.get(2)).getJSONObject("pairs").getJSONObject("USDT").getBoolean("en"));
            SwapOrderBook.resendOwedTombstone(p.node, p.sodium, p.identity, ladderOf(new double[]{0.003}, new double[0]), "0x" + "cd".repeat(32), "0x" + "12".repeat(20));
            assertEquals("one at a time (the publish slot is held while it is in flight)", 3, p.posted.size());
            p.pending.get(2).onSent("tx-tomb");
            assertFalse("on the wire: settled", PublishGate.tombstoneOwed(TradingContext.MINIMA));
            SwapOrderBook.resendOwedTombstone(p.node, p.sodium, p.identity, ladderOf(new double[]{0.003}, new double[0]), "0x" + "cd".repeat(32), "0x" + "12".repeat(20));
            assertEquals("a withdraw that went out is not re-sent", 3, p.posted.size());
            // a later failed withdraw, then the user's own Publish: the market is on again, nothing owed
            Order tomb2 = ladderOf(new double[]{0.003}, new double[0]); tomb2.pairs.get("USDT").enable = false;
            p.publish(tomb2); p.pending.get(3).onFailed("node busy");
            assertTrue(PublishGate.tombstoneOwed(TradingContext.MINIMA));
            Order again = ladderOf(new double[]{0.003}, new double[0]); again.usdtAvail = 1e9; p.publish(again); p.pending.get(4).onSent("tx-again");
            assertFalse("the user's own publish went out: nothing owed", PublishGate.tombstoneOwed(TradingContext.MINIMA));
        }
    }
}
