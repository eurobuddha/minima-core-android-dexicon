// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewRevealAmbiguousTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.os.Handler;

import com.eurobuddha.atomix.eth.EthHtlc;
import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.atomix.eth.JournalFixture;
import com.eurobuddha.comms.NodeApi;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.invocation.Invocation;
import org.web3j.crypto.Credentials;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;

/**
 * Review of 0.2.73, finding 3 (high, pre-existing; SwapEngine :3077 / :2587 / :3482): an ambiguous reveal — a withdraw
 * whose acknowledgement was lost, a claim post with no clear answer — left the secret classed as private, and the retry
 * under the reveal margin was blocked. The second round marked any reveal that MAY have left as out; the third review
 * (F2) showed that lets a retry skip the margin on a first reveal nobody received. The rule now: a retry passes the margin
 * unless the chain or a mempool shows the secret is actually out — an RPC accepted the withdraw, or now returns it by hash.
 * An attempt that merely may have left only sends the retry down the released (0.2.72) path (F1).
 *
 * Real SwapEngine, real EthHtlc and the real durable journal (JournalFixture); the RPC drops the acknowledgement.
 */
public class ReviewRevealAmbiguousTest {
    static final String HASH = "0x" + "44".repeat(32), SECRET = "0x" + "33".repeat(32);
    static final Credentials KEY = Credentials.create("01");
    SwapEngine engine; SwapDb db; EthRpc rpc; MinimaHtlc minima; SwapDb.Swap sw;
    final long now = System.currentTimeMillis() / 1000;

    @Before public void setUp() throws Exception {
        SwapEngine.clearRetryMarkersForTest();
        JournalFixture.install();
        EthWallet wallet = mock(EthWallet.class);
        when(wallet.address()).thenReturn(KEY.getAddress());
        when(wallet.creds()).thenReturn(KEY);
        db = mock(SwapDb.class);
        minima = mock(MinimaHtlc.class);
        rpc = mock(EthRpc.class);
        JournalFixture.wire(rpc);
        when(rpc.callStr(eq("eth_gasPrice"), any())).thenReturn("0x3b9aca00");
        when(rpc.baseFeePerGasOrZero()).thenReturn(BigInteger.ZERO);
        when(rpc.latestBlockTimestamp()).thenReturn(now);
        when(rpc.getTransactionCount(anyString())).thenReturn(BigInteger.valueOf(4));
        doThrow(new IOException("connection reset: the acknowledgement was lost")).when(rpc).sendRawTransaction(anyString());
        engine = new SwapEngine(mock(NodeApi.class), minima, db, wallet, mock(Handler.class), mock(SwapEngine.Notifier.class));
        engine.setNetwork(rpc, EthNet.MAINNET);
        engine.setMyMinimaPk("0xAAAA");
        sw = new SwapDb.Swap(); sw.hash = HASH; sw.status = SwapDb.ST_LOCKED; sw.role = "INITIATOR";
        dbAnswers();
    }

    /** The swap row and secret, and an event log the engine reads back (a real SwapDb's hasEvent sees its logEvent). */
    private void dbAnswers() {
        when(db.getSwap(HASH)).thenReturn(sw);
        when(db.getSecret(HASH)).thenReturn(SECRET);
        final java.util.Set<String> logged = new java.util.HashSet<>();
        doAnswer(i -> logged.add(i.getArgument(0) + "|" + i.getArgument(1))).when(db).logEvent(anyString(), anyString(), anyString(), anyString(), anyString());
        when(db.hasEvent(anyString(), anyString())).thenAnswer(i -> logged.contains(i.getArgument(0) + "|" + i.getArgument(1)));
    }

    @After public void tearDown() { SwapEngine.clearRetryMarkersForTest(); engine.shutdown(); }

    private EthHtlc.Contract contract(long timelock) {
        EthHtlc.Contract c = new EthHtlc.Contract();
        c.contractId = EthHtlc.contractId(HASH); c.owner = "0x" + "11".repeat(20); c.receiver = KEY.getAddress();
        c.tokenContract = EthNet.MAINNET.token("USDT").address; c.hashlock = HASH;
        c.amount = BigInteger.valueOf(1_000_000); c.requestAmount = BigInteger.TEN; c.timelock = timelock;
        return c;
    }

    /** checkCanCollectEth with a real EthHtlc whose contract reads and second-endpoint reads agree. */
    private void collect(EthHtlc.Contract c) throws Exception {
        EthHtlc eth = spy(new EthHtlc(rpc, KEY, EthNet.MAINNET));
        doReturn(true).when(eth).canCollect(anyString());
        doReturn(c).when(eth).getContractOn(anyString(), anyString());
        Method m = SwapEngine.class.getDeclaredMethod("checkCanCollectEth", EthHtlc.class, EthHtlc.Contract.class, int.class);
        m.setAccessible(true);
        try { m.invoke(engine, eth, c, 100); }
        catch (InvocationTargetException e) { if (!(e.getCause() instanceof RuntimeException)) throw e; }
    }

    private void secretOutMarked(boolean expected) {
        if (expected) verify(db).logEvent(HASH, SwapDb.EV_SECRET_OUT, "", "", "");
        else verify(db, never()).logEvent(eq(HASH), eq(SwapDb.EV_SECRET_OUT), anyString(), anyString(), anyString());
    }

    /** The withdraw entered broadcast and its acknowledgement was lost (Uncertain); no RPC knows it. Nothing shows the
     *  secret out yet. */
    @Test public void aWithdrawWhoseAcknowledgementWasLostIsNotOutUntilAMempoolShowsIt() throws Exception {
        collect(contract(now + 7200));
        verify(rpc, atLeastOnce()).sendRawTransaction(anyString());
        secretOutMarked(false);
    }

    /** Third review, F2: later, under the reveal margin, a retry of that attempt — which nobody may have received — is
     *  held back by the margin like a first reveal. */
    @Test public void aWithdrawNoMempoolShowsIsNotRetriedInsideTheMargin() throws Exception {
        collect(contract(now + 7200));                         // attempt 1: unclear, journaled
        reset(db);
        dbAnswers();
        SwapEngine.clearRetryMarkersForTest();
        clearInvocations(rpc);
        collect(contract(now + SwapEngine.REVEAL_MIN_SECS - 60));   // now only 9 minutes are left
        verify(rpc, never()).sendRawTransaction(anyString());
        secretOutMarked(false);
    }

    /** …but once the RPC returns that exact signed withdraw by its hash (mempool or chain), the secret IS out: the retry
     *  under the margin goes out again (the saved bytes, nothing new in front of them). */
    @Test public void aWithdrawTheMempoolShowsIsRetriedEvenInsideTheMargin() throws Exception {
        collect(contract(now + 7200));
        String raw = null;
        for (Invocation i : mockingDetails(rpc).getInvocations())
            if (i.getMethod().getName().equals("sendRawTransaction")) raw = (String) i.getArguments()[0];
        JournalFixture.accept(raw);                            // a mempool has it after all
        reset(db);
        dbAnswers();
        SwapEngine.clearRetryMarkersForTest();
        clearInvocations(rpc);
        collect(contract(now + SwapEngine.REVEAL_MIN_SECS - 60));
        secretOutMarked(true);
        verify(rpc, atLeastOnce()).sendRawTransaction(anyString());   // the saved bytes went out again
    }

    /** A withdraw the journal never broadcast (refused before signing) leaves the secret private. */
    @Test public void aWithdrawThatNeverReachedTheWireLeavesTheSecretPrivate() throws Exception {
        when(rpc.getTransactionCount(anyString())).thenThrow(new IOException("endpoint down"));
        collect(contract(now + 7200));
        verify(rpc, never()).sendRawTransaction(anyString());
        secretOutMarked(false);
    }

    private MinimaHtlc.PostCb claimCallback() {
        for (Invocation i : mockingDetails(minima).getInvocations())
            if (i.getMethod().getName().equals("claim")) return (MinimaHtlc.PostCb) i.getArguments()[i.getArguments().length - 1];
        throw new AssertionError("no claim");
    }
    private static JSONObject coin(int timelock) throws Exception {
        return new JSONObject().put("coinid", "0x" + "c1".repeat(32)).put("tokenid", MinimaHtlc.USDT_TOKENID).put("tokenamount", "4.95")
                .put("state", new JSONObject().put("0", "0x0B0B").put("1", "1").put("2", "[minima]").put("6", "0x01")
                        .put("3", String.valueOf(timelock)).put("4", "0xAAAA").put("5", HASH));
    }

    /** The Minima twin (third review, F2): a claim post with no clear answer is not a secret the node accepted — it stays
     *  under the margin (only an accepted post, or the coin spent, shows it out). */
    @Test public void aClaimPostWithNoClearAnswerDoesNotLiftTheMargin() throws Exception {
        when(db.getRequest(HASH)).thenReturn(new String[]{"4.95", "minima"});
        sw.buyToken = "mxUSDT";
        engine.checkCanSwapCoin(coin(100 + SwapEngine.CP_BLOCKS), 100);
        claimCallback().err("POSTED:txnpost: no reply within 120 s");
        secretOutMarked(false);
    }

    @Test public void aClaimRefusedBeforePostingLeavesTheSecretPrivate() throws Exception {
        when(db.getRequest(HASH)).thenReturn(new String[]{"4.95", "minima"});
        sw.buyToken = "mxUSDT";
        engine.checkCanSwapCoin(coin(100 + SwapEngine.CP_BLOCKS), 100);
        claimCallback().err("txncheck: the node did not validate the complete transaction and signatures. Nothing was posted.");
        secretOutMarked(false);
    }

    /** MinimaHtlc tags a claim post that got no clear answer "POSTED:" (a build failure before it is not). */
    @Test public void theClaimTagsAPostWithNoClearAnswer() throws Exception {
        com.eurobuddha.comms.SignGate.resetForTest();
        NodeApi node = mock(NodeApi.class);
        doAnswer(inv -> {
            String command = inv.getArgument(0); NodeApi.Cb cb = inv.getArgument(1);
            if (command.startsWith("txnpost ")) { cb.onError("no reply within 120 s"); return null; }
            JSONObject ok = new JSONObject().put("status", true).put("response", new JSONObject().put("txpowid", "0x" + "ab".repeat(32))
                    .put("miniaddress", "MxMYADDR").put("publickey", "0x0BC0FFEE")
                    .put("valid", new JSONObject().put("basic", true).put("mmrproofs", true).put("scripts", 1))
                    .put("validamounts", true).put("allsignaturesvalid", true).put("validtransaction", true));
            cb.onResult(ok);
            return null;
        }).when(node).cmd(anyString(), any(NodeApi.Cb.class));
        MinimaHtlc htlc = new MinimaHtlc(node);
        htlc.setup("MxMYADDR", "0x0BC0FFEE", new MinimaHtlc.SetupCb() {
            @Override public void ok(String a, String p) { }
            @Override public void err(String m) { throw new AssertionError(m); }
        });
        final String[] err = {null};
        htlc.claim(new JSONObject().put("coinid", "0xC1").put("tokenid", MinimaHtlc.USDT_TOKENID).put("tokenamount", "1")
                .put("state", new JSONObject().put("0", "0x0BC0FFEE").put("4", "0x0BC0FFEE")), "0xAB", "0xCD", new MinimaHtlc.PostCb() {
            public void ok(String id) { throw new AssertionError("posted"); }
            public void err(String m) { err[0] = m; }
        });
        assertEquals("POSTED:no reply within 120 s", err[0]);
    }
}
