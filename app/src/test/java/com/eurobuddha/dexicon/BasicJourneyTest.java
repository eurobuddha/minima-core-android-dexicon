package com.eurobuddha.dexicon;

import static org.junit.Assert.*;

import com.eurobuddha.atomix.swap.OtcDb;
import com.eurobuddha.atomix.swap.OtcOffer;
import com.eurobuddha.atomix.swap.SwapDb;

import com.eurobuddha.pandapools.Pool;
import com.eurobuddha.pandapools.PoolRouter;
import com.eurobuddha.pandapools.OwnerKeyRecovery;

import org.json.JSONObject;
import org.junit.Test;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TimeZone;
import java.util.regex.Pattern;

/** BASIC's progress words: every state lands on the right step, and no output ever carries an id or a block number. */
public class BasicJourneyTest {
    static final TimeZone UTC = TimeZone.getTimeZone("UTC");
    static final String HASH = "0x" + "fb".repeat(32), LOCK_TX = "0x" + "a1".repeat(32), MAKER = "0x" + "77".repeat(64);
    static final long T = 1793013743L;              // my ETH lock's timelock (unix s): respond-by T-3600 (10:22), refund at T (11:22)
    static final long BLOCK = 2_412_345L;
    static final Pattern ID = Pattern.compile("0x[0-9a-fA-F]{6,}|\\bMx[0-9A-Z]{20,}|" + BLOCK + "|" + (BLOCK + 3));

    static SwapDb.Swap usdtIn(String status) {
        SwapDb.Swap s = new SwapDb.Swap();
        s.hash = HASH; s.role = "INITIATOR"; s.direction = "ERC20_TO_MINIMA"; s.status = status;
        s.sellAmount = "20.81"; s.sellToken = "USDT"; s.buyAmount = "20.8"; s.buyToken = "mxUSDT";
        s.myTimelock = T; s.myLegIsMinima = false; s.created = 1_793_000_000_000L;
        return s;
    }
    static SwapDb.Swap mxusdOut(String status) {
        SwapDb.Swap s = usdtIn(status);
        s.direction = "MINIMA_TO_ERC20"; s.sellToken = "mxUSDT"; s.sellAmount = "50"; s.buyToken = "USDT"; s.buyAmount = "49.9";
        s.myLegIsMinima = true; s.myTimelock = BLOCK + 300;
        return s;
    }
    static List<SwapDb.Event> evs(String... kv) {
        List<SwapDb.Event> out = new ArrayList<>();
        for (int i = 0; i < kv.length; i += 2) { SwapDb.Event e = new SwapDb.Event(); e.event = kv[i]; e.note = kv[i + 1]; out.add(0, e); }
        return out;
    }
    static void clean(BasicJourney.Journey j) {
        for (String t : j.texts()) assertFalse("an id or block number reached Basic: " + t, ID.matcher(t).find());
        assertFalse(j.texts().toString(), j.texts().toString().contains("mxUSDT") || j.texts().toString().contains("MxUSDT"));
    }

    // ---- ① AtomiX ----

    @Test public void waitingForTheProviderSaysUntilWhenAndTheSafetyNet() {
        BasicJourney.Journey j = BasicJourney.atomix(usdtIn(SwapDb.ST_STARTED), evs(SwapDb.EV_STARTED, LOCK_TX, SwapDb.EV_TAKE_SENT, MAKER), T - 7000, 0, UTC);
        assertEquals("Swapping USDT to MxUSD", j.title);
        assertEquals(1, j.at);
        assertTrue(j.running());
        assertEquals("Your 20.81 USDT is locked", j.steps.get(0));
        assertEquals("Waiting for the provider to lock your 20.8 MxUSD", j.steps.get(1));
        assertEquals("Usually 2–5 minutes. They have until 10:22.", j.expect);
        assertEquals("If the provider doesn't lock by 10:22, your 20.81 USDT comes back by itself from 11:22, app open or not.", j.safety);
        clean(j);
    }

    @Test public void pastRespondByIsCalmAndSaysWhenItReturns() {
        BasicJourney.Journey j = BasicJourney.atomix(usdtIn(SwapDb.ST_STARTED), evs(SwapDb.EV_STARTED, LOCK_TX), T - 600, 0, UTC);
        assertEquals("The provider didn't lock in time.", j.now);
        assertEquals("Your 20.81 USDT comes back by itself from 11:22", j.expect);
        clean(j);
        BasicJourney.Journey k = BasicJourney.atomix(usdtIn(SwapDb.ST_STARTED), evs(SwapDb.EV_STARTED, LOCK_TX), T + 5, 0, UTC);
        assertTrue(k.now, k.now.contains("is on its way back"));
        clean(k);
    }

    @Test public void lockedAndClaimingAreCollecting() {
        for (String st : new String[]{SwapDb.ST_LOCKED, SwapDb.ST_CLAIMING}) {
            BasicJourney.Journey j = BasicJourney.atomix(usdtIn(st), evs(SwapDb.EV_STARTED, LOCK_TX), T - 7000, 0, UTC);
            assertEquals(2, j.at);
            assertEquals("About 2 minutes", j.expect);
            clean(j);
        }
    }

    @Test public void endings() {
        BasicJourney.Journey done = BasicJourney.atomix(usdtIn(SwapDb.ST_COMPLETE), evs(SwapDb.EV_STARTED, LOCK_TX), T - 7000, 0, UTC);
        assertEquals(BasicJourney.End.DONE, done.end);
        assertEquals(4, done.at);
        assertEquals("20.8 MxUSD arrived", done.endTitle);
        assertEquals("20.81 USDT → 20.8 MxUSD", done.line);
        clean(done);
        BasicJourney.Journey back = BasicJourney.atomix(usdtIn(SwapDb.ST_REFUNDED), evs(SwapDb.EV_STARTED, LOCK_TX), T + 100, 0, UTC);
        assertEquals(BasicJourney.End.CALM, back.end);
        assertEquals("Nothing was lost", back.endTitle);
        clean(back);
        BasicJourney.Journey err = BasicJourney.atomix(usdtIn(SwapDb.ST_ERROR), evs(SwapDb.EV_STARTED, LOCK_TX), T - 7000, 0, UTC);
        assertEquals(BasicJourney.End.NEEDS_YOU, err.end);
        assertTrue(err.endBody, err.endBody.contains("Advanced"));
        clean(err);
        BasicJourney.Journey never = BasicJourney.atomix(usdtIn(SwapDb.ST_ERROR), evs(SwapDb.EV_NEVER_LOCKED, "the node refused the lock, nothing was posted: no coins"), T - 7000, 0, UTC);
        assertEquals(BasicJourney.End.CALM, never.end);
        assertEquals("Didn't go through", never.endTitle);
        assertTrue(never.endBody, never.endBody.contains("Nothing of your 20.81 USDT was sent"));
        clean(never);
    }

    @Test public void mxUsdToUsdtCountsInMinimaBlocksAndNamesMxUsd() {
        long now = 1_793_000_000L;
        BasicJourney.Journey j = BasicJourney.atomix(mxusdOut(SwapDb.ST_STARTED), evs(SwapDb.EV_STARTED, LOCK_TX), now, (int) BLOCK, UTC);
        assertEquals("Swapping MxUSD to USDT", j.title);
        assertEquals("Your 50 MxUSD is locked", j.steps.get(0));
        assertEquals("Done: USDT in your Ethereum wallet", j.steps.get(3));
        assertTrue(j.expect, j.expect.contains("They have until"));
        clean(j);
        BasicJourney.Journey unknown = BasicJourney.atomix(mxusdOut(SwapDb.ST_STARTED), evs(SwapDb.EV_STARTED, LOCK_TX), now, 0, UTC);
        assertEquals("Usually 2–5 minutes", unknown.expect);   // block not read yet: no invented time
        clean(unknown);
    }

    @Test public void anUnnamedTokenKeepsItsWholeId() {   // never dropped, never shortened: a look-alike can't pass for MxUSD
        String id = "0x" + "ab".repeat(32);
        SwapDb.Swap s = usdtIn(SwapDb.ST_STARTED); s.buyToken = id;
        BasicJourney.Journey j = BasicJourney.atomix(s, evs(SwapDb.EV_STARTED, LOCK_TX), T - 7000, 0, UTC);
        assertTrue(j.steps.get(1), j.steps.get(1).contains("20.8 " + id));
        assertFalse(j.texts().toString(), j.texts().toString().contains(HASH) || j.texts().toString().contains(LOCK_TX));
    }

    // ---- ③ Exchange ----

    static JSONObject row(String stage, long block) throws Exception {
        JSONObject a = new JSONObject().put("id", "act_1").put("route", "FAST").put("side", "buy").put("amount", "500").put("mxusd", "20.5")
                .put("price", "0.041").put("ts", 1_793_000_000_000L).put("stage", stage).put("txpowid", "0x" + "cd".repeat(32));
        if (block > 0) a.put("block", block);
        return a;
    }

    @Test public void exchangeStages() throws Exception {
        long now = 1_793_000_010_000L;
        BasicJourney.Journey b = BasicJourney.exchange(row(ActivityLog.BUILDING, 0), BLOCK, now);
        assertEquals(0, b.at); assertTrue(b.running()); clean(b);
        BasicJourney.Journey s = BasicJourney.exchange(row(ActivityLog.SENT, 0), BLOCK, now);
        assertEquals(1, s.at); assertEquals("Waiting for the other side to sign.", s.now); clean(s);
        BasicJourney.Journey f = BasicJourney.exchange(row(ActivityLog.FAILED, 0).put("reason", "build failed: no coins"), BLOCK, now);
        assertEquals(BasicJourney.End.CALM, f.end); assertEquals("Didn't go through", f.endTitle); clean(f);
        BasicJourney.Journey r = BasicJourney.exchange(row(ActivityLog.REFUSED, 0), BLOCK, now);
        assertEquals("Didn't go through", r.endTitle);
        // a relay that said "failed" may still have passed the signed take on: never "nothing was traded"
        BasicJourney.Journey u = BasicJourney.exchange(row(ActivityLog.FAILED, 0).put("reason", "no relay accepted the take: timeout"), BLOCK, now);
        assertEquals(BasicJourney.End.NEEDS_YOU, u.end); assertEquals("Outcome not confirmed", u.endTitle); clean(u);
        assertEquals(BasicJourney.End.NEEDS_YOU, BasicJourney.exchange(row(ActivityLog.DROPPED, 0), BLOCK, now).end);
        BasicJourney.Journey l = BasicJourney.exchange(row(ActivityLog.LOST, 0), BLOCK, now);
        assertEquals(BasicJourney.End.NEEDS_YOU, l.end); clean(l);
        BasicJourney.Journey c = BasicJourney.exchange(row(ActivityLog.POSTED, BLOCK), BLOCK + 3, now);
        assertEquals(BasicJourney.End.DONE, c.end); assertEquals("Bought 500 MINIMA", c.endTitle); assertEquals("Paid 20.5 MxUSD.", c.endBody); clean(c);
        assertEquals("Buying 500 MINIMA", c.title);
    }

    @Test public void restingOrderShowsHowMuchFilled() {
        BasicJourney.Journey o = BasicJourney.order("buy", "0.04", "500", "400", 1L);
        assertEquals("Buy order · 500 MINIMA at 0.04", o.title);
        assertEquals("20% filled", o.line);
        assertEquals("Waiting for a match", BasicJourney.order("sell", "0.05", "10", "10", 1L).line);
        clean(o);
    }

    // ---- ② Pools ----

    @Test public void poolSwaps() {
        String sum = "−49.85 MxUSD  ·  +1195.2 MINIMA";
        BasicJourney.Journey p = BasicJourney.pool(sum, false, false, 5L);
        assertEquals("Buying 1195.2 MINIMA", p.title);
        assertEquals("49.85 MxUSD → 1195.2 MINIMA", p.line);
        assertEquals(1, p.at); assertTrue(p.running()); clean(p);
        BasicJourney.Journey d = BasicJourney.pool(sum, false, true, 5L);
        assertEquals("Bought 1195.2 MINIMA", d.endTitle); clean(d);
        BasicJourney.Journey f = BasicJourney.pool(sum, true, false, 5L);
        assertEquals(BasicJourney.End.CALM, f.end);
        assertTrue(f.endBody, f.endBody.contains("your MxUSD is still here"));
        clean(f);
        BasicJourney.Journey sell = BasicJourney.pool("−100 MINIMA  ·  +4.1 MxUSD", false, true, 5L);
        assertEquals("Sold 100 MINIMA", sell.endTitle); clean(sell);
        BasicJourney.Journey unsure = BasicJourney.pool(sum, false, true, false, 5L);
        assertEquals(BasicJourney.End.NEEDS_YOU, unsure.end); assertEquals("Outcome not confirmed", unsure.endTitle); clean(unsure);
        String id = "0x" + "ab".repeat(32);
        assertEquals("5 MINIMA → 9 " + id, BasicJourney.pool("−5 MINIMA  ·  +9 " + id, false, false, 5L).line);   // whole id, never dropped
    }

    // ---- ① private deals ----

    static OtcDb.Deal deal(String status, String turn) {
        OtcDb.Deal d = new OtcDb.Deal();
        d.ref = "ref-" + "9".repeat(20); d.role = OtcDb.ROLE_INSTIGATOR; d.side = OtcOffer.LP_SELLS_MINIMA; d.amount = "1000"; d.price = "0.04";
        d.status = status; d.whoseTurn = turn; d.peerCommsId = MAKER; d.created = 1L;
        return d;
    }

    @Test public void privateDeals() {
        BasicJourney.Journey mine = BasicJourney.otc(deal(OtcDb.ST_COUNTERED, OtcDb.TURN_ME), "MINIMA");
        assertEquals("Buy 1000 MINIMA at 0.04 USDT", mine.title);
        assertTrue(mine.yourMove); clean(mine);
        BasicJourney.Journey theirs = BasicJourney.otc(deal(OtcDb.ST_PROPOSED, OtcDb.TURN_PEER), "MINIMA");
        assertFalse(theirs.yourMove); assertEquals("Waiting for the provider's answer.", theirs.now); clean(theirs);
        assertEquals(1, BasicJourney.otc(deal(OtcDb.ST_EXECUTING, OtcDb.TURN_PEER), "MINIMA").at);
        assertEquals(BasicJourney.End.DONE, BasicJourney.otc(deal(OtcDb.ST_COMPLETE, OtcDb.TURN_PEER), "MINIMA").end);
        assertEquals("Declined", BasicJourney.otc(deal(OtcDb.ST_REJECTED, OtcDb.TURN_PEER), "MINIMA").endTitle);
        OtcDb.Deal lpSide = deal(OtcDb.ST_PROPOSED, OtcDb.TURN_ME); lpSide.side = OtcOffer.LP_BUYS_MINIMA;
        assertEquals("Sell 1000 MINIMA at 0.04 USDT", BasicJourney.otc(lpSide, "MINIMA").title);
    }

    @Test public void poolQuoteDisplaysRoutedMxusdPerMinimaForBothSides() {
        assertEquals("0.003129", BasicPools.poolPrice(new BigDecimal("0.00312987")));
        assertEquals("1.999", BasicPools.poolPrice(new BigDecimal("1.99999")));
        Pool pool = new Pool();
        pool.reserveM = new BigDecimal("1000000");
        pool.reserveT = new BigDecimal("4000");
        pool.tokDecimals = 8;
        pool.kmin = "1";
        pool.address = "0x01";
        for (boolean sell : new boolean[]{false, true}) {
            PoolRouter.Route quote = PoolRouter.route(
                    Collections.singletonList(pool), sell, new BigDecimal(sell ? "1000" : "4"));
            assertTrue(quote.ok);
            BigDecimal mxusd = sell ? quote.totalOut : quote.totalIn;
            BigDecimal minima = sell ? quote.totalIn : quote.totalOut;
            String expected = mxusd.divide(minima, new MathContext(4, RoundingMode.DOWN)).stripTrailingZeros().toPlainString();
            assertNotEquals("0.004", expected);
            assertEquals("Quoted pool price · 1 MINIMA ≈ " + expected + " MxUSD", BasicPools.quotedPrice(quote));
        }
    }

    /** A moved pool may be re-priced; deterministic and potentially submitted failures never are. */
    @Test public void onlyProvenUnsentPoolFailuresAreRepriced() {
        assertTrue(BasicPools.repriceable("An input is spent, pending in another transaction, or unreadable. Refresh and verify reserves before retrying. Nothing was signed."));
        assertTrue(BasicPools.repriceable("An input coin was already spent or its proof is invalid. Refresh and retry; nothing was posted."));
        assertFalse(BasicPools.repriceable("The pool covenant rejects this transaction. Nothing was posted."));
        assertFalse(BasicPools.repriceable("Node rejected txnpost: invalid"));   // may be a post left pending on the node: never resend
        assertFalse(BasicPools.repriceable(com.eurobuddha.pandapools.NodeApi.ERR_WRITE_UNCERTAIN));
        assertFalse(BasicPools.repriceable("could not get a payout address"));
        assertFalse(BasicPools.repriceable(null));
    }

    @Test public void deterministicPoolFailuresNeverRetry() throws Exception {
        for (String message : new String[]{
                "This transaction needs 21 inputs; the mobile limit is 20. Consolidate coins or use fewer pools. Nothing was posted.",
                "The pool covenant rejects this transaction. Nothing was posted.",
                "The transaction amounts do not balance. Nothing was posted.",
                "Malformed signing command. Nothing was posted.",
                "Malformed transaction input. Nothing was posted.",
                "Invalid transaction input. Nothing was posted.",
                "Invalid transaction input. Nothing was signed.",
                "The node could not check the transaction. Nothing was posted.",
                "The node did not validate the complete transaction and signatures. Nothing was posted.",
                "Minima rejected the transaction at txnpost: TxPoW size too large. These are serialized TxPoW bytes / the chain maximum. Nothing was broadcast. Use Wallet → Consolidate to combine fewer coins, wait for confirmation, then retry. A coin-count limit does not guarantee that proofs and signatures fit.",
                "An input is already in another queued transaction, or appears twice. Wait for Activity to update and retry.",
                "Input is already submitted or reservation could not be saved. Nothing was posted.",
                com.eurobuddha.pandapools.NodeApi.ERR_WRITE_UNCERTAIN,
                "Node rejected txnpost.",
                "Node rejected txnpost: invalid",
                "Node rejected txnpost: An input coin was already spent or its proof is invalid. Refresh and retry; nothing was posted."
        }) assertFalse(message, BasicPools.repriceable(message));
        java.lang.reflect.Constructor<OwnerKeyRecovery.Blocked> constructor = OwnerKeyRecovery.Blocked.class
                .getDeclaredConstructor(String.class, OwnerKeyRecovery.Reason.class, Integer.class, int.class, String.class);
        constructor.setAccessible(true);
        for (OwnerKeyRecovery.Reason reason : OwnerKeyRecovery.Reason.values())
            assertFalse(reason.name(), BasicPools.repriceable("Nothing was posted.\n\n"
                    + constructor.newInstance("0x" + "ab".repeat(32), reason, 0, 10, null).message()));
    }

    static Pool retryPool(String address, String m, String t) {
        Pool p = new Pool();
        p.address = address; p.coinidM = m; p.coinidT = t;
        p.reserveM = new BigDecimal("1000000"); p.reserveT = new BigDecimal("4000"); p.kmin = "1";
        return p;
    }

    @Test public void retryNeedsDifferentPoolCoinsRatherThanDifferentQuotes() {
        Pool p = retryPool("0x01", "0x" + "ab".repeat(32), "0x" + "cd".repeat(32));
        PoolRouter.Route first = PoolRouter.route(Collections.singletonList(p), false, new BigDecimal("4"));
        List<String> failed = BasicPools.poolCoinIds(first);
        assertEquals(2, failed.size());
        p.reserveM = new BigDecimal("2000000");
        PoolRouter.Route repriced = PoolRouter.route(Collections.singletonList(p), false, new BigDecimal("4"));
        assertNotEquals(first.totalOut, repriced.totalOut);
        assertFalse(BasicPools.poolCoinsChanged(failed, repriced));
        p.coinidM = p.coinidM.toUpperCase(java.util.Locale.ROOT);
        assertFalse(BasicPools.poolCoinsChanged(failed, repriced));
        p.coinidM = "0x" + "ef".repeat(32);
        assertTrue("snapshot survives mutation of the original pool", BasicPools.poolCoinsChanged(failed, repriced));
        List<String> second = BasicPools.poolCoinIds(repriced);
        p.coinidT = "0x" + "12".repeat(32);
        assertTrue(BasicPools.poolCoinsChanged(second, repriced));
    }

    @Test public void retryIgnoresLegOrderAndRequiresCompleteCoinIds() {
        Pool a = retryPool("0x01", "0x" + "01".repeat(32), "0x" + "02".repeat(32));
        Pool b = retryPool("0x02", "0x" + "03".repeat(32), "0x" + "04".repeat(32));
        List<Pool> pools = new ArrayList<>(); pools.add(a); pools.add(b);
        PoolRouter.Route route = PoolRouter.route(pools, false, new BigDecimal("4"));
        assertEquals(2, route.allocs.size());
        List<String> failed = BasicPools.poolCoinIds(route);
        Collections.reverse(route.allocs);
        assertFalse(BasicPools.poolCoinsChanged(failed, route));
        assertFalse(BasicPools.poolCoinsChanged(failed, null));
        assertFalse(BasicPools.poolCoinsChanged(Collections.emptyList(), route));
        b.coinidM = null;
        assertFalse(BasicPools.poolCoinsChanged(failed, route));
    }

    /** Owner (2 Dec 2026): a pool swap shows its confirmations in Basic, 1 of 3 … 3 of 3, read from PandaPools' own status line. */
    @Test public void poolSwapShowsConfirmations() {
        assertEquals(-1, BasicJourney.depthOf("Checking on-chain…"));
        assertEquals(1, BasicJourney.depthOf("1 confirmation · on-chain"));
        assertEquals(2, BasicJourney.depthOf("2 confirmations · on-chain"));
        assertTrue(BasicJourney.pool("−90 MINIMA  ·  +0.19 MxUSD", false, false, -1, 5L).now.startsWith("0 of 3 confirmations"));
        assertTrue(BasicJourney.pool("−90 MINIMA  ·  +0.19 MxUSD", false, false, 1, 5L).now.startsWith("1 of 3 confirmations"));
        assertTrue(BasicJourney.pool("−90 MINIMA  ·  +0.19 MxUSD", false, false, 2, 5L).now.startsWith("2 of 3 confirmations"));
        BasicJourney.Journey done = BasicJourney.pool("−90 MINIMA  ·  +0.19 MxUSD", false, false, 3, 5L);
        assertEquals(BasicJourney.End.DONE, done.end);
        assertTrue(done.endBody, done.endBody.contains("3 of 3 confirmations"));
    }

    /** repriceable() matches TxPost's two "pool moved" messages exactly. If a PandaPools re-vendor rewords them,
     *  a moved pool would silently stop being retried: this fails first. */
    @Test public void repriceableMessagesStillMatchVendoredTxPost() throws Exception {
        java.io.File f = new java.io.File("src/main/java/com/eurobuddha/pandapools/TxPost.java");
        if (!f.exists()) f = new java.io.File("app/src/main/java/com/eurobuddha/pandapools/TxPost.java");
        String src = new String(java.nio.file.Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
        String[] moved = {
            "An input is spent, pending in another transaction, or unreadable. Refresh and verify reserves before retrying. Nothing was signed.",
            "An input coin was already spent or its proof is invalid. Refresh and retry; nothing was posted." };
        for (String m : moved) {
            assertTrue("TxPost no longer says: " + m, src.contains("\"" + m + "\""));
            assertTrue(m, BasicPools.repriceable(m));
        }
    }
}
