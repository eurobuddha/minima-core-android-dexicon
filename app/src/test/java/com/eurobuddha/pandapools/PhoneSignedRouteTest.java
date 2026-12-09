// VENDORED VERBATIM from apks/pandapools 0.10.30 app/src/test/java/com/eurobuddha/pandapools/PhoneSignedRouteTest.java by scripts/vendor-pandapools.sh — do not edit here; re-vendor.
package com.eurobuddha.pandapools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.minima.database.userprefs.txndb.TxnRow;
import org.minima.objects.Coin;
import org.minima.objects.CoinProof;
import org.minima.objects.ScriptProof;
import org.minima.objects.Token;
import org.minima.objects.Transaction;
import org.minima.objects.Witness;
import org.minima.objects.base.MiniData;
import org.minima.objects.base.MiniNumber;
import org.minima.objects.base.MiniString;
import org.minima.objects.mmr.MMRData;
import org.minima.objects.mmr.MMREntryNumber;
import org.minima.objects.mmr.MMRProof;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** 0.10.30: a phone-signed (Trading Account) swap must fit the 40,000-hex node link. The owner's 3 MxUSD buy (9 Dec 2026)
 *  was water-filled over 3 pools and refused at ~41,992 before signing. */
public class PhoneSignedRouteTest {

    /** MxUSD's on-chain descriptor (tools/dexHistory archive): every token coin in the txn carries it. */
    private static final String MXUSD_NAME = "{\"url\":\"https://mxusd.global/svg/USDT.svg\",\"ticker\":\"USDT\",\"description\":\"USDT bridged native Minima token\",\"webvalidate\":\"https://mxusd.global/validation/USDT.txt\",\"external_url\":\"https://mxusd.global\",\"owner\":\"MINIMAXIA.GLOBAL.SA\",\"name\":\"USDT\"}";
    private final Random rnd = new Random(1);

    private MiniData h() { byte[] b = new byte[32]; rnd.nextBytes(b); return new MiniData(b); }
    private Coin coin(MiniData id, MiniData addr, String amt, Token t) {
        Coin c = new Coin(id, addr, new MiniNumber(amt), Token.TOKENID_MINIMA, false);
        if (t != null) { c.resetTokenID(t.getTokenID()); c.setToken(t); }
        return c;
    }
    private Coin in(MiniData addr, String amt, Token t) {
        Coin c = coin(h(), addr, amt, t);
        c.setMMREntryNumber(new MMREntryNumber(new java.math.BigInteger("123456789"))); c.setBlockCreated(new MiniNumber("2250123"));
        return c;
    }

    /** The pool covenant as deployed (PoolCovenant), with its parameters filled: one script proof per pool address. */
    private static final String COVENANT = "IF SIGNEDBY($OPK) THEN IF VERIFYOUT(@INPUT $OADR @AMOUNT @TOKENID FALSE) THEN RETURN TRUE ENDIF RETURN GETOUTADDR(@INPUT) EQ @ADDRESS AND GETOUTTOK(@INPUT) EQ @TOKENID AND GETOUTAMT(@INPUT) GTE @AMOUNT ENDIF IF @TOKENID EQ 0x00 THEN ASSERT @INPUT % 2 EQ 0 LET s=@INPUT+1 ASSERT GETINADDR(s) EQ @ADDRESS AND GETINTOK(s) EQ $TOK ASSERT GETOUTADDR(s) EQ @ADDRESS AND GETOUTTOK(s) EQ $TOK LET x=@AMOUNT LET y=GETINAMT(s) LET nx=GETOUTAMT(@INPUT) LET ny=GETOUTAMT(s) ASSERT VERIFYOUT(@INPUT @ADDRESS nx 0x00 FALSE) ELSE ASSERT @TOKENID EQ $TOK AND @INPUT % 2 EQ 1 LET s=@INPUT-1 ASSERT GETINADDR(s) EQ @ADDRESS AND GETINTOK(s) EQ 0x00 ASSERT GETOUTADDR(s) EQ @ADDRESS AND GETOUTTOK(s) EQ 0x00 LET y=@AMOUNT LET x=GETINAMT(s) LET ny=GETOUTAMT(@INPUT) LET nx=GETOUTAMT(s) ASSERT VERIFYOUT(@INPUT @ADDRESS ny $TOK FALSE) ENDIF LET dx=nx-x LET dy=ny-y LET fx=MAX(dx 0)*5/1000 LET fy=MAX(dy 0)*5/1000 RETURN (nx-fx)*(ny-fy) GTE MAX(x*y $KMIN)";

    private CoinProof proof(Coin c, int depth) {
        MMRProof p = new MMRProof(new MiniNumber("2251000"));
        for (int i = 0; i < depth; i++) p.addProofChunk(rnd.nextBoolean(), new MMRData(h(), new MiniNumber("123456.789")));
        return new CoinProof(c, p);
    }

    /** VirtualWallet.signInputs' size check at txnsign (0.4.0 account module): the row as it will post - real coin
     *  proofs (MMR depth 30; mainnet's archive entries sit around 21 levels) and one script per input address - plus
     *  12,000 per account key still to sign. {@code payToken}: the taker pays MxUSD (buys MINIMA). */
    private int estimate(int pools, int fundCoins, int keys, boolean payToken) throws Exception {
        Token t = new Token(h(), new MiniNumber("36"), new MiniNumber("0.000000000000000000000000001"), new MiniString(MXUSD_NAME),
                new MiniString("RETURN TRUE"), new MiniNumber("2005172"));
        String tokAmt = "0.000000000000000000000000001234567891234";
        Transaction tx = new Transaction();
        Witness w = new Witness();
        for (int k = 0; k < pools; k++) {
            MiniData pa = h(); tx.addInput(in(pa, "333333.12345678", null)); tx.addInput(in(pa, tokAmt, t));
            w.addScript(new ScriptProof(COVENANT.replace("$OPK", h().to0xString()).replace("$OADR", h().to0xString())
                    .replace("$TOK", h().to0xString()).replace("$KMIN", "12345678901234567890")));
        }
        MiniData me = h();
        w.addScript(new ScriptProof("RETURN SIGNEDBY(" + h().to0xString() + ")"));
        for (int f = 0; f < fundCoins; f++) tx.addInput(in(me, payToken ? "0.00000000000000000000000000000312345678" : "1234.56789", payToken ? t : null));
        for (int k = 0; k < pools; k++) { MiniData pa = h(); tx.addOutput(coin(Coin.COINID_OUTPUT, pa, "333334.12345678", null)); tx.addOutput(coin(Coin.COINID_OUTPUT, pa, tokAmt, t)); }
        tx.addOutput(coin(Coin.COINID_OUTPUT, me, "1234.56789012", payToken ? null : t));
        tx.addOutput(coin(Coin.COINID_OUTPUT, me, payToken ? "0.00000000000000000000000000000012345678" : "12.3456789", payToken ? t : null));
        for (Coin c : tx.getAllInputs()) w.addCoinProof(proof(c, 30));
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(bo);
        new TxnRow("ppswap_1733750000000_abcdef", tx, w).writeDataStream(d);
        d.flush();
        return new MiniData(bo.toByteArray()).to0xString().length() + keys * 12_000;
    }

    @Test public void theQuotedCapFitsTheLinkForMxUsdBothWays() throws Exception {
        int max = com.eurobuddha.account.VirtualWallet.MAX_POST_HEX;
        assertEquals(2, PoolRouter.maxPools(true));
        assertEquals(PoolRouter.MAX_POOLS, PoolRouter.maxPools(false));
        for (boolean payToken : new boolean[]{true, false}) {
            assertTrue("2 pools, 1 coin, pay MxUSD=" + payToken, estimate(PoolRouter.PHONE_POOLS, 1, 1, payToken) <= max);
            // 2 coins on 2 pools does not fit: PoolTxn re-routes it through 1 pool (within REROUTE_TOLERANCE) or says why
            assertTrue("1 pool, 2 coins on one key, pay MxUSD=" + payToken, estimate(1, 2, 1, payToken) <= max);
            assertTrue("3 pools is what the owner's refused swap was", estimate(PoolRouter.PHONE_POOLS + 1, 1, 1, payToken) > max);
        }
    }

    private static List<Pool> equalPools(int n) {
        List<Pool> l = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Pool p = new Pool();
            p.reserveM = new BigDecimal("330000"); p.reserveT = new BigDecimal("1000");
            p.tokDecimals = 8; p.kmin = "1"; p.tok = "0xTOK"; p.address = "0xPOOL" + i;
            p.coinidM = "0x" + (2 * i + 10); p.coinidT = "0x" + (2 * i + 11);
            l.add(p);
        }
        return l;
    }

    @Test public void aSmallSwapOverSixPoolsQuotesAtMostTheCap() {
        BigDecimal in = new BigDecimal("3");
        PoolRouter.Route free = PoolRouter.route(equalPools(6), false, in);
        assertTrue(free.ok);
        assertTrue("uncapped spreads wide", free.poolsUsed > 2);
        PoolRouter.Route capped = PoolRouter.route(equalPools(6), false, in, PoolRouter.maxPools(true));
        assertTrue(capped.ok);
        assertTrue(capped.poolsUsed <= 2);
        assertTrue(capped.capped);
        assertEquals(0, capped.totalIn.compareTo(free.totalIn));
        assertEquals(6, capped.poolsAvailable);
    }

    @Test public void onlyThePhonesPreSignRefusalReroutes() {
        assertTrue(PoolTxn.refusedForSize("txnsign failed : Transaction too large for the node link (~41992 chars). Nothing was signed."));
        assertTrue("0.3.99 wording", PoolTxn.refusedForSize("txnsign failed : Transaction too large for the node link (~41992 chars) — use fewer coins. Nothing was signed."));
        assertFalse("post-time gate: already signed", PoolTxn.refusedForSize("txnpost failed : Transaction too large for the node link (41992 chars) — split it. Nothing was posted."));
        assertFalse(PoolTxn.refusedForSize("An input is spent, pending in another transaction, or unreadable. Refresh and verify reserves before retrying. Nothing was signed."));
        assertFalse(PoolTxn.refusedForSize(null));
    }

    @Test public void fewerPoolsKeepsTheAmountAndShrinksInPlaceDownToOne() {
        PoolRouter.Route r = PoolRouter.route(equalPools(6), true, new BigDecimal("300"));   // small: each step costs well under 0.5%
        assertTrue(r.ok);
        BigDecimal paid = r.totalIn;
        List<String> pair = new ArrayList<>(r.pairAddresses);
        int n = r.allocs.size();
        assertTrue(n > 2);
        while (r.allocs.size() > 1) {
            int before = r.allocs.size();
            assertTrue(PoolTxn.fewerPools(r, true));
            assertEquals(before - 1, r.allocs.size());
            assertEquals(r.allocs.size(), r.poolsUsed);
            assertTrue(r.totalIn.compareTo(paid) <= 0);
            assertTrue(r.totalOut.signum() > 0);
            assertEquals("the pair's addresses stay excluded from funding", pair, r.pairAddresses);
        }
        assertFalse("one pool is the floor", PoolTxn.fewerPools(r, true));
        assertEquals(1, r.allocs.size());
        assertTrue("never more than the tolerance below what was confirmed",
                r.totalOut.compareTo(r.quotedOut.multiply(BigDecimal.ONE.subtract(PoolTxn.REROUTE_TOLERANCE))) >= 0);
    }

    @Test public void aRerouteThatCostsMoreThanTheToleranceIsRefusedAndLeavesTheRoute() {
        PoolRouter.Route r = PoolRouter.route(equalPools(2), true, new BigDecimal("30000"));   // ~9% of a pool: 1 pool costs ~4%
        assertEquals(2, r.allocs.size());
        BigDecimal out = r.totalOut;
        assertFalse(PoolTxn.fewerPools(r, true));
        assertEquals("route untouched", 2, r.allocs.size());
        assertEquals(0, out.compareTo(r.totalOut));
        assertTrue(PoolTxn.TOO_LARGE.contains("Nothing was signed") && PoolTxn.TOO_LARGE.contains("combine your coins"));
    }
}
