// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/HonourReplacedOrderTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import android.content.SharedPreferences;
import android.os.Handler;
import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.*;
import com.eurobuddha.comms.NodeApi;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.ExecutorService;
import org.json.JSONObject;
import org.junit.*;
import org.mockito.MockedConstruction;
import org.web3j.crypto.Credentials;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 0.2.56 — port of atomix-mds test/honour.test.js (0.1.83 / 0.1.84). Incident 30 Nov 2026 (the owner's own pegged
 * maker): a taker sold 4 x 5000 MINIMA into the bids of the order at block 2447553, locking at 2447554/56/58/60, while
 * the peg re-priced at 2447556 and 2447566. Judged against its CURRENT order only, the maker never answered locks 1 and 2
 * (lock 2 missed 0.0029106 by float noise: the new order carried 0.0029105999999999997). Now (1) a lock priced on one of
 * the maker's own orders REPLACED by another live order is answered when its coin was created at most
 * HONOUR_GRACE_BLOCKS after the replacing publish started, each replaced level at most once; any withdraw / halt /
 * switch / pause / price gate clears that history; (2) every published price is a clean decimal; (3) a ladder sell
 * lock not answered is recorded and notified once per hash and kind. Real SwapEngine responder (checkCanSwapCoin →
 * lockEthCounterLeg / checkCanCollectEth); the publish is OrderHistory's hook exactly as SwapOrderBook.publish calls
 * it (and once through SwapOrderBook.publish itself), with no price cleaning unless said.
 */
public class HonourReplacedOrderTest {
    static final String PK = "0x" + "CD".repeat(32), PEER = "0x" + "12".repeat(20), TX = "0x" + "34".repeat(32);
    static final String USDT = EthNet.MAINNET.token("USDT").address;
    TradingContext saved;

    @Before public void before() throws Exception {
        com.eurobuddha.atomix.eth.JournalFixture.install();   // re-review of 0.2.73 (6): a counter-leg reads the wallet's pending debits
        saved = TradingContext.active(); TradingContext.setActive(TradingContext.MINIMA, null);
        OrderHistory.resetForTest(); SwapEngine.resetDeclineNotifyForTest(); SwapEngine.setHostGate(null); PublishGate.resetOwedForTest();
    }
    @After public void after() {
        TradingContext.setActive(saved, null); OrderHistory.resetForTest(); SwapEngine.setHostGate(null); SwapEngine.resetDeclineNotifyForTest();
        SharedPreferences p = mock(SharedPreferences.class); SharedPreferences.Editor ed = mock(SharedPreferences.Editor.class);
        when(p.edit()).thenReturn(ed); when(ed.remove(anyString())).thenReturn(ed); PriceOracle.resetForSwitch(p);
    }

    /** One maker engine; everything that leaves the process stubbed and synchronous; the DB is an in-memory fake. */
    static final class Maker implements AutoCloseable {
        final MinimaHtlc minima = mock(MinimaHtlc.class); final SwapDb db = mock(SwapDb.class); final EthWallet wallet = mock(EthWallet.class);
        final EthRpc rpc = mock(EthRpc.class); final Handler ui = mock(Handler.class); final SwapEngine.Notifier notifier = mock(SwapEngine.Notifier.class);
        final ExecutorService worker = mock(ExecutorService.class); final List<Runnable> queue = new ArrayList<>();
        final Map<String, SwapDb.Swap> rows = new HashMap<>(); final List<SwapDb.Event> events = new ArrayList<>(); final List<String> notes = new ArrayList<>();
        final Map<String, Integer> locked = new HashMap<>(), attempts = new HashMap<>(); final SwapEngine engine; final MockedConstruction<EthHtlc> eth;
        /** the next newContract calls throw these, in order (then it answers TX) */
        final Deque<Exception> failures = new ArrayDeque<>();
        /** runs inside newContract before the journal's authorization check: a lock that waited in the account's queue */
        Runnable beforeLock = () -> {};
        long tick = 0;
        /** what the node shows now: the tip of the last poll, and the taker locks still unspent (review of 0.2.73: the
         *  maker re-reads both right before its counter-leg) */
        int tipNow = 0; final List<JSONObject> unspent = new ArrayList<>();
        Maker() throws Exception {
            doAnswer(i -> { ((MinimaHtlc.BlockCb) i.getArgument(0)).ok(tipNow); return null; }).when(minima).currentBlock(any());
            doAnswer(i -> { org.json.JSONArray a = new org.json.JSONArray();
                for (JSONObject c : unspent) if (MinimaHtlc.normKey(MinimaHtlc.stateAt(c, 5)).equals(MinimaHtlc.normKey(i.getArgument(0)))) a.put(c);
                ((java.util.function.Consumer<org.json.JSONArray>) i.getArgument(3)).accept(a); return null; })
                .when(minima).scanHtlcByHash(anyString(), anyInt(), anyInt(), any(), any());
            when(minima.activeToken()).thenReturn(TradingContext.MINIMA.tokenId); when(wallet.address()).thenReturn(PEER);
            when(wallet.creds()).thenReturn(Credentials.create("01")); when(wallet.ethBalanceWei(any())).thenReturn(BigInteger.TEN.pow(18));
            when(rpc.callStr(eq("eth_gasPrice"), any())).thenReturn("0x3b9aca00"); when(rpc.baseFeePerGasOrZero()).thenReturn(BigInteger.ZERO);
            when(rpc.latestBlockTimestamp()).thenReturn(System.currentTimeMillis() / 1000);
            when(ui.post(any())).thenAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return true; });
            doAnswer(i -> { notes.add(i.getArgument(0) + ": " + i.getArgument(1)); return null; }).when(notifier).notify(anyString(), anyString());
            when(db.getSwap(anyString())).thenAnswer(i -> rows.get(MinimaHtlc.normKey(i.getArgument(0))));
            doAnswer(i -> { SwapDb.Swap s = i.getArgument(0); rows.put(MinimaHtlc.normKey(s.hash), s); return null; }).when(db).upsertSwap(any());
            doAnswer(i -> { rows.remove(MinimaHtlc.normKey(i.getArgument(0))); return null; }).when(db).deleteSwap(anyString());
            doAnswer(i -> { SwapDb.Event e = new SwapDb.Event(); e.event = i.getArgument(1); e.token = i.getArgument(2); e.amount = i.getArgument(3);
                e.note = i.getArgument(4); e.id = ++tick; e.date = MinimaHtlc.normKey(i.getArgument(0)).hashCode(); events.add(0, e);
                hashes.put(e, MinimaHtlc.normKey(i.getArgument(0))); return null; }).when(db).logEvent(anyString(), anyString(), anyString(), anyString(), anyString());
            when(db.getEvents(anyString())).thenAnswer(i -> eventsOf(i.getArgument(0), null));
            when(db.hasEvent(anyString(), anyString())).thenAnswer(i -> !eventsOf(i.getArgument(0), i.getArgument(1)).isEmpty());
            when(db.haveSentCounterParty(anyString())).thenAnswer(i -> !eventsOf(i.getArgument(0), SwapDb.EV_CPSENT).isEmpty());
            engine = new SwapEngine(mock(NodeApi.class), minima, db, wallet, ui, notifier); engine.setNetwork(rpc, EthNet.MAINNET); engine.setMyMinimaPk(PK);
            Field f = SwapEngine.class.getDeclaredField("io"); f.setAccessible(true); ((ExecutorService) f.get(engine)).shutdownNow(); f.set(engine, worker);
            doAnswer(i -> { queue.add(i.getArgument(0)); return null; }).when(worker).execute(any());
            eth = mockConstruction(EthHtlc.class, (e, c) -> {
                when(e.allowance(anyString())).thenReturn(BigInteger.TEN.pow(30));
                when(e.newContract(anyString(), anyString(), anyString(), any(), anyString(), any(), any(), anyBoolean())).thenAnswer(i -> {
                    attempts.merge(MinimaHtlc.normKey(i.getArgument(2)), 1, Integer::sum);
                    beforeLock.run();
                    // the journal checks the client's authorization before signing and broadcast (EthTx.requireAuthorized)
                    if (c.arguments().size() > 3) EthTx.requireAuthorized((java.util.function.BooleanSupplier) c.arguments().get(3));
                    if (!failures.isEmpty()) throw failures.poll();
                    locked.merge(MinimaHtlc.normKey(i.getArgument(2)), 1, Integer::sum); return TX; });
            });
        }
        final Map<SwapDb.Event, String> hashes = new IdentityHashMap<>();
        List<SwapDb.Event> eventsOf(String h, String ev) {
            List<SwapDb.Event> out = new ArrayList<>();
            for (SwapDb.Event e : events) if (hashes.get(e).equals(MinimaHtlc.normKey(h)) && (ev == null || ev.equals(e.event))) out.add(e);
            return out;
        }
        /** one poll at {@code tip}: the engine's tip, then every visible lock routed to the responder */
        void see(int tip, JSONObject... locks) {
            tipNow = tip; unspent.clear(); unspent.addAll(Arrays.asList(locks));
            engine.onTip(tip);
            for (JSONObject c : locks) engine.checkCanSwapCoin(c, tip);
            while (!queue.isEmpty()) queue.remove(0).run();
        }
        int answered(JSONObject c) { return locked.getOrDefault(MinimaHtlc.normKey(MinimaHtlc.stateAt(c, 5)), 0); }
        List<String> declines(JSONObject c) { List<String> o = new ArrayList<>(); for (SwapDb.Event e : eventsOf(MinimaHtlc.stateAt(c, 5), SwapDb.EV_DECLINED)) o.add(0, e.note); return o; }
        List<String> kinds(JSONObject c) { List<String> o = new ArrayList<>(); for (SwapDb.Event e : eventsOf(MinimaHtlc.stateAt(c, 5), SwapDb.EV_DECLINED)) o.add(0, e.token); return o; }
        List<String> lockNotes() { List<String> o = new ArrayList<>(); for (String n : notes) if (n.startsWith("Lock not answered: ")) o.add(n); return o; }
        @Override public void close() { eth.close(); engine.shutdown(); }
    }

    static Order ladder(double[] bids, double[] asks) {
        Order o = new Order(); o.market = TradingContext.MINIMA; o.minimaPublicKey = PK; o.ethAddress = PEER;
        Order.Pair p = new Order.Pair(true, 0, 0, 0);
        for (double b : bids) p.bids.add(new Order.Level(b, 5000));
        for (double a : asks) p.asks.add(new Order.Level(a, 5000));
        Order.sanitize(p); o.pairs.put("USDT", p); return o;
    }
    /** a publish that went through, as SwapOrderBook.publish runs it (no price cleaning: the incident's exact numbers) */
    static Order pub(Maker m, double... bids) { return pub(m, ladder(bids, new double[0])); }
    static Order pub(Maker m, Order o) {
        OrderHistory.Pending p = OrderHistory.publishing(o); OrderHistory.published(p, o); m.engine.setMyOrder(o); return o;
    }
    static JSONObject lock(String id, int created, String give) { return lock(id, created, give, "5000"); }
    static JSONObject lock(String id, int created, String give, String recv) {
        try {
            return new JSONObject().put("coinid", "0x" + id.repeat(32)).put("tokenid", TradingContext.MINIMA.tokenId).put("amount", recv).put("tokenamount", recv)
                    .put("created", String.valueOf(created)).put("state", new JSONObject().put("0", "0xEF").put("1", give).put("2", USDT)
                            .put("3", String.valueOf(created + 144)).put("4", PK).put("5", "0x" + id.repeat(32)).put("6", PEER).put("7", "FALSE"));
        } catch (Exception e) { throw new RuntimeException(e); }
    }
    static List<Integer> replacedAt() { List<Integer> o = new ArrayList<>(); for (OrderHistory.Entry e : OrderHistory.replaced()) o.add(e.replacedAtBlock); return o; }

    static final double[] O1 = {0.0029403, 0.0029106, 0.0028809, 0.0028512};                                   // chain, order at 2447553
    static final double[] O2 = {0.0029105999999999997, 0.0028812, 0.0028518, 0.0028223999999999996};           // chain (first two), at 2447556
    static final double[] O3 = {0.0028809, 0.0028518000000000003, 0.0028226999999999996, 0.0027936};           // chain (first two), at 2447566
    final JSONObject L1 = lock("a1", 2447554, "14.7015"), L2 = lock("a2", 2447556, "14.553"), L3 = lock("a3", 2447558, "14.4045"), L4 = lock("a4", 2447560, "14.256");

    @Test public void theIncidentAsItHappenedAllFourAnsweredOnce() throws Exception {
        try (Maker m = new Maker()) {
            m.see(2447552); pub(m, O1);
            m.see(2447555); pub(m, O2);
            assertEquals("O1 is history, replaced at the tip its replacing publish started at", Arrays.asList(2447555), replacedAt());
            assertFalse("lock 1 does not fit the current order", m.engine.acceptTakerSellMinima(L1, USDT));
            assertFalse("lock 2 does not fit the current order (14.553 > 5000 x 0.0029105999999999997)", m.engine.acceptTakerSellMinima(L2, USDT));
            m.see(2447556, L1); m.see(2447558, L1, L2); m.see(2447560, L1, L2, L3); m.see(2447562, L1, L2, L3, L4);
            m.see(2447565, L1, L2, L3, L4); pub(m, O3);
            for (int t = 2447566; t <= 2447590; t += 2) m.see(t, L1, L2, L3, L4);
            assertEquals("ALL FOUR locks answered, each exactly once", Arrays.asList(1, 1, 1, 1), Arrays.asList(m.answered(L1), m.answered(L2), m.answered(L3), m.answered(L4)));
            assertTrue("no decline recorded, no 'not answered' notice", m.declines(L1).isEmpty() && m.declines(L2).isEmpty() && m.lockNotes().isEmpty());
            assertEquals("item 9: the history is still held 12 blocks after the replace (kept 12 + 60)", 2, OrderHistory.replaced().size());
            m.see(2447565 + 72); assertEquals("O2 is still held at replacedAtBlock + 72", 1, OrderHistory.replaced().size());
            m.see(2447565 + 73); assertEquals("gone once 12 + 60 blocks are behind the tip", 0, OrderHistory.replaced().size());
        }
    }

    @Test public void theIncidentSeenLateInAnyOrderTakesTheTightestLevels() throws Exception {
        try (Maker m = new Maker()) {
            m.see(2447552); pub(m, O1); m.see(2447555); pub(m, O2); m.see(2447565); Order o3 = pub(m, O3);
            m.see(2447566, L4, L2, L3, L1);
            assertEquals(Arrays.asList(1, 1, 1, 1), Arrays.asList(m.answered(L1), m.answered(L2), m.answered(L3), m.answered(L4)));
            Order o1 = OrderHistory.replaced().get(1).order;
            assertFalse("lock 2 took O1 level 2 (0.0029106) — tightest — leaving it full", OrderHistory.roomFor(o1, true, 0.0029106, 5000, "0x" + "ff".repeat(32), BigDecimal.ONE));
            assertFalse("lock 1 took O1 level 1 (0.0029403)", OrderHistory.roomFor(o1, true, 0.0029403, 5000, "0x" + "ff".repeat(32), BigDecimal.ONE));
            assertTrue("O1 level 4 untouched (fills are kept per level price: lock 3 filled 0.0028809 on the current O3)",
                    OrderHistory.roomFor(o1, true, 0.0028512, 5000, "0x" + "ff".repeat(32), new BigDecimal("5000")));
            assertNotNull(o3);
        }
    }

    @Test public void cleanPricesLetLockTwoFitTheRepricedOrderItself() throws Exception {
        try (Maker m = new Maker()) {
            Order o2 = ladder(O2, new double[0]).cleanPrices();
            assertEquals("0.0029105999999999997 publishes as 0.0029106", 0.0029106, o2.pairs.get("USDT").bids.get(0).price, 0);
            m.engine.setMyOrder(o2);
            assertTrue("lock 2 then fits the CURRENT order, no history needed", m.engine.acceptTakerSellMinima(L2, USDT));
        }
    }

    @Test public void aLockCreatedAfterTheGraceIsNotAnsweredAndSaysWhyOnce() throws Exception {
        try (Maker m = new Maker()) {
            m.see(1000); pub(m, O1); m.see(1100); pub(m, O2);                      // O1 replaced at 1100
            JSONObject late = lock("b1", 1113, "14.7015");                        // created 1113 > 1100 + 12
            m.see(1113, late); m.see(1114, late);
            assertEquals(0, m.answered(late));
            List<String> d = m.declines(late);
            assertEquals("ONE decline event, however often it is seen", 1, d.size());
            assertTrue(d.get(0), d.get(0).startsWith("Not answered: this lock pays 14.7015 USDT for 5000 MINIMA (0.0029403 each), above this maker's bids, current (top "
                    + BigDecimal.valueOf(0.0029105999999999997).toPlainString() + ") or replaced at most 12 blocks before this lock was created. Their lock refunds to them at block 1257 (about "));
            assertEquals("the host is notified once, with the full hashlock", Collections.singletonList("Lock not answered: " + d.get(0) + " Hashlock: " + MinimaHtlc.stateAt(late, 5)), m.lockNotes());
            // the created-block rule itself, judged while the entry is still held
            JSONObject in = lock("b3", 1112, "14.7015"), out = lock("b2", 1113, "14.7015");
            m.see(1112, out, in);
            assertEquals("created at replacedAtBlock + 13: not honoured; + 12: honoured", Arrays.asList(0, 1), Arrays.asList(m.answered(out), m.answered(in)));
        }
    }

    @Test public void noTipKnownAtReplaceTimeIsNeverRemembered() throws Exception {
        try (Maker m = new Maker()) {
            pub(m, O1); pub(m, O2);
            assertTrue(OrderHistory.replaced().isEmpty());
            m.see(900000); assertTrue("a later tip does not create an entry", OrderHistory.replaced().isEmpty());
            JSONObject pend = lock("b4", 900010, "14.7015"); m.see(900011, pend);
            assertEquals("an O1-priced lock is NOT answered (R3)", 0, m.answered(pend));
        }
    }

    /** Each stop, then live again at once with no poll between: that stop's OWN clear is what is proven. */
    private void stopCase(String name, java.util.function.Consumer<Maker> stop) throws Exception {
        OrderHistory.resetForTest(); TradingContext.setActive(TradingContext.MINIMA, null); SwapEngine.setHostGate(null);
        try (Maker m = new Maker()) {
            m.see(3000); pub(m, O1); m.see(3002); pub(m, O2);
            stop.accept(m);
            if (m.engine.lastMinimaBlock() >= 0) pub(m, O2);
            JSONObject c = lock("c" + Math.abs(name.hashCode() % 9), 3004, "14.7015");
            m.see(3005, c);
            assertEquals("stop clears history: " + name, Arrays.asList(0, 0), Arrays.asList(m.answered(c), OrderHistory.replaced().size()));
        }
    }
    @Test public void everyStopClearsTheHistory() throws Exception {
        Order tomb = ladder(O1, new double[0]); tomb.pairs.get("USDT").enable = false;
        stopCase("withdraw (tombstone published)", m -> pub(m, tomb));
        stopCase("a withdraw whose send FAILED (cleared before anything is sent)", m -> OrderHistory.publishing(tomb));
        stopCase("identity halt / handover / host gate, even once it lifts", m -> { SwapEngine.setHostGate(() -> true); m.see(3003); SwapEngine.setHostGate(null); });
        stopCase("market switch (and back)", m -> { TradingContext.setActive(TradingContext.MXUSDT, null); OrderHistory.replaced(); TradingContext.setActive(TradingContext.MINIMA, null); });
        stopCase("current order not live for one poll (disabled / armSafe empty)", m -> { m.engine.setMyOrder(new Order()); m.see(3003); });
        // control: with no stop the same lock IS answered
        OrderHistory.resetForTest();
        try (Maker m = new Maker()) {
            m.see(3000); pub(m, O1); m.see(3002); pub(m, O2); m.see(3003);
            JSONObject ctl = lock("c0", 3004, "14.7015"); m.see(3005, ctl);
            assertEquals("control: with no stop the O1-priced lock is answered", 1, m.answered(ctl));
        }
    }

    @Test public void aPublishWhileThePriceIsGatedNeverBecomesHistory() throws Exception {
        // B2 (reviewer R1): a confirmed move over JUMP_FRACTION leaves the applied mid outdated; the order replaced then
        // must not come back as history at its pre-move price once the maker re-prices
        Map<String, Object> v = new HashMap<>();
        v.put(PriceOracle.P_ENABLE, Boolean.TRUE); v.put(PriceOracle.P_LAST_OK, System.currentTimeMillis());
        v.put(PriceOracle.P_LAST_PRICE, "0.00282"); v.put(PriceOracle.P_LAST_MID, "0.003");   // 6 % below the published mid
        SharedPreferences p = mock(SharedPreferences.class); SharedPreferences.Editor ed = mock(SharedPreferences.Editor.class);
        when(p.edit()).thenReturn(ed); when(ed.remove(anyString())).thenReturn(ed); when(ed.putLong(anyString(), anyLong())).thenReturn(ed); when(ed.putString(anyString(), anyString())).thenReturn(ed);
        when(p.getBoolean(anyString(), anyBoolean())).thenAnswer(i -> v.get(i.<String>getArgument(0)) instanceof Boolean ? v.get(i.<String>getArgument(0)) : i.getArgument(1));
        when(p.getString(anyString(), nullable(String.class))).thenAnswer(i -> v.get(i.<String>getArgument(0)) instanceof String ? v.get(i.<String>getArgument(0)) : i.getArgument(1));
        when(p.getLong(anyString(), anyLong())).thenAnswer(i -> v.get(i.<String>getArgument(0)) instanceof Long ? v.get(i.<String>getArgument(0)) : i.getArgument(1));
        try (Maker m = new Maker()) {
            m.see(5000); pub(m, O1);
            PriceOracle.resetForSwitch(p); PriceOracle.init(p);
            assertTrue("the applied mid is outdated", PriceOracle.pegOutdated());
            JSONObject j1 = lock("71", 5003, "14.7015");
            m.see(5004, j1);
            assertEquals("nothing is answered while gated", 0, m.answered(j1));
            assertTrue("the reason is recorded", m.declines(j1).get(0).contains("price is outdated or a price jump is pending"));
            pub(m, O2);                                       // the maker re-prices while gated
            v.put(PriceOracle.P_LAST_MID, "0.00282");         // ... and its publish confirmed (commitPeg)
            assertFalse(PriceOracle.pegOutdated());
            assertTrue("the outdated order does NOT enter the history", OrderHistory.replaced().isEmpty());
            JSONObject j2 = lock("72", 5010, "14.553");
            m.see(5011, j1, j2); m.see(5054, j1, j2);
            assertEquals("locks on the pre-move price are not answered after the re-price, nor 50 blocks later", Arrays.asList(0, 0), Arrays.asList(m.answered(j1), m.answered(j2)));
        }
    }

    @Test public void item9ASellLockInsideTheGraceIsAnsweredHoweverLateTheMakerIs() throws Exception {
        int n = 0;
        for (int[] c : new int[][]{{8014, 8052, 1}, {8015, 8052, 0}, {8010, 8074, 1}, {8010, 8075, 0}}) {
            OrderHistory.resetForTest();
            try (Maker m = new Maker()) {
                m.see(8000); pub(m, O1); m.see(8002); pub(m, O2);   // O1 replaced at 8002
                JSONObject k = lock(String.format("8%x", ++n), c[0], "14.7015");
                m.see(c[1], k);
                assertEquals("created " + c[0] + ", judged at " + c[1], c[2], m.answered(k));
            }
        }
        OrderHistory.resetForTest();
        try (Maker m = new Maker()) {
            m.see(8000); pub(m, O1); m.see(8002); pub(m, O2);
            JSONObject k5 = lock("85", 8010, "14.7015"); k5.getJSONObject("state").put("3", String.valueOf(8010 + 80));
            m.see(8020, k5);
            assertEquals("the timelock gate still decides 'too late' (70 blocks left < 72)", Arrays.asList(0, Collections.singletonList("close")), Arrays.asList(m.answered(k5), m.kinds(k5)));
        }
    }

    @Test public void aReplacedLevelIsFilledAtMostOnceInTotal() throws Exception {
        try (Maker m = new Maker()) {
            m.see(5000); pub(m, 0.003);
            JSONObject cur1 = lock("e1", 5001, "9", "3000"); m.see(5002, cur1);                  // filled while CURRENT
            pub(m, 0.0029); m.see(5003);                                                          // replaced at 5002
            JSONObject e2 = lock("e2", 5004, "4.8", "1600"), e3 = lock("e3", 5004, "1.2", "400"), e4 = lock("e4", 5004, "1.2", "400");
            m.see(5005, e2, e3); m.see(5006, e2, e3, e4); m.see(5007, e2, e3, e4);
            assertEquals("3000 filled while current + 1600 + 400 replaced = 5000; one more 400 is not answered; re-judged locks count once",
                    Arrays.asList(1, 1, 1, 0), Arrays.asList(m.answered(cur1), m.answered(e2), m.answered(e3), m.answered(e4)));
        }
        OrderHistory.resetForTest();
        try (Maker m = new Maker()) {   // a keep-alive that changed nothing: the same ladder is never counted twice
            m.see(5100); pub(m, 0.003); m.see(5101, lock("f1", 5100, "15", "5000")); pub(m, 0.003);
            assertTrue("keep-alive with the same ladder: nothing added to the history", OrderHistory.replaced().isEmpty());
            pub(m, 0.0029); m.see(5103); JSONObject f2 = lock("f2", 5104, "15", "5000"); m.see(5105, f2);
            assertEquals("a level filled before an unchanged keep-alive is still full once replaced", 0, m.answered(f2));
        }
        OrderHistory.resetForTest();
        try (Maker m = new Maker()) {
            m.see(5200); for (int q = 30; q <= 43; q++) pub(m, q / 10000.0);
            List<Double> tops = new ArrayList<>(); for (OrderHistory.Entry e : OrderHistory.replaced()) tops.add(e.order.pairs.get("USDT").bids.get(0).price);
            assertEquals("the last 12 replaced orders, newest first",
                    Arrays.asList(0.0042, 0.0041, 0.004, 0.0039, 0.0038, 0.0037, 0.0036, 0.0035, 0.0034, 0.0033, 0.0032, 0.0031), tops);
        }
    }

    @Test public void otcAndOtherKeysNeverUseTheHistory() throws Exception {
        try (Maker m = new Maker()) {
            m.see(5300); pub(m, O1); m.see(5302); pub(m, O2);
            JSONObject otc = lock("01", 5303, "14.7015"); otc.getJSONObject("state").put("7", "TRUE");
            m.see(5304, otc);
            assertEquals("OTC lock at a replaced price: not answered, and quiet", Arrays.asList(0, 0), Arrays.asList(m.answered(otc), m.declines(otc).size()));
        }
    }

    @Test public void tooCloseIsSaidOnceAndNeverForAnAnsweredLockOrOnTheFirstPass() throws Exception {
        try (Maker m = new Maker()) {
            m.see(5999); pub(m, O1);
            JSONObject close = lock("11", 6000, "14.256"); close.getJSONObject("state").put("3", "6060");
            m.see(6001, close); m.see(6002, close);
            assertEquals(0, m.answered(close));
            assertEquals(1, m.declines(close).size());
            assertTrue(m.declines(close).get(0), m.declines(close).get(0).startsWith("Not answered: this lock refunds at block 6060, 59 blocks after the tip 6001 — under the 72 blocks this maker needs to answer it safely. Their lock refunds to them at block 6060 (about "));
            JSONObject done = lock("12", 6000, "14.256"); m.see(6001, done); done.getJSONObject("state").put("3", "6060"); m.see(6030, done);
            assertEquals("too close AFTER it was answered: no decline", Arrays.asList(1, 0), Arrays.asList(m.answered(done), m.declines(done).size()));
        }
        SwapEngine.resetDeclineNotifyForTest();
        try (Maker m = new Maker()) {   // first pass: a lock already past answering is recorded, not notified
            pub(m, O1);
            JSONObject stale = lock("e1", 9500, "14.256"); stale.getJSONObject("state").put("3", String.valueOf(9560));
            m.see(9510, stale);
            assertEquals(Arrays.asList(1, 0), Arrays.asList(m.declines(stale).size(), m.lockNotes().size()));
            JSONObject later = lock("e2", 9511, "14.256"); later.getJSONObject("state").put("3", String.valueOf(9582)); m.see(9512, later);
            assertEquals("a later too-close lock is notified", 1, m.lockNotes().size());
        }
        try (Maker m = new Maker()) {   // no live order
            JSONObject none = lock("13", 6100, "14.256"); m.see(6101, none);
            assertTrue(m.declines(none).get(0).startsWith("Not answered: this maker has no live order."));
        }
    }

    @Test public void dustLocksCannotFloodRecordsOrNotifications() throws Exception {
        try (Maker m = new Maker()) {
            m.see(9000); pub(m, O1);
            JSONObject[] dust = new JSONObject[15];
            for (int d = 0; d < 15; d++) dust[d] = lock("d" + Integer.toHexString(d), 9000, "14.9");
            m.see(9001, dust);
            int recorded = 0; for (JSONObject d : dust) recorded += m.declines(d).size();
            assertEquals("one poll records at most 10 declines and notifies once", Arrays.asList(10, 1), Arrays.asList(recorded, m.lockNotes().size()));
            m.see(9002, dust);
            recorded = 0; for (JSONObject d : dust) recorded += m.declines(d).size();
            assertEquals("the rest on the next poll, no second notification inside the minute", Arrays.asList(15, 1), Arrays.asList(recorded, m.lockNotes().size()));
        }
    }

    @Test public void buyLocksAreJudgedAtTheTipAndOnlyWhenAnnounced() throws Exception {
        boolean was = SwapEngine.ETH_FIRST_PAUSED; SwapEngine.ETH_FIRST_PAUSED = false;
        try (Maker m = new Maker()) {
            m.see(7000); pub(m, ladder(new double[0], new double[]{0.0031, 0.0032}));
            m.see(7002); pub(m, ladder(new double[0], new double[]{0.0032, 0.0033}));   // asks re-priced up, replaced at 7002
            EthHtlc.Contract in = buy("31"), late = buy("32"), quiet = buy("33");
            m.engine.addIncomingHashlock(in.hashlock); m.engine.addIncomingHashlock(late.hashlock);
            assertFalse("never announced by a handshake: not answered (judged first, while the replaced ask is still free)", m.engine.buyAnswerable(quiet, 7005));
            assertTrue("announced, judged at replaced + 12: answered", m.engine.buyAnswerable(in, 7014));
            assertFalse("announced, judged at replaced + 13: not answered (the entry is still held)", m.engine.buyAnswerable(late, 7015));
            assertEquals(1, OrderHistory.replaced().size());
            EthHtlc.Contract again = buy("34"); m.engine.addIncomingHashlock(again.hashlock);
            assertFalse("the replaced ask (5000) is filled once", m.engine.buyAnswerable(again, 7005));
        } finally { SwapEngine.ETH_FIRST_PAUSED = was; }
    }
    static EthHtlc.Contract buy(String id) {
        EthHtlc.Contract c = new EthHtlc.Contract(); c.hashlock = "0x" + id.repeat(32); c.tokenContract = USDT;
        c.requestAmount = new BigInteger("5000").multiply(BigInteger.TEN.pow(18)); c.amount = new BigInteger("15500000"); c.receiver = PEER;
        return c;
    }
}
