// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewMakerReplayTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.os.Handler;

import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.EthHtlc;
import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthTx;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.atomix.eth.JournalFixture;
import com.eurobuddha.comms.NodeApi;
import com.eurobuddha.minimaapi.ethereum.EthereumTransactions;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;
import org.web3j.crypto.Credentials;

import java.io.IOException;
import java.lang.reflect.Method;
import java.math.BigInteger;

/**
 * Review of 0.2.73, finding 4 (medium; SwapEngine :2767 / :2809): the maker's USDT funding check counted a retry's own
 * journaled debit against it. The reviewer's scenario: the maker holds exactly the 3 USDT of a lock whose broadcast
 * outcome is unknown (journaled, not on chain). Available reads 3 - 3 = 0, so every retry stopped before newContract()
 * could replay those bytes. Real durable journal (JournalFixture), real EthHtlc encoding, real balance arithmetic.
 */
public class ReviewMakerReplayTest {
    static final String HASH = "0x" + "44".repeat(32), PEER = "0x" + "12".repeat(20), COIN = "0x" + "C0".repeat(32);
    static final Credentials KEY = Credentials.create("01");
    static final BigInteger THREE_USDT = BigInteger.valueOf(3_000_000);
    SwapEngine engine; SwapDb db; EthRpc rpc; EthWallet engineWallet; long now;

    @Before public void setup() throws Exception {
        JournalFixture.install();
        now = System.currentTimeMillis() / 1000;
        db = mock(SwapDb.class); rpc = mock(EthRpc.class);
        EthWallet wallet = engineWallet = mock(EthWallet.class);
        when(wallet.creds()).thenReturn(KEY); when(wallet.address()).thenReturn(KEY.getAddress());
        when(wallet.ethBalanceWei(rpc)).thenReturn(BigInteger.TEN.pow(18));
        when(rpc.latestBlockTimestamp()).thenReturn(now);
        when(rpc.callStr(eq("eth_gasPrice"), any())).thenReturn("0x3b9aca00");
        when(rpc.baseFeePerGasOrZero()).thenReturn(BigInteger.ZERO);
        // the balance reads: chain 1, one block, nothing mined from this account yet, 3 USDT held
        JSONObject block = new JSONObject().put("number", "0x10").put("hash", "0x" + "ab".repeat(32));
        doReturn("0x1").when(rpc).call(eq("eth_chainId"), any(JSONArray.class));
        doReturn(block).when(rpc).call(eq("eth_getBlockByNumber"), any(JSONArray.class));
        doReturn("0x0").when(rpc).call(eq("eth_getTransactionCount"), any(JSONArray.class));
        doReturn(String.format("0x%064x", THREE_USDT)).when(rpc).call(eq("eth_call"), any(JSONArray.class));
        MinimaHtlc minima = mock(MinimaHtlc.class);
        doAnswer(i -> { ((MinimaHtlc.BlockCb) i.getArgument(0)).ok(100); return null; }).when(minima).currentBlock(any());
        doAnswer(i -> { ((java.util.function.Consumer<JSONArray>) i.getArgument(3)).accept(new JSONArray().put(new JSONObject().put("coinid", COIN))); return null; })
                .when(minima).scanHtlcByHash(anyString(), anyInt(), anyInt(), any(), any());
        engine = new SwapEngine(mock(NodeApi.class), minima, db, wallet, mock(Handler.class), mock(SwapEngine.Notifier.class));
        engine.setNetwork(rpc, EthNet.MAINNET); engine.setMyMinimaPk("0xaaaa");
        SwapDb.Swap saved = new SwapDb.Swap(); saved.myTimelock = now + 1200; saved.myLegIsMinima = false;
        when(db.getSwap(HASH)).thenReturn(saved);
    }
    @After public void cleanup() { engine.shutdown(); }

    /** The first attempt: signed and journaled as lock:HASH; its broadcast got no answer (Uncertain). */
    private void journalAnUnclearLock() throws Exception {
        String data;
        try (MockedStatic<EthTx> tx = mockStatic(EthTx.class, i -> i.getArgument(4))) {
            data = new EthHtlc(mock(EthRpc.class), KEY, EthNet.MAINNET).newContract("0xaaaa", PEER, HASH,
                    BigInteger.valueOf(now + 1200), EthNet.MAINNET.token("USDT").address, THREE_USDT, BigInteger.ONE, false);
        }
        EthereumTransactions.Rpc lost = new EthereumTransactions.Rpc() {
            public BigInteger chain() { return BigInteger.ONE; }
            public BigInteger pending(String a) { return BigInteger.ZERO; }
            public String broadcast(String raw) throws IOException { throw new IOException("connection reset: the acknowledgement was lost"); }
            public JSONObject receipt(String h) { return null; }
            public JSONObject transaction(String h) { return null; }
        };
        try { EthereumTransactions.shared().send(lost, KEY, 1, EthNet.MAINNET.htlc, data, BigInteger.ZERO, BigInteger.valueOf(400_000),
                BigInteger.valueOf(1_000_000_000L), "lock:" + HASH, () -> { }); fail("an unclear broadcast"); }
        catch (Exception unclear) { /* Uncertain: the row stays, signed */ }
        assertEquals("the signed lock is journaled", 1, EthereumTransactions.shared().fundingSnapshot(1, KEY.getAddress()).intents.size());
    }

    private void answer() throws Exception {
        JSONObject coin = new JSONObject().put("coinid", COIN).put("amount", "2")
                .put("state", new JSONObject().put("1", "3").put("3", "1000").put("6", PEER));
        Method m = SwapEngine.class.getDeclaredMethod("lockEthCounterLeg", JSONObject.class, String.class, String.class,
                TradingContext.class, java.util.function.BooleanSupplier.class);
        m.setAccessible(true);
        m.invoke(engine, coin, HASH, EthNet.MAINNET.token("USDT").address, TradingContext.MINIMA, (java.util.function.BooleanSupplier) () -> true);
    }

    @Test public void aRetryOfAJournaledLockIsNotStoppedByItsOwnReservation() throws Exception {
        journalAnUnclearLock();
        try (MockedConstruction<EthHtlc> h = mockConstruction(EthHtlc.class, (eth, c) -> when(eth.allowance(anyString())).thenReturn(BigInteger.TEN.pow(18)))) {
            answer();
            boolean replayed = false;
            for (EthHtlc e : h.constructed())
                try { verify(e).newContract(anyString(), anyString(), eq(HASH), any(), anyString(), eq(THREE_USDT), any(), anyBoolean()); replayed = true; }
                catch (Throwable notThisOne) { /* the allowance client */ }
            assertTrue("the retry reached newContract (which replays the journaled bytes)", replayed);
            verify(db, never()).logEvent(eq(MinimaHtlc.normKey(HASH)), eq(SwapDb.EV_DECLINED), anyString(), anyString(), anyString());
        }
    }

    /** Re-review of 0.2.73 (N2): the first attempt mined REVERTED; the retry's second attempt (next nonce) lost its
     *  acknowledgement. The maker holds exactly its 3 USDT. The journal's oldest row said REVERTED, so the replay bypass
     *  missed the second attempt's own reservation and every later retry was declined again. */
    @Test public void aRetryAfterARevertedAttemptStillReplaysWithExactlyEnoughUsdt() throws Exception {
        String data;
        try (MockedStatic<EthTx> tx = mockStatic(EthTx.class, i -> i.getArgument(4))) {
            data = new EthHtlc(mock(EthRpc.class), KEY, EthNet.MAINNET).newContract("0xaaaa", PEER, HASH,
                    BigInteger.valueOf(now + 1200), EthNet.MAINNET.token("USDT").address, THREE_USDT, BigInteger.ONE, false);
        }
        final java.util.Map<String, JSONObject> receipts = new java.util.HashMap<>();
        final BigInteger[] pending = {BigInteger.ZERO};
        final boolean[] lose = {false};
        EthereumTransactions.Rpc chain = new EthereumTransactions.Rpc() {
            public BigInteger chain() { return BigInteger.ONE; }
            public BigInteger pending(String a) { return pending[0]; }
            public String broadcast(String raw) throws IOException {
                String hash = org.web3j.crypto.Hash.sha3(raw);
                if (lose[0]) throw new IOException("connection reset: the acknowledgement was lost");
                // mined at once, REVERTED
                try {
                    receipts.put(hash, new JSONObject().put("transactionHash", hash).put("from", KEY.getAddress()).put("to", EthNet.MAINNET.htlc)
                            .put("blockHash", "0x" + "ab".repeat(32)).put("blockNumber", "0x64").put("status", "0x0"));
                } catch (org.json.JSONException e) { throw new IOException(e); }
                pending[0] = pending[0].add(BigInteger.ONE);
                return hash;
            }
            public JSONObject receipt(String h) { return receipts.get(h); }
            public JSONObject transaction(String h) { return null; }
        };
        EthereumTransactions.shared().send(chain, KEY, 1, EthNet.MAINNET.htlc, data, BigInteger.ZERO, BigInteger.valueOf(400_000),
                BigInteger.valueOf(1_000_000_000L), "lock:" + HASH, () -> { });
        lose[0] = true;
        try { EthereumTransactions.shared().send(chain, KEY, 1, EthNet.MAINNET.htlc, data, BigInteger.ZERO, BigInteger.valueOf(400_000),
                BigInteger.valueOf(1_000_000_000L), "lock:" + HASH, () -> { }); fail("an unclear broadcast"); }
        catch (Exception unclear) { /* Uncertain: the second attempt stays, signed */ }
        assertEquals(java.util.Arrays.asList("REVERTED", "POSTING"), EthereumTransactions.shared().phases(1, KEY.getAddress(), "lock:" + HASH));
        doReturn("0x1").when(rpc).call(eq("eth_getTransactionCount"), any(JSONArray.class));   // the reverted attempt used nonce 0
        try (MockedConstruction<EthHtlc> h = mockConstruction(EthHtlc.class, (eth, c) -> when(eth.allowance(anyString())).thenReturn(BigInteger.TEN.pow(18)))) {
            answer();
            boolean replayed = false;
            for (EthHtlc e : h.constructed())
                try { verify(e).newContract(anyString(), anyString(), eq(HASH), any(), anyString(), eq(THREE_USDT), any(), anyBoolean()); replayed = true; }
                catch (Throwable notThisOne) { /* the allowance client */ }
            assertTrue("the retry reached newContract (which replays the second attempt's bytes)", replayed);
        }
    }

    /** Third review of 0.2.73 (F5, medium): the new-liability gas check took the saved lock's gas off the balance and then
     *  asked for a whole new lock's gas, before seeing it was a replay. A maker with exactly the ETH for its journaled lock
     *  never replayed it. The replay is detected first and needs only the gas of the transaction it already is. */
    @Test public void aReplayWithExactlyTheEthForItsOwnLockStillReplays() throws Exception {
        journalAnUnclearLock();
        when(engineWallet.ethBalanceWei(rpc)).thenReturn(com.eurobuddha.atomix.eth.EthSend.gasReserveWei(BigInteger.valueOf(1_000_000_000L), BigInteger.ZERO, EthHtlc.GAS_LOCK));
        try (MockedConstruction<EthHtlc> h = mockConstruction(EthHtlc.class, (eth, c) -> when(eth.allowance(anyString())).thenReturn(BigInteger.TEN.pow(18)))) {
            answer();
            boolean replayed = false;
            for (EthHtlc e : h.constructed())
                try { verify(e).newContract(anyString(), anyString(), eq(HASH), any(), anyString(), eq(THREE_USDT), any(), anyBoolean()); replayed = true; }
                catch (Throwable notThisOne) { /* the allowance client */ }
            assertTrue("the replay reached newContract on exactly the ETH for itself", replayed);
        }
    }

    /** Unchanged: a NEW lock (nothing journaled) is still checked against the USDT available. */
    @Test public void aNewLockStillNeedsTheUsdt() throws Exception {
        doReturn(String.format("0x%064x", THREE_USDT.subtract(BigInteger.ONE))).when(rpc).call(eq("eth_call"), any(JSONArray.class));
        try (MockedConstruction<EthHtlc> h = mockConstruction(EthHtlc.class, (eth, c) -> when(eth.allowance(anyString())).thenReturn(BigInteger.TEN.pow(18)))) {
            answer();
            for (EthHtlc e : h.constructed()) verify(e, never()).newContract(any(), any(), any(), any(), any(), any(), any(), anyBoolean());
        }
    }
}
