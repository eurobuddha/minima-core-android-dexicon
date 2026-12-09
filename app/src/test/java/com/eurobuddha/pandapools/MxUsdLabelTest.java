// VENDORED VERBATIM from apks/pandapools 0.10.30 app/src/test/java/com/eurobuddha/pandapools/MxUsdLabelTest.java by scripts/vendor-pandapools.sh — do not edit here; re-vendor.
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

    /** Look-alikes (homoglyphs, invisible characters, spacing) never pass for the dollar token (final review 2026-12-02). */
    @Test public void lookAlikeNamesAreCaught() {
        for (String n : new String[]{"USDT", "usdt ", "USD", "MxUSD", "mxUSDT", "\u041Cx\u0055SD", "USD\u0422", "\u200BUSDT", "U S D T", "\uFF35\uFF33\uFF24\uFF34", "U\u0405DT", "m\u0425usdt", "USD\u00A0T"})
            assertTrue(n, Util.looksLikeDollar(n));
        for (String n : new String[]{"USD Coin", "USDC", "Tether USD", "Tether Gold", "USDT0", "XUSD", "Gold", ""})
            assertFalse(n, Util.looksLikeDollar(n));
        String fake = "0x" + new String(new char[64]).replace('\0', 'E');
        TokenMeta m = TokenMeta.parse("\u041CxUSD", fake);
        assertEquals(fake, m.name);
        assertEquals("Gold", TokenMeta.parse("Gold", fake).name);
        Pool p = new Pool(); p.tok = fake; p.tokName = "USD\u0422"; assertEquals(fake, p.tokenLabel());
    }

    /** Review vectors 2026-12-02 (62): every look-alike of USD/USDT/MxUSD is caught; honest names are left alone. */
    @Test public void strongerLookAlikeVectors() {
        String[] caught = {
            "USDT", "usdt ", "USD", "MxUSD", "mxUSDT", "MXUSDT", "Usd",
            "\u041CxUSD",                 // Cyrillic M
            "USD\u0422", "U\u0405DT", "u\u0455dt", "\u039CxUSD", "m\u0425usdt",
            "\u200BUSDT", "US\u00ADDT", "US\u2060DT", "US\u180EDT", "U S D T", "USD\u00A0T", "US\u3000DT",
            "\uFF35\uFF33\uFF24\uFF34",       // fullwidth
            "\uD835\uDC14\uD835\uDC12\uD835\uDC03\uD835\uDC13",   // math bold
            "\u24CA\u24C8\u24B9\u24C9",       // circled
            "\uA4F4\uA4E2\uA4D3\uA4D4",       // Lisu USDT
            "\uA4DFx\uA4F4\uA4E2\uA4D3",      // Lisu M, Latin x, Lisu USD
            "U\u13DA\u13A0\u13A2",            // Cherokee S D T
            "\u054DSDT", "\u057Dsdt", "U\u054FDT",   // Armenian
            "US\u0500T", "us\u0501t",         // Komi DE
            "\u1D1C\uA731\u1D05\u1D1B",       // small capitals
            "\u144CS\u15EAT", "M\u166DUSD",   // Canadian syllabics
            "US\u034FDT", "USD\uFE0FT", "USD\uDB40\uDD00T",   // CGJ, VS16, VS17 (supplementary)
            "USD\uFFA0T", "USD\u3164T", "US\u115FDT", "USD\u2800T",   // blank-rendering letters
            "U\u0301SDT",                     // combining accent
            "\uDB40\uDC55\uDB40\uDC53USDT",   // tag characters
        };
        String[] kept = {
            "USD Coin", "USDC", "Tether USD", "Tether Gold", "USDT0", "XUSD", "TUSD", "sUSD", "USDe", "USDS",
            "DAI", "Gold", "musdt", "MINIMA", "Minima", "\u0420\u0443\u0431\u043B\u044C", "\u6BD4\u7279\u5E01", "", " ",
        };
        assertEquals(Util.foldTablesLength()[0], Util.foldTablesLength()[1]);
        for (String s : caught) assertTrue("missed " + s, Util.looksLikeDollar(s));
        for (String s : kept) assertFalse("wrongly caught " + s, Util.looksLikeDollar(s));
    }
}
