package com.eurobuddha.pandapools;

import static org.junit.Assert.*;

import org.junit.Test;

/** The Minima dollar token is MxUSD everywhere it is shown, though its on-chain name (and old stored rows) say USDT. */
public class MxUsdLabelTest {
    @Test public void oldActivityRowsShowMxUsd() {
        ActivityLog.Entry e = new ActivityLog.Entry(ActivityLog.SWAP, "−100 MINIMA  ·  +0.30614242 USDT", "0x01", 1, 0L, false, null);
        assertEquals("−100 MINIMA  ·  +0.30614242 MxUSD", e.display());
        assertEquals("+1 MxUSD", new ActivityLog.Entry(ActivityLog.SWAP, "+1 mxUSDT", "0x01", 1, 0L, false, null).display());
        assertEquals("unchanged", "−5 MINIMA  ·  +1 FOO", new ActivityLog.Entry(ActivityLog.SWAP, "−5 MINIMA  ·  +1 FOO", "0x01", 1, 0L, false, null).display());
    }

    @Test public void historyRowNamesTheTokenById() {
        HistoryEntry h = new HistoryEntry();
        h.tokenid = Util.MXUSD_TOKENID; h.tokenName = "USDT";   // what the node's token metadata stored
        assertEquals("MxUSD", h.tokenLabel());
        h.tokenid = "0x00"; assertEquals("Minima", h.tokenLabel());
    }

    /** 2026-12-02: the wallet, Assets and withdraw screens took the name from the node's live token JSON and showed "USDT". */
    @Test public void walletTokenMetadataNamesTheTokenById() throws Exception {
        org.json.JSONObject onchain = new org.json.JSONObject("{\"name\":{\"name\":\"USDT\",\"ticker\":\"USDT\",\"owner\":\"MINIMAXIA.GLOBAL.SA\"},\"decimals\":\"8\"}");
        TokenMeta m = TokenMeta.parse(onchain, Util.MXUSD_TOKENID);
        assertEquals("MxUSD", m.name); assertEquals("MxUSD", m.ticker);
        assertEquals("MxUSD", TokenMeta.parse("USDT", Util.MXUSD_TOKENID).name);
        org.json.JSONObject bal = new org.json.JSONObject().put("tokenid", Util.MXUSD_TOKENID).put("token", onchain).put("confirmed", "1").put("sendable", "1").put("unconfirmed", "0").put("coins", "1");
        TokenBalance b = TokenBalance.from(bal);
        assertEquals("MxUSD", b.name); assertEquals("MxUSD", b.meta.ticker);
        assertEquals("GLD", TokenMeta.parse(new org.json.JSONObject("{\"name\":{\"name\":\"Gold\",\"ticker\":\"GLD\"}}"), "0x" + new String(new char[64]).replace('\0', 'A')).ticker);
    }

    /** A pool of ANOTHER token that calls itself USDT/MxUSD is named by its whole id, never as the dollar token. */
    @Test public void imitationPoolIsNamedById() {
        Pool p = new Pool(); String fake = "0x" + new String(new char[64]).replace('\0', 'C');
        p.tok = fake; p.tokName = "USDT"; assertEquals(fake, p.tokenLabel());
        p.tokName = "MxUSD"; assertEquals(fake, p.tokenLabel());
        p.tokName = "Gold"; assertEquals("Gold", p.tokenLabel());
        p.tok = Util.MXUSD_TOKENID; p.tokName = "USDT"; assertEquals("MxUSD", p.tokenLabel());
    }

    /** Stored feed events say "USDT": the pool's real token decides, never the stored word (review 2026-12-02). */
    @Test public void storedFeedLabelFollowsThePoolsToken() {
        String mxPool = "0x" + new String(new char[64]).replace('\0', 'A'), scamPool = "0x" + new String(new char[64]).replace('\0', 'B');
        String scamTok = "0x" + new String(new char[64]).replace('\0', 'C');
        java.util.Map<String, String> poolTok = new java.util.HashMap<>();
        poolTok.put(mxPool.toLowerCase(), Util.MXUSD_TOKENID); poolTok.put(scamPool.toLowerCase(), scamTok);
        java.math.BigDecimal one = java.math.BigDecimal.ONE;
        assertEquals("MxUSD", ActivityView.feedLabel(new GlobalFeed.Event("SWAP", mxPool, "USDT", true, one, one, one, 0L), poolTok));
        assertEquals(scamTok, ActivityView.feedLabel(new GlobalFeed.Event("SWAP", scamPool, "USDT", true, one, one, one, 0L), poolTok));
        assertTrue(ActivityView.feedLabel(new GlobalFeed.Event("SWAP", "0xDD", "mxUSDT", true, one, one, one, 0L), poolTok).startsWith("MxUSD (unverified"));
        assertEquals("Gold", ActivityView.feedLabel(new GlobalFeed.Event("SWAP", scamPool, "Gold", true, one, one, one, 0L), poolTok));
    }
}
