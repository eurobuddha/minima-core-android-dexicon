// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/SweepTxnTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.eurobuddha.comms.NodeApi;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** 0.2.73: the transactions a sweep builds itself — the one split (exact coins to the wallet's own address) and a buy
 *  part's notice paid from its pinned coin — and the signing gate under parallel parts (owner, 7 Dec 2026, item 8). */
public class SweepTxnTest {
    static final String WALLET_ADDR = "MxG0WALLET" + "B".repeat(32);
    static final String C1 = "0x" + "c1".repeat(32), C2 = "0x" + "c2".repeat(32), C3 = "0x" + "c3".repeat(32);
    static final String TX = "0x" + "7a".repeat(32);
    static final String TAKE = "0x" + "AB".repeat(16);
    final List<String> commands = new ArrayList<>();
    /** When set, txnsign replies are held here instead of answered (the gate stays busy). */
    List<NodeApi.Cb> heldSigns;
    String postError;
    MinimaHtlc htlc;

    @Before public void setup() {
        com.eurobuddha.comms.SignGate.resetForTest();
        NodeApi node = mock(NodeApi.class);
        org.mockito.stubbing.Answer<Object> reply = inv -> {
            String c = inv.getArgument(0); NodeApi.Cb cb = inv.getArgument(inv.getArguments().length - 1);
            commands.add(c);
            if (heldSigns != null && c.startsWith("txnsign ")) { heldSigns.add(cb); return null; }
            if (c.startsWith("txnpost ") && postError != null) { cb.onResult(new JSONObject().put("status", false).put("error", postError)); return null; }
            if (c.startsWith("txncheck ")) {
                cb.onResult(new JSONObject().put("status", true).put("response", new JSONObject()
                        .put("valid", new JSONObject().put("basic", true).put("mmrproofs", true).put("scripts", 1))
                        .put("validamounts", true).put("allsignaturesvalid", true).put("validtransaction", true)));
                return null;
            }
            cb.onResult(new JSONObject().put("status", true).put("response", new JSONObject()
                    .put("txpowid", TX).put("miniaddress", WALLET_ADDR).put("publickey", "0x0BC0FFEE")));
            return null;
        };
        doAnswer(reply).when(node).cmd(anyString(), any(NodeApi.Cb.class));
        doAnswer(reply).when(node).cmd(anyString(), any(java.util.function.BooleanSupplier.class), any(NodeApi.Cb.class));
        htlc = new MinimaHtlc(node);
        htlc.setup("MxMYADDR", "0x0BC0FFEE", new MinimaHtlc.SetupCb() {
            @Override public void ok(String a, String p) {}
            @Override public void err(String m) { throw new AssertionError(m); }
        });
        commands.clear();
    }

    private static MinimaHtlc.PostCb into(String[] out) {
        return new MinimaHtlc.PostCb() {
            @Override public void ok(String txpowid) { out[0] = "ok " + txpowid; }
            @Override public void err(String msg) { out[0] = "err " + msg; }
        };
    }

    private List<String> starting(String verb) {
        List<String> out = new ArrayList<>();
        for (String c : commands) if (c.startsWith(verb)) out.add(c);
        return out;
    }

    @Test public void theSplitGivesEachPartAnExactCoinAtTheWalletsOwnAddressAndValidatesBeforePosting() throws Exception {
        String[] r = {null};
        htlc.splitExact(Arrays.asList(C1, C2), "30.5", Arrays.asList("10", "12.25"), MinimaHtlc.USDT_TOKENID, () -> true, into(r));
        assertEquals("ok " + TX, r[0]);
        assertEquals("the address is read from the node now", 1, starting("getaddress").size());
        assertEquals(2, starting("txninput ").size());
        assertTrue(starting("txninput ").get(0).endsWith("coinid:" + C1));
        List<String> outs = starting("txnoutput ");
        assertEquals("two exact outputs and the change", 3, outs.size());
        assertTrue(outs.get(0).contains("amount:10 address:" + WALLET_ADDR + " tokenid:" + MinimaHtlc.USDT_TOKENID));
        assertTrue(outs.get(1).contains("amount:12.25 address:" + WALLET_ADDR));
        assertTrue(outs.get(2).contains("amount:8.25 address:" + WALLET_ADDR));
        for (String o : outs) assertTrue(o.endsWith("storestate:false"));
        int sign = commands.indexOf(starting("txnsign ").get(0)), check = commands.indexOf(starting("txncheck ").get(0)),
                post = commands.indexOf(starting("txnpost ").get(0));
        assertTrue(sign < check && check < post);
        assertTrue(starting("txnpost ").get(0).contains("mine:true txndelete:true"));
    }

    @Test public void aSplitWhoseCoinsDoNotCoverItsOutputsBuildsNothing() {
        String[] r = {null};
        htlc.splitExact(Collections.singletonList(C1), "5", Arrays.asList("3", "3"), MinimaHtlc.USDT_TOKENID, () -> true, into(r));
        assertEquals("err split: the coins do not cover the outputs", r[0]);
        assertTrue(commands.isEmpty());
    }

    @Test public void aFailedSplitPostMayHaveGoneOutAndSaysSo() {
        postError = "node timeout";
        String[] r = {null};
        htlc.splitExact(Collections.singletonList(C1), "20", Arrays.asList("10", "10"), MinimaHtlc.USDT_TOKENID, () -> true, into(r));
        assertTrue(r[0], r[0].startsWith("err POSTED:") && r[0].endsWith("node timeout"));
        assertEquals("every error path deletes the transaction", 1, starting("txndelete ").size());
    }

    @Test public void aNoticeIsPaidFromItsOwnPinnedCoinWithTheSealedTakeInState99() {
        String[] r = {null};
        htlc.postFromCoin(C3, "0.0001", TAKE, "0.000000001", "0xDEADBEEF", () -> true, into(r));
        assertEquals("ok " + TX, r[0]);
        assertEquals("exactly its own coin", 1, starting("txninput ").size());
        assertTrue(starting("txninput ").get(0).endsWith(" coinid:" + C3));
        List<String> outs = starting("txnoutput ");
        assertTrue(outs.get(0).contains("amount:0.000000001 address:" + TAKE + " tokenid:0x00 storestate:true"));
        assertTrue(outs.get(1).contains("amount:0.000099999 address:" + WALLET_ADDR));
        assertTrue(starting("txnstate ").get(0).endsWith("port:99 value:0xDEADBEEF"));
    }

    /** Item 8: parallel parts' locks on one key never sign at once — the signing gate admits one build at a time, and
     *  the next starts the moment the one before it is through. */
    @Test public void parallelLocksSignOneAtATimeThroughTheGate() throws Exception {
        heldSigns = new ArrayList<>();
        String[][] results = new String[3][1];
        String[] coins = {C1, C2, C3};
        for (int k = 0; k < 3; k++)
            htlc.lockFromCoins(Collections.singletonList(coins[k]), "5", "5", "5", "minima", "0xFEEDFACE",
                    "0x" + "ab".repeat(20), "0x" + String.format("%064x", k + 1), 987654, "FALSE", into(results[k]));
        assertEquals("only the first part signs; the others wait at the gate", 1, heldSigns.size());
        assertEquals(1, starting("txncreate ").size());
        heldSigns.remove(0).onResult(new JSONObject().put("status", true).put("response", new JSONObject()));
        assertEquals("the second starts once the first is through", 2, starting("txncreate ").size());
        assertEquals(1, heldSigns.size());
        heldSigns.remove(0).onResult(new JSONObject().put("status", true).put("response", new JSONObject()));
        heldSigns.remove(0).onResult(new JSONObject().put("status", true).put("response", new JSONObject()));
        assertEquals(3, starting("txnpost ").size());
        for (String[] res : results) assertEquals("ok " + TX, res[0]);
    }
}
