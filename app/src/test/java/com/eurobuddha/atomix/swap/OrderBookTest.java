// VENDORED VERBATIM from apks/atomix 0.2.75 app/src/test/java/com/eurobuddha/atomix/swap/OrderBookTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

/**
 * STEP: the order book payload. An {@link Order} is signed, broadcast as coin state, and parsed by every
 * peer to decide the price and size of a trade. These tests pin the (de)serialization round-trip and the
 * {@link Order#sanitize} normalizer that keeps a ladder well-formed (best-first, bounded, valid levels,
 * legacy scalars derived) — a malformed ladder either mis-prices a trade or poisons an older client.
 */
public class OrderBookTest {

    @Test public void poolQuotesMatchDesktopIncludingFirstApprovalAndUnusedRecoveryBudget() throws Exception {
        JSONObject raw = new JSONObject().put("version",1).put("revision",0).put("m","10000").put("u","990")
                .put("nativeGenesis","0x"+"aa".repeat(32)).put("chainId","31337")
                .put("token","0x"+"11".repeat(20)).put("vault","0x"+"22".repeat(20));
        PoolReview.Snapshot snapshot = PoolReview.Snapshot.parse(raw);
        PoolReview buy = new PoolReview(snapshot,true,"6.25");
        PoolReview sell = new PoolReview(snapshot,false,"14.375");
        assertEquals("62.42343900686",PoolReview.plain(buy.receive));
        assertEquals("0.100122647829658321",PoolReview.plain(buy.price));
        assertEquals("0.03125",PoolReview.plain(buy.fee));
        assertEquals("1.413977",PoolReview.plain(sell.receive));
        assertEquals("0.098363617391304347",PoolReview.plain(sell.price));
        assertEquals("0.0718745",PoolReview.plain(sell.fee));
        long[][] cases={{1,0,8600000000000000L,2138000000000000L},{1,1,9000000000000000L,2238000000000000L},
                {1,6250000,8200000000000000L,2038000000000000L},{0,0,9575000000000000L,1894000000000000L}};
        for(long[] row:cases) {
            PoolReview.Gas gas = new PoolReview.Gas(row[0]==1,java.math.BigInteger.valueOf(row[1]),
                    row[0]==1?buy.usdtAtoms:sell.usdtAtoms,java.math.BigInteger.valueOf(1000000000));
            assertEquals(row[2],gas.maximum.longValueExact());
            assertEquals(row[3],gas.estimated.longValueExact());
            assertEquals(2150000000000000L,gas.recovery.longValueExact());
        }
        assertTrue(PoolReview.Snapshot.parse(raw.put("m",10000)) == null);
    }

    @Test public void nativeFeeConsentMatchesTheEthersTypedDataVector() throws Exception {
        JSONObject raw=new JSONObject().put("version",1).put("revision",0).put("m","10000").put("u","990")
                .put("nativeGenesis","0xadd9d1f8b35280a4eb896fc33cb44ca81570ca52d394af053662bc9c4d0f100f").put("chainId","31337")
                .put("token","0x"+"11".repeat(20)).put("vault","0x"+"22".repeat(20));
        PoolReview.Snapshot s=PoolReview.Snapshot.parse(raw);
        PoolReview q=new PoolReview(s,true,"6.25");
        PoolReview.Gas g=new PoolReview.Gas(true,java.math.BigInteger.ZERO,q.usdtAtoms,java.math.BigInteger.valueOf(1000000000));
        org.web3j.crypto.Credentials testSigner=org.web3j.crypto.Credentials.create(java.math.BigInteger.ONE.toString(16));
        JSONObject terms=PoolAgreement.terms(s,q,g,true,"0x"+"33".repeat(20),"0x"+"44".repeat(32),
                "0x"+"55".repeat(32),testSigner.getAddress(),"0x"+"66".repeat(32),1700000000L);
        assertEquals("0x893c3bc376fe722ec8fb70da430515db04a56adf63384e801c668627e9cfeb36",terms.getString("digest"));
        JSONObject request=PoolAgreement.sign(terms,testSigner,"6.25",PoolReview.plain(q.receive),1700000001L);
        assertEquals("0x9d18323218ecd2ac40f3ae7d8007f305f3a57d75da27d4094121c87f3bc4cc3434db8e4812192d00792e7e94e603eeb7ae4412c378a35401401038e1248ddf921b",request.getString("signature"));
        String makerSignature="0x59e6974015d8d11fd64165b0a6e41320bafc1c06b66094059b28b1ab688296a407fbd3e95fc09faae63146925a9054d1b3534bab79390f5562b5ff1e751231291b", beneficiary="0x2B5AD5c4795c026514f8317c7a215E218DcCD6cF";
        assertTrue(PoolAgreement.signedByMaker(terms,makerSignature,beneficiary,1700000001L));
        assertFalse(PoolAgreement.signedByMaker(terms,makerSignature,beneficiary,1700000900L));
        JSONObject tampered=new JSONObject(terms.toString());
        tampered.getJSONObject("message").put("maximumWei","8600000000000001");
        assertFalse(PoolAgreement.signedByMaker(tampered,makerSignature,beneficiary,1700000001L));
        assertFalse(PoolAgreement.signedByMaker(terms,request.getString("signature"),testSigner.getAddress(),1700000001L));
    }

    private static final String SYM = Order.PAIR_TOKENS[0];   // "USDT"

    @Test public void poolListingRequiresConfirmedNativeBoardAndMatchingSigner() throws Exception {
        String key = "ab".repeat(32);
        JSONObject json = new JSONObject().put("mpk","0x" + key).put("eth","0x" + "34".repeat(20))
                .put("cid","0x" + "cd".repeat(32) + key);
        JSONObject pair = new JSONObject("{\"en\":true,\"bids\":[{\"p\":0.1,\"a\":100}],\"asks\":[{\"p\":0.11,\"a\":100}]}");
        json.put("pairs",new JSONObject().put(Order.POOL_PAIR,pair));
        Order order = Order.fromJson(json);
        order.signerPk = "0x" + key;
        order.createdBlock = 90;
        order.scanTip = 100;
        order.market = com.eurobuddha.atomix.TradingContext.MINIMA;
        assertEquals(1,order.confirmedPool().asks.size());
        assertFalse(order.hasLiquidity());
        assertTrue(order.effectiveBids(Order.POOL_PAIR).isEmpty());
        assertFalse(SwapOrderBook.makerLive(order, "USDT", false));
        order.market = com.eurobuddha.atomix.TradingContext.MXUSDT;
        assertTrue(order.confirmedPool() == null);
        order.market = com.eurobuddha.atomix.TradingContext.MINIMA;
        order.scanTip = 92;
        assertTrue(order.confirmedPool() == null);
        order.scanTip = 1000;
        assertTrue(order.confirmedPool() == null);
        order.scanTip = 100;
        order.signerPk = "0x" + "ef".repeat(32);
        assertTrue(order.confirmedPool() == null);
    }

    private static Order orderWithLadder() {
        Order o = new Order();
        o.minimaPublicKey = "0x11AA22BB";
        o.ethAddress = "0x33CC44DD";
        o.commsPublicId = "0xCID";
        o.ts = 1_700_000_000_000L;
        o.minimaAvail = 100.0;
        o.usdtAvail = 50.0;
        Order.Pair p = new Order.Pair(true, 0, 0, 0.01);
        // deliberately out-of-order to prove sanitize sorts them best-first
        p.asks.add(new Order.Level(1.03, 25));
        p.asks.add(new Order.Level(1.01, 25));
        p.asks.add(new Order.Level(1.02, 25));
        p.bids.add(new Order.Level(0.98, 25));
        p.bids.add(new Order.Level(0.99, 25));
        o.pairs.put(SYM, p);
        return o;
    }

    // ---- sanitize(): best-first ordering + derived scalars ----

    @Test public void sanitizeSortsAsksAscBidsDescAndDerivesScalars() {
        Order.Pair p = orderWithLadder().pairs.get(SYM);
        Order.sanitize(p);
        assertEquals("asks sorted ascending (best/lowest first)", 1.01, p.asks.get(0).price, 1e-9);
        assertEquals(1.02, p.asks.get(1).price, 1e-9);
        assertEquals(1.03, p.asks.get(2).price, 1e-9);
        assertEquals("bids sorted descending (best/highest first)", 0.99, p.bids.get(0).price, 1e-9);
        assertEquals(0.98, p.bids.get(1).price, 1e-9);
        assertEquals("buy scalar = best (lowest) ask", 1.01, p.buy, 1e-9);
        assertEquals("sell scalar = best (highest) bid", 0.99, p.sell, 1e-9);
    }

    @Test public void sanitizeDropsInvalidLevelsAndCapsToMax() {
        Order.Pair p = new Order.Pair(true, 0, 0, 0);
        p.asks.add(new Order.Level(0, 25));        // price 0 → invalid
        p.asks.add(new Order.Level(1.01, 0));      // amount 0 → invalid
        p.asks.add(new Order.Level(Double.NaN, 25)); // NaN → invalid
        for (int i = 0; i < Order.MAX_LEVELS + 3; i++) p.asks.add(new Order.Level(1.0 + i * 0.01, 25));
        Order.sanitize(p);
        assertTrue("no invalid levels survive", p.asks.stream().allMatch(l -> l.price > 0 && l.amount > 0));
        assertTrue("ladder capped at MAX_LEVELS", p.asks.size() <= Order.MAX_LEVELS);
    }

    @Test public void crossedDetectsBidAtOrAboveAsk() {
        Order.Pair p = new Order.Pair(true, 0, 0, 0);
        p.asks.add(new Order.Level(1.01, 25));
        p.bids.add(new Order.Level(1.05, 25));   // buying higher than selling — crossed
        Order.sanitize(p);
        assertTrue(Order.crossed(p));

        Order.Pair sane = new Order.Pair(true, 0, 0, 0);
        sane.asks.add(new Order.Level(1.02, 25));
        sane.bids.add(new Order.Level(0.98, 25));
        Order.sanitize(sane);
        assertFalse(Order.crossed(sane));
    }

    // ---- toJson()/fromJson(): the signed wire round-trip ----

    @Test public void wireRoundTripPreservesIdentityAndLadder() throws Exception {
        Order o = orderWithLadder();
        Order r = Order.fromJson(o.toJson());

        assertEquals(o.minimaPublicKey, r.minimaPublicKey);
        assertEquals(o.ethAddress, r.ethAddress);
        assertEquals(o.commsPublicId, r.commsPublicId);
        assertEquals(o.ts, r.ts);
        assertEquals(o.minimaAvail, r.minimaAvail, 1e-9);
        assertEquals(o.usdtAvail, r.usdtAvail, 1e-9);

        Order.Pair rp = r.pairs.get(SYM);
        assertTrue(rp.enable);
        assertEquals(0.01, rp.min, 1e-9);
        assertEquals(3, rp.asks.size());
        assertEquals(2, rp.bids.size());
        assertEquals(1.01, rp.asks.get(0).price, 1e-9);   // still best-first after the round-trip
        assertEquals(0.99, rp.bids.get(0).price, 1e-9);
        assertEquals(25.0, rp.asks.get(0).amount, 1e-9);
    }

    @Test public void toJsonExcludesReceiveSideFields() throws Exception {
        // signerPk + coinid are set on RECEIPT (recovered from the coin), never signed. If toJson() ever
        // included them, adding them later would change the canonical bytes and break every peer's signature
        // verification. Assert the signed payload omits them.
        Order o = orderWithLadder();
        o.signerPk = "0xSIGNERPK_SHOULD_NOT_BE_SIGNED";
        o.coinid = "0xCOINID_SHOULD_NOT_BE_SIGNED";
        JSONObject j = o.toJson();
        assertFalse(j.has("signerPk"));
        assertFalse(j.has("coinid"));
        String s = j.toString();
        assertFalse("signed bytes must not carry the receive-side signerPk", s.contains("SIGNERPK_SHOULD_NOT_BE_SIGNED"));
        assertFalse("signed bytes must not carry the receive-side coinid", s.contains("COINID_SHOULD_NOT_BE_SIGNED"));
    }

    @Test public void fromJsonToleratesGarbage() {
        // A peer must never crash on a malformed order coin — fromJson returns a best-effort empty order.
        Order r = Order.fromJson(new JSONObject());
        assertEquals("", r.minimaPublicKey);
        assertTrue(r.pairs.isEmpty() || !r.hasLiquidity());
    }

    // ---- effective levels: real ladder, or a synthetic single level from the legacy scalar ----

    @Test public void effectiveLevelsUseRealLadderWhenPresent() {
        Order o = orderWithLadder();
        Order.sanitize(o.pairs.get(SYM));
        assertEquals(3, o.effectiveAsks(SYM).size());
        assertEquals(2, o.effectiveBids(SYM).size());
        assertEquals("largest ask per-take cap", 25.0, o.maxAskAmount(SYM), 1e-9);
    }

    @Test public void effectiveAsksSynthesizeFromScalarAndBalance() {
        Order o = new Order();
        o.minimaAvail = 100.0;
        Order.Pair p = new Order.Pair(true, 1.02, 0, 0.01);   // buy scalar set, no ladder
        o.pairs.put(SYM, p);
        java.util.List<Order.Level> asks = o.effectiveAsks(SYM);
        assertEquals(1, asks.size());
        assertEquals(1.02, asks.get(0).price, 1e-9);
        assertEquals("synthetic ask size = advertised mxUSDT balance", 100.0, asks.get(0).amount, 1e-9);
    }

    @Test public void effectiveBidsSynthesizeSizeFromUsdtOverPrice() {
        Order o = new Order();
        o.usdtAvail = 50.0;
        Order.Pair p = new Order.Pair(true, 0, 0.98, 0.01);   // sell scalar set, no ladder
        o.pairs.put(SYM, p);
        java.util.List<Order.Level> bids = o.effectiveBids(SYM);
        assertEquals(1, bids.size());
        assertEquals(0.98, bids.get(0).price, 1e-9);
        assertEquals("synthetic bid size = usdtAvail / price", 50.0 / 0.98, bids.get(0).amount, 1e-6);
    }

    @Test public void disabledPairAdvertisesNothing() {
        Order o = orderWithLadder();
        o.pairs.get(SYM).enable = false;
        assertTrue(o.effectiveAsks(SYM).isEmpty());
        assertTrue(o.effectiveBids(SYM).isEmpty());
        assertFalse(o.hasLiquidity());
    }

    // ---- trimAsks(): never advertise a tranche you can't back ----

    @Test public void trimAsksKeepsFirstKAndClearsScalarWhenEmptied() {
        Order o = orderWithLadder();
        Order.sanitize(o.pairs.get(SYM));
        o.trimAsks(SYM, 1);
        assertEquals(1, o.pairs.get(SYM).asks.size());
        assertEquals("kept tranche is the best-priced", 1.01, o.pairs.get(SYM).asks.get(0).price, 1e-9);

        o.trimAsks(SYM, 0);
        assertTrue(o.pairs.get(SYM).asks.isEmpty());
        assertEquals("emptying the ask ladder must also clear the scalar so no synthetic ask resurrects",
                0.0, o.pairs.get(SYM).buy, 1e-9);
        assertTrue(o.effectiveAsks(SYM).isEmpty());
    }

    // ---- hasLiquidity(): a withdrawn order is one with no advertisable side ----

    @Test public void hasLiquidityReflectsAdvertisableSides() {
        Order o = orderWithLadder();
        Order.sanitize(o.pairs.get(SYM));
        assertTrue(o.hasLiquidity());
        o.pairs.get(SYM).asks.clear();
        o.pairs.get(SYM).bids.clear();
        o.pairs.get(SYM).buy = 0;
        o.pairs.get(SYM).sell = 0;
        assertFalse(o.hasLiquidity());
    }
}
