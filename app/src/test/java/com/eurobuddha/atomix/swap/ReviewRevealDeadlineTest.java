// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewRevealDeadlineTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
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
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Review of 0.2.73, finding 2 (high; SwapEngine :2557 / :3042, MinimaHtlc :779): the reveal margins were checked before
 * the signing and RPC queues, and nothing re-checked them at submission. A claim that passed with 12 blocks left could
 * post its secret after the refund window opened. Now each reveal carries a deadline guard that the submission itself
 * checks: the Minima claim's every command (at a tip read inside the signing queue), the Ethereum withdraw's journal
 * (before signing and before broadcast, at chain time read then). Re-review cases: ReviewRevealRecoveryTest.
 */
public class ReviewRevealDeadlineTest {
    static final String HASH = "0x" + "44".repeat(32), SECRET = "0x" + "33".repeat(32);
    SwapEngine engine; SwapDb db; EthRpc rpc; MinimaHtlc minima; SwapDb.Swap sw;
    final long[] mono = {1_000_000};
    final long now = System.currentTimeMillis() / 1000;

    @Before public void setUp() throws Exception {
        SwapEngine.clearRetryMarkersForTest();
        com.eurobuddha.atomix.eth.JournalFixture.install();
        SwapEngine.monoClock = () -> mono[0];
        EthWallet wallet = mock(EthWallet.class);
        when(wallet.address()).thenReturn("0x" + "12".repeat(20));
        when(wallet.creds()).thenReturn(Credentials.create("01"));
        when(wallet.ethBalanceWei(any())).thenReturn(BigInteger.TEN.pow(18));
        db = mock(SwapDb.class); minima = mock(MinimaHtlc.class); rpc = mock(EthRpc.class);
        when(rpc.callStr(eq("eth_gasPrice"), any())).thenReturn("0x3b9aca00");
        when(rpc.baseFeePerGasOrZero()).thenReturn(BigInteger.ZERO);
        when(rpc.latestBlockTimestamp()).thenReturn(now);
        engine = new SwapEngine(mock(NodeApi.class), minima, db, wallet, mock(Handler.class), mock(SwapEngine.Notifier.class));
        engine.setNetwork(rpc, EthNet.MAINNET);
        engine.setMyMinimaPk("0xAAAA");
        sw = new SwapDb.Swap(); sw.hash = HASH; sw.status = SwapDb.ST_LOCKED; sw.role = "INITIATOR"; sw.buyToken = "mxUSDT";
        when(db.getSwap(HASH)).thenReturn(sw);
        when(db.getSecret(HASH)).thenReturn(SECRET);
        when(db.getRequest(HASH)).thenReturn(new String[]{"4.95", "minima"});
    }
    @After public void tearDown() {
        SwapEngine.monoClock = () -> System.nanoTime() / 1_000_000L;
        SwapEngine.clearRetryMarkersForTest(); engine.shutdown();
    }

    private static JSONObject coin(int timelock) throws Exception {
        return new JSONObject().put("coinid", "0x" + "c1".repeat(32)).put("tokenid", MinimaHtlc.USDT_TOKENID).put("tokenamount", "4.95")
                .put("state", new JSONObject().put("0", "0x0B0B").put("1", "1").put("2", "[minima]").put("6", "0x01")
                        .put("3", String.valueOf(timelock)).put("4", "0xAAAA").put("5", HASH));
    }

    private MinimaHtlc.RevealGuard claimGuard() {
        ArgumentCaptor<MinimaHtlc.RevealGuard> guard = ArgumentCaptor.forClass(MinimaHtlc.RevealGuard.class);
        verify(minima).claim(any(), eq(HASH), eq(SECRET), guard.capture(), any());
        return guard.getValue();
    }

    /** The reviewer's scenario: the claim passes with 20 blocks left at tip 100, then waits behind signing work. At the tip
     *  it reads inside the queue, aged a block per 25 s (half the nominal time: fast blocks), it may post while 12 are
     *  left, never after. */
    @Test public void aClaimThatWaitedPastTheMarginIsNotPosted() throws Exception {
        try { engine.checkCanSwapCoin(coin(120), 100); } catch (RuntimeException androidLog) { }
        MinimaHtlc.RevealGuard g = claimGuard();
        assertTrue("20 blocks left", g.mayReveal(100, 0));
        assertTrue("12 left at the earliest", g.mayReveal(100, 8 * SwapEngine.REVEAL_FAST_BLOCK_MS));
        assertFalse("11 may be left: the post must not go out", g.mayReveal(100, 9 * SwapEngine.REVEAL_FAST_BLOCK_MS));
        assertTrue("a fresh read at 108: 12 left", g.mayReveal(108, 0));
        assertFalse("a fresh read at 109: 11 left", g.mayReveal(109, 0));
    }

    /** A responder's secret is already public: its claim is never held back — the released claim, with no reveal guard
     *  in front of it at all (third review of 0.2.73, F1). */
    @Test public void aResponderClaimIsNeverHeldBack() throws Exception {
        sw.role = "RESPONDER";
        try { engine.checkCanSwapCoin(coin(101), 100); } catch (RuntimeException androidLog) { }
        verify(minima).claim(any(), eq(HASH), eq(SECRET), any(MinimaHtlc.PostCb.class));
        verify(minima, never()).claim(any(), anyString(), anyString(), any(MinimaHtlc.RevealGuard.class), any());
    }

    /** MinimaHtlc: a claim whose guard lapsed is never posted; its transaction is deleted, and the error says nothing went
     *  out (so the secret stays private and a later retry is still guarded). */
    @Test public void aLapsedClaimAuthorizationPostsNothingAndDeletesTheTransaction() throws Exception {
        com.eurobuddha.comms.SignGate.resetForTest();
        NodeApi node = mock(NodeApi.class);
        List<String> sent = new ArrayList<>();
        org.mockito.stubbing.Answer<Object> reply = inv -> {
            String command = inv.getArgument(0);
            NodeApi.Cb cb = inv.getArgument(inv.getArguments().length - 1);
            if (inv.getArguments().length == 3 && !((BooleanSupplier) inv.getArgument(1)).getAsBoolean()) {
                cb.onError(NodeApi.ERR_COMMAND_CHANGED); return null;   // NodeApi's check on dispatch
            }
            sent.add(command);
            cb.onResult(new JSONObject().put("status", true).put("response", new JSONObject().put("txpowid", "0x" + "ab".repeat(32))
                    .put("block", "100").put("miniaddress", "MxMYADDR").put("publickey", "0x0BC0FFEE")
                    .put("valid", new JSONObject().put("basic", true).put("mmrproofs", true).put("scripts", 1))
                    .put("validamounts", true).put("allsignaturesvalid", true).put("validtransaction", true)));
            return null;
        };
        doAnswer(reply).when(node).cmd(anyString(), any(NodeApi.Cb.class));
        doAnswer(reply).when(node).cmd(anyString(), any(BooleanSupplier.class), any(NodeApi.Cb.class));
        MinimaHtlc htlc = new MinimaHtlc(node);
        htlc.setup("MxMYADDR", "0x0BC0FFEE", new MinimaHtlc.SetupCb() {
            @Override public void ok(String a, String p) { }
            @Override public void err(String m) { throw new AssertionError(m); }
        });
        sent.clear();
        final String[] err = {null};
        htlc.claim(new JSONObject().put("coinid", "0xC1").put("tokenid", MinimaHtlc.USDT_TOKENID).put("tokenamount", "1")
                        .put("state", new JSONObject().put("0", "0x0BC0FFEE").put("4", "0x0BC0FFEE")), "0xAB", "0xCD",
                new MinimaHtlc.RevealGuard() {   // lapses once validated
                    public boolean mayReveal(int tip, long ms) { return sent.stream().noneMatch(c -> c.startsWith("txncheck ")); }
                    public boolean revealing() { throw new AssertionError("a refused post is not a reveal"); }
                },
                new MinimaHtlc.PostCb() {
                    public void ok(String id) { throw new AssertionError("posted after its window"); }
                    public void err(String m) { err[0] = m; }
                });
        assertFalse("no txnpost", sent.stream().anyMatch(c -> c.startsWith("txnpost ")));
        assertTrue("the built transaction is deleted: " + sent, sent.stream().anyMatch(c -> c.startsWith("txndelete ")));
        assertEquals(NodeApi.ERR_COMMAND_CHANGED, err[0]);
    }

    private EthHtlc.Contract contract(long timelock) {
        EthHtlc.Contract c = new EthHtlc.Contract();
        c.contractId = EthHtlc.contractId(HASH); c.owner = "0x" + "11".repeat(20); c.receiver = "0x" + "12".repeat(20);
        c.tokenContract = EthNet.MAINNET.token("USDT").address; c.hashlock = HASH;
        c.amount = BigInteger.valueOf(1_000_000); c.requestAmount = BigInteger.TEN; c.timelock = timelock;
        return c;
    }

    /** The Ethereum twin: the withdraw passes with 700 s left, then waits in the account's journal queue. Its
     *  authorization, which the journal checks before signing and before broadcast, lapses at 600 s left. */
    @Test public void aWithdrawThatWaitedPastTheWindowIsNotSigned() throws Exception {
        when(db.getRequest(HASH)).thenReturn(null);   // the amounts check is not what this is about
        EthHtlc eth = mock(EthHtlc.class);
        EthHtlc.Contract c = contract(now + 700);
        when(eth.canCollect(anyString())).thenReturn(true);
        when(eth.getContractOn(anyString(), anyString())).thenReturn(c);
        Method m = SwapEngine.class.getDeclaredMethod("checkCanCollectEth", EthHtlc.class, EthHtlc.Contract.class, int.class);
        m.setAccessible(true);
        try { m.invoke(engine, eth, c, 100); } catch (InvocationTargetException e) { if (!(e.getCause() instanceof RuntimeException)) throw e; }
        ArgumentCaptor<BooleanSupplier> auth = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(eth).withdraw(eq(c.contractId), eq(SECRET), auth.capture());
        assertTrue(auth.getValue().getAsBoolean());
        when(rpc.latestBlockTimestamp()).thenReturn(now + 100);
        assertTrue("600 s left", auth.getValue().getAsBoolean());
        when(rpc.latestBlockTimestamp()).thenReturn(now + 101);
        assertFalse("599 s left: not signed, not broadcast", auth.getValue().getAsBoolean());
    }
}
