// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewRevealRecoveryTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.os.Handler;

import com.eurobuddha.atomix.eth.EthHtlc;
import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.comms.NodeApi;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.web3j.crypto.Credentials;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Re-review of 0.2.73 (commit 64807047328c7ec64c251f9a0a0d814a18080875):
 *  - N1 (high): both reveal guards captured "is the secret still mine?" ONCE and kept refusing after it became public, so a
 *    recovery claim or withdraw could be blocked while the counterparty refunds. They now read the durable state at every
 *    answer: the deadline stops only a FIRST reveal too late, never a recovery.
 *  - 2 (high, partly fixed): the Minima guard estimated the tip from elapsed time since the poll; the Ethereum one from
 *    the chain time read before the journal queue. Now the claim reads the tip inside the signing queue right before the
 *    post, and the withdraw reads chain time and the contract at every journal check.
 *  - 3 (high, partly fixed): a Minima claim marked the secret out only in its callback; a process that died after the post
 *    left still believed it private. The post now records the exposure before it is dispatched.
 */
public class ReviewRevealRecoveryTest {
    static final String HASH = "0x" + "44".repeat(32), SECRET = "0x" + "33".repeat(32);
    SwapEngine engine; SwapDb db; EthRpc rpc; SwapDb.Swap sw;
    final long now = System.currentTimeMillis() / 1000;
    final Set<String> logged = new HashSet<>();

    @Before public void setUp() throws Exception {
        SwapEngine.clearRetryMarkersForTest();
        com.eurobuddha.comms.SignGate.resetForTest();
        com.eurobuddha.atomix.eth.JournalFixture.install();
        db = mock(SwapDb.class); rpc = mock(EthRpc.class);
        sw = new SwapDb.Swap(); sw.hash = HASH; sw.status = SwapDb.ST_LOCKED; sw.role = "INITIATOR"; sw.buyToken = com.eurobuddha.atomix.TradingContext.MXUSDT.coinLabel;
        when(db.getSwap(HASH)).thenReturn(sw);
        when(db.getSecret(HASH)).thenReturn(SECRET);
        when(db.getRequest(HASH)).thenReturn(new String[]{"4.95", "minima"});
        doAnswer(i -> logged.add(i.getArgument(0) + "|" + i.getArgument(1))).when(db).logEvent(anyString(), anyString(), anyString(), anyString(), anyString());
        when(db.recordEvent(anyString(), anyString(), anyString(), anyString(), anyString())).thenAnswer(i -> { logged.add(i.getArgument(0) + "|" + i.getArgument(1)); return true; });
        when(db.hasEvent(anyString(), anyString())).thenAnswer(i -> logged.contains(i.getArgument(0) + "|" + i.getArgument(1)));
        when(rpc.callStr(eq("eth_gasPrice"), any())).thenReturn("0x3b9aca00");
        when(rpc.baseFeePerGasOrZero()).thenReturn(BigInteger.ZERO);
        when(rpc.latestBlockTimestamp()).thenReturn(now);
    }
    @After public void tearDown() { SwapEngine.clearRetryMarkersForTest(); if (engine != null) engine.shutdown(); }

    private void engineWith(MinimaHtlc minima) {
        EthWallet wallet = mock(EthWallet.class);
        when(wallet.address()).thenReturn("0x" + "12".repeat(20));
        when(wallet.creds()).thenReturn(Credentials.create("01"));
        try { when(wallet.ethBalanceWei(any())).thenReturn(BigInteger.TEN.pow(18)); } catch (Exception e) { throw new AssertionError(e); }
        engine = new SwapEngine(mock(NodeApi.class), minima, db, wallet, mock(Handler.class), mock(SwapEngine.Notifier.class));
        engine.setNetwork(rpc, EthNet.MAINNET);
        engine.setMyMinimaPk("0xAAAA");
    }

    private static JSONObject coin(int timelock) throws Exception {
        return new JSONObject().put("coinid", "0x" + "c1".repeat(32)).put("tokenid", MinimaHtlc.USDT_TOKENID).put("tokenamount", "4.95")
                .put("state", new JSONObject().put("0", "0x0B0B").put("1", "1").put("2", "[minima]").put("6", "0x01")
                        .put("3", String.valueOf(timelock)).put("4", "0xAAAA").put("5", HASH));
    }
    private void secretGoesOut() { logged.add(HASH + "|" + SwapDb.EV_SECRET_OUT); }

    // ---- N1 ----

    /** The reviewer's scenario: a claim's guard is created while an earlier post awaits its answer; that answer records the
     *  secret as out; the queued claim, past its original margin, must still go out. */
    @Test public void aClaimGuardLetsTheRecoveryThroughOnceTheSecretIsOut() throws Exception {
        MinimaHtlc minima = mock(MinimaHtlc.class);
        engineWith(minima);
        try { engine.checkCanSwapCoin(coin(120), 100); } catch (RuntimeException androidLog) { }
        ArgumentCaptor<MinimaHtlc.RevealGuard> g = ArgumentCaptor.forClass(MinimaHtlc.RevealGuard.class);
        verify(minima).claim(any(), eq(HASH), eq(SECRET), g.capture(), any());
        assertFalse("still private, 1 block left: no first reveal", g.getValue().mayReveal(119, 0));
        secretGoesOut();
        assertTrue("public now: the recovery is never held back", g.getValue().mayReveal(119, 3_600_000));
    }

    @Test public void aWithdrawGuardLetsTheRecoveryThroughOnceTheSecretIsOut() throws Exception {
        engineWith(mock(MinimaHtlc.class));
        EthHtlc eth = mock(EthHtlc.class);
        EthHtlc.Contract c = contract(now + 7200);
        when(eth.canCollect(anyString())).thenReturn(true);
        when(eth.getContractOn(anyString(), anyString())).thenReturn(c);
        BooleanSupplier auth = withdrawAuthorization(eth, c);
        when(rpc.latestBlockTimestamp()).thenReturn(c.timelock - 60);
        assertFalse("still private, one minute left: no first reveal", auth.getAsBoolean());
        secretGoesOut();
        assertTrue("public now: the recovery is never held back", auth.getAsBoolean());
    }

    // ---- 2: fresh chain reads ----

    /** The withdraw's guard reads the chain at every journal check: chain time that jumped (no device time passed) and a
     *  contract no longer collectable both stop it; an unreadable chain stops it. */
    @Test public void theWithdrawGuardReadsTheChainAtEveryCheck() throws Exception {
        engineWith(mock(MinimaHtlc.class));
        EthHtlc eth = mock(EthHtlc.class);
        EthHtlc.Contract c = contract(now + 7200);
        when(eth.canCollect(anyString())).thenReturn(true);
        when(eth.getContractOn(anyString(), anyString())).thenReturn(c);
        BooleanSupplier auth = withdrawAuthorization(eth, c);
        assertTrue(auth.getAsBoolean());
        when(rpc.latestBlockTimestamp()).thenReturn(c.timelock - SwapEngine.REVEAL_MIN_SECS + 1);
        assertFalse("the chain moved on while the withdraw queued", auth.getAsBoolean());
        when(rpc.latestBlockTimestamp()).thenReturn(now);
        when(eth.canCollect(anyString())).thenReturn(false);
        assertFalse("the counterparty refunded meanwhile: a reverted withdraw would still publish the secret", auth.getAsBoolean());
        when(eth.canCollect(anyString())).thenThrow(new java.io.IOException("endpoint down"));
        assertFalse("unreadable is a no", auth.getAsBoolean());
    }

    /** The claim reads the tip inside the signing queue right before its post: a chain that moved to 11 blocks before the
     *  refund while the claim waited (no device time passed) gets no post, and its transaction is deleted. */
    @Test public void aClaimReadsTheTipRightBeforeItsPost() throws Exception {
        Node n = new Node(100, 109);
        engineWith(n.htlc());
        try { engine.checkCanSwapCoin(coin(120), 100); } catch (RuntimeException androidLog) { }
        assertTrue("the tip was read again before the post: " + n.sent, n.blockReads >= 2);
        assertFalse("no post at 11 blocks left: " + n.sent, n.sent.stream().anyMatch(c -> c.startsWith("txnpost ")));
        assertTrue("the transaction is deleted: " + n.sent, n.sent.stream().anyMatch(c -> c.startsWith("txndelete ")));
        assertFalse("nothing went out: still private", logged.contains(HASH + "|" + SwapDb.EV_SECRET_OUT));
    }

    // ---- 3: crash-safe Minima reveal ----

    /** The post is dispatched and the process dies before any answer: the attempt must already be on record, so the
     *  restart's retry takes the released claim (third review, F1) — but not as a public secret (F2). */
    @Test public void aClaimRecordsTheAttemptBeforeThePostLeaves() throws Exception {
        Node n = new Node(100, 100);
        n.dieOnPost = true;
        engineWith(n.htlc());
        try { engine.checkCanSwapCoin(coin(120), 100); } catch (RuntimeException androidLog) { }
        assertTrue("the post was dispatched: " + n.sent, n.sent.stream().anyMatch(c -> c.startsWith("txnpost ")));
        assertTrue("recorded before it left", n.triedAtPost);
        assertFalse("not as a public secret", n.outAtPost);
    }

    // ---- Third review of 0.2.73 (commit 1591e401191f41c620042630d907a1a5e7cd4a92) ----

    private void attempted() { logged.add(HASH + "|" + SwapDb.EV_REVEAL_TRIED); }

    /** F1: after a process death mid-claim (the attempt is on record) the retry is the released 0.2.72 claim: a chain tip
     *  that cannot be read does not stop it. */
    @Test public void aRecoveryClaimWhoseTipReadFailsStillPosts() throws Exception {
        attempted();
        Node n = new Node(100);
        n.tipUnreadable = true;
        engineWith(n.htlc());
        try { engine.checkCanSwapCoin(coin(200), 100); } catch (RuntimeException androidLog) { }
        assertTrue("the recovery claim went out: " + n.sent, n.sent.stream().anyMatch(c -> c.startsWith("txnpost ")));
    }

    /** F1: a responder's claim (the initiator already revealed the secret) needs no tip read either. */
    @Test public void aResponderClaimNeedsNoTipRead() throws Exception {
        sw.role = "RESPONDER";
        Node n = new Node(100);
        n.tipUnreadable = true;
        engineWith(n.htlc());
        try { engine.checkCanSwapCoin(coin(200), 100); } catch (RuntimeException androidLog) { }
        assertTrue("the claim went out: " + n.sent, n.sent.stream().anyMatch(c -> c.startsWith("txnpost ")));
    }

    /** F1, the other side of the rule: a FIRST reveal still stops when the tip cannot be read. */
    @Test public void aFirstRevealStillStopsOnAnUnreadableTip() throws Exception {
        Node n = new Node(100);
        n.tipUnreadable = true;
        engineWith(n.htlc());
        try { engine.checkCanSwapCoin(coin(200), 100); } catch (RuntimeException androidLog) { }
        assertFalse("no first reveal without a tip: " + n.sent, n.sent.stream().anyMatch(c -> c.startsWith("txnpost ")));
    }

    /** F2, the reviewer's scenario: the first reveal's authorization recorded its attempt, then the post was refused
     *  before it reached the node (WriteSafety). Nobody has the secret: the retry, one block before the refund, must still
     *  pass the margin — it does not. */
    @Test public void anAttemptNobodyReceivedDoesNotLiftTheMargin() throws Exception {
        Node n = new Node(100);
        n.refusePost = NodeApi.ERR_WRITE_UNCERTAIN;
        engineWith(n.htlc());
        try { engine.checkCanSwapCoin(coin(200), 100); } catch (RuntimeException androidLog) { }
        assertEquals("one post attempted: " + n.sent, 1, n.sent.stream().filter(c -> c.startsWith("txnpost ")).count());
        SwapEngine.clearRetryMarkersForTest();
        n.sent.clear();
        try { engine.checkCanSwapCoin(coin(200), 200 - SwapEngine.REVEAL_MIN_BLOCKS + 1); } catch (RuntimeException androidLog) { }
        assertTrue("no claim inside the margin: " + n.sent, n.sent.isEmpty());
    }

    /** F2: an attempt the node accepted IS out — a retry inside the margin goes (the R2-1 rule, unchanged). */
    @Test public void anAcceptedPostLiftsTheMargin() throws Exception {
        Node n = new Node(100);
        engineWith(n.htlc());
        try { engine.checkCanSwapCoin(coin(200), 100); } catch (RuntimeException androidLog) { }
        assertTrue(logged.contains(HASH + "|" + SwapDb.EV_SECRET_OUT));
        SwapEngine.clearRetryMarkersForTest();
        n.sent.clear();
        try { engine.checkCanSwapCoin(coin(200), 200 - SwapEngine.REVEAL_MIN_BLOCKS + 1); } catch (RuntimeException androidLog) { }
        assertTrue("the retry goes: " + n.sent, n.sent.stream().anyMatch(c -> c.startsWith("txnpost ")));
    }

    // ---- fixtures ----

    /** A node that answers every command, "block" from a script of tips, and checks authorizations on dispatch as NodeApi
     *  does. With {@code dieOnPost} the txnpost is dispatched and never answered. */
    final class Node {
        final ArrayDeque<Integer> tips = new ArrayDeque<>();
        final List<String> sent = new ArrayList<>();
        int blockReads; boolean dieOnPost, outAtPost, triedAtPost, tipUnreadable;
        String refusePost;
        Node(Integer... tips) { for (Integer t : tips) this.tips.add(t); }
        MinimaHtlc htlc() throws Exception {
            NodeApi node = mock(NodeApi.class);
            org.mockito.stubbing.Answer<Object> reply = inv -> {
                String command = inv.getArgument(0);
                NodeApi.Cb cb = inv.getArgument(inv.getArguments().length - 1);
                if (inv.getArguments().length == 3 && !((BooleanSupplier) inv.getArgument(1)).getAsBoolean()) { cb.onError(NodeApi.ERR_COMMAND_CHANGED); return null; }
                sent.add(command);
                int tip = 100;
                if (command.equals("block")) {
                    blockReads++; tip = tips.size() > 1 ? tips.poll() : tips.isEmpty() ? 100 : tips.peek();
                    if (tipUnreadable) { cb.onError("node busy"); return null; }
                }
                if (command.startsWith("txnpost ")) {
                    outAtPost = logged.contains(HASH + "|" + SwapDb.EV_SECRET_OUT);
                    triedAtPost = logged.contains(HASH + "|" + SwapDb.EV_REVEAL_TRIED);
                    if (dieOnPost) return null;
                    if (refusePost != null) { cb.onError(refusePost); return null; }
                }
                cb.onResult(new JSONObject().put("status", true).put("response", new JSONObject().put("txpowid", "0x" + "ab".repeat(32))
                        .put("block", String.valueOf(tip)).put("miniaddress", "MxMYADDR").put("publickey", "0xAAAA")
                        .put("valid", new JSONObject().put("basic", true).put("mmrproofs", true).put("scripts", 1))
                        .put("validamounts", true).put("allsignaturesvalid", true).put("validtransaction", true)));
                return null;
            };
            doAnswer(reply).when(node).cmd(anyString(), any(NodeApi.Cb.class));
            doAnswer(reply).when(node).cmd(anyString(), any(BooleanSupplier.class), any(NodeApi.Cb.class));
            MinimaHtlc htlc = new MinimaHtlc(node);
            htlc.setup("MxMYADDR", "0xAAAA", new MinimaHtlc.SetupCb() {
                @Override public void ok(String a, String p) { }
                @Override public void err(String m) { throw new AssertionError(m); }
            });
            sent.clear();
            return htlc;
        }
    }

    private EthHtlc.Contract contract(long timelock) {
        EthHtlc.Contract c = new EthHtlc.Contract();
        c.contractId = EthHtlc.contractId(HASH); c.owner = "0x" + "11".repeat(20); c.receiver = "0x" + "12".repeat(20);
        c.tokenContract = EthNet.MAINNET.token("USDT").address; c.hashlock = HASH;
        c.amount = BigInteger.valueOf(1_000_000); c.requestAmount = BigInteger.TEN; c.timelock = timelock;
        return c;
    }

    /** The authorization checkCanCollectEth hands the withdraw (which the journal then refuses: nothing went out). */
    private BooleanSupplier withdrawAuthorization(EthHtlc eth, EthHtlc.Contract c) throws Exception {
        when(db.getRequest(HASH)).thenReturn(null);
        doThrow(new IllegalStateException(com.eurobuddha.atomix.eth.EthTx.SESSION_CHANGED)).when(eth).withdraw(anyString(), anyString(), any(BooleanSupplier.class));
        Method m = SwapEngine.class.getDeclaredMethod("checkCanCollectEth", EthHtlc.class, EthHtlc.Contract.class, int.class);
        m.setAccessible(true);
        try { m.invoke(engine, eth, c, 100); } catch (InvocationTargetException e) { if (!(e.getCause() instanceof RuntimeException)) throw e; }
        ArgumentCaptor<BooleanSupplier> auth = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(eth).withdraw(eq(c.contractId), eq(SECRET), auth.capture());
        return auth.getValue();
    }
}
