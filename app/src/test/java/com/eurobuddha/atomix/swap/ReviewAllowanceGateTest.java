// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewAllowanceGateTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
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

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Review of 0.2.73, finding 8 (medium; SwapEngine :1170 / :3966): parallel buy parts each ran the allowance state
 * machine. The reviewer's scenario: two parts read allowance zero; one approves MAX and it mines; the other then sends
 * approve(MAX) again, and Tether reverts a non-zero to non-zero approve (gas burnt). One preparation per chain, owner,
 * token and spender now: the part that waited reads the allowance again inside the gate and sends nothing.
 * Real SwapEngine.ensureAllowanceBlocking on two threads; the EthHtlc is a fake Tether.
 */
public class ReviewAllowanceGateTest {
    static final String TOKEN = EthNet.MAINNET.token("USDT").address;
    static final org.web3j.crypto.Credentials KEY = org.web3j.crypto.Credentials.create("01");
    SwapEngine engine; EthRpc rpc;
    /** This wallet's mined nonce, as the RPC reports it. */
    final AtomicInteger mined = new AtomicInteger(), nonceReads = new AtomicInteger();
    /** The approve in flight mines (nonce and allowance move) at this many nonce reads; and the allowance it sets. */
    volatile int mineAt = Integer.MAX_VALUE;
    final AtomicReference<BigInteger> onChain = new AtomicReference<>(BigInteger.ZERO);
    static final BigInteger MAX = BigInteger.TWO.pow(256).subtract(BigInteger.ONE);
    long savedPoll = -1;

    @Before public void setup() throws Exception {
        try { SwapEngine.class.getDeclaredMethod("clearApprovesForTest").invoke(null); } catch (NoSuchMethodException afterThirdReview) { }
        com.eurobuddha.atomix.eth.JournalFixture.install();
        rpc = mock(EthRpc.class);
        doAnswer(i -> {
            if (nonceReads.incrementAndGet() >= mineAt) { mined.set(1); onChain.set(MAX); }
            return "0x" + Integer.toHexString(mined.get());
        }).when(rpc).call(eq("eth_getTransactionCount"), any(JSONArray.class));
        engine = engineOf(rpc);
        try { Field poll = SwapEngine.class.getDeclaredField("allowancePollMs"); savedPoll = poll.getLong(null); poll.setLong(null, 5); }
        catch (NoSuchFieldException before0273review) { /* 5230158 polls every 3 s: the same scenario, only slower */ }
    }
    private static SwapEngine engineOf(EthRpc rpc) {
        EthWallet wallet = mock(EthWallet.class);
        when(wallet.address()).thenReturn(KEY.getAddress());
        SwapEngine e = new SwapEngine(mock(NodeApi.class), mock(MinimaHtlc.class), mock(SwapDb.class), wallet, mock(Handler.class), mock(SwapEngine.Notifier.class));
        e.setNetwork(rpc, EthNet.MAINNET);
        return e;
    }

    /** An approve of {@code amount} for the vault, signed into the durable journal at this wallet's next nonce and
     *  accepted by the network, not mined — what EthHtlc.approve leaves behind. */
    private static void journalApprove(BigInteger amount) throws Exception {
        final int nonce = com.eurobuddha.minimaapi.ethereum.EthereumTransactions.shared().fundingSnapshot(1, KEY.getAddress()).intents.size();
        com.eurobuddha.minimaapi.ethereum.EthereumTransactions.Rpc accepting = new com.eurobuddha.minimaapi.ethereum.EthereumTransactions.Rpc() {
            public BigInteger chain() { return BigInteger.ONE; }
            public BigInteger pending(String a) { return BigInteger.valueOf(nonce); }
            public String broadcast(String raw) { return org.web3j.crypto.Hash.sha3(raw); }
            public JSONObject receipt(String h) { return null; }
            public JSONObject transaction(String h) { return null; }
        };
        com.eurobuddha.minimaapi.ethereum.EthereumTransactions.shared().send(accepting, KEY, 1, TOKEN, EthHtlc.approveData(EthNet.MAINNET.htlc, amount),
                BigInteger.ZERO, EthHtlc.GAS_APPROVE, BigInteger.valueOf(1_000_000_000L), "pending", () -> { });
    }

    /** The buy path's preparation; what it threw (a second approve never mines here, so it times out) is returned, so
     *  the approve count is asserted first. */
    private Throwable invokeQuietly(Method prepare, EthHtlc tether) throws Exception {
        try { prepare.invoke(engine, tether, TOKEN, BigInteger.valueOf(10_000_000)); return null; }
        catch (java.lang.reflect.InvocationTargetException e) { return e.getCause(); }
    }

    @After public void cleanup() throws Exception {
        if (savedPoll >= 0) SwapEngine.class.getDeclaredField("allowancePollMs").setLong(null, savedPoll);
        engine.shutdown();
    }

    @Test public void twoPartsPreparingTheSameAllowanceSendOneApprove() throws Exception {
        final AtomicReference<BigInteger> onChain = new AtomicReference<>(BigInteger.ZERO);
        final AtomicInteger approves = new AtomicInteger(), reverted = new AtomicInteger();
        final CountDownLatch bothRead = new CountDownLatch(2);
        EthHtlc tether = mock(EthHtlc.class);
        when(tether.allowance(anyString())).thenAnswer(i -> {
            BigInteger read = onChain.get();               // the chain as this call sees it
            bothRead.countDown();
            bothRead.await(300, TimeUnit.MILLISECONDS);   // without a gate the two parts read at the same moment
            return read;
        });
        when(tether.approve(anyString(), any())).thenAnswer(i -> {
            approves.incrementAndGet();
            BigInteger v = i.getArgument(1);
            if (v.signum() != 0 && onChain.get().signum() != 0) { reverted.incrementAndGet(); return "0x" + "de".repeat(32); }   // Tether's rule
            onChain.set(v);                       // mines at once
            return "0x" + "ad".repeat(32);
        });
        Method prepare = SwapEngine.class.getDeclaredMethod("ensureAllowanceBlocking", EthHtlc.class, String.class, BigInteger.class);
        prepare.setAccessible(true);
        List<Thread> parts = new ArrayList<>();
        final List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int p = 0; p < 2; p++) {
            Thread t = new Thread(() -> {
                try { prepare.invoke(engine, tether, TOKEN, BigInteger.valueOf(10_000_000)); }
                catch (InvocationTargetException e) { errors.add(e.getCause()); }
                catch (Exception e) { errors.add(e); }
            });
            parts.add(t); t.start();
        }
        for (Thread t : parts) { t.join(10_000); assertFalse("a part is still preparing", t.isAlive()); }
        assertTrue("both parts ready: " + errors, errors.isEmpty());
        assertEquals("no approve reverted", 0, reverted.get());
        assertEquals("one approve between the two parts", 1, approves.get());
    }

    /** Re-review of 0.2.73 (8), the mixed path: the maker's non-blocking path (the service engine) sends approve(MAX) and
     *  releases the gate before it mines; a buy part (the foreground engine) then reads the old allowance. It must wait for
     *  that approve, never send a second (Tether reverts non-zero → non-zero once the first has mined). */
    @Test public void aBuyAfterTheMakersUnminedApproveWaitsForItInsteadOfApprovingAgain() throws Exception {
        final AtomicInteger approves = new AtomicInteger(), reads = new AtomicInteger();
        EthHtlc tether = mock(EthHtlc.class);
        when(tether.allowance(anyString())).thenAnswer(i -> {
            if (approves.get() > 0 && reads.incrementAndGet() > 3) { mined.set(1); onChain.set(MAX); }   // or a few allowance reads later
            return onChain.get();
        });
        when(tether.approve(anyString(), any())).thenAnswer(i -> { approves.incrementAndGet(); journalApprove(i.getArgument(1)); return "0x" + "ad".repeat(32); });
        SwapEngine service = engineOf(rpc);
        try {
            Method maker = SwapEngine.class.getDeclaredMethod("approveIfReady", EthHtlc.class, String.class, BigInteger.class);
            maker.setAccessible(true);
            assertFalse("the maker sent its approve and defers", (Boolean) maker.invoke(service, tether, TOKEN, BigInteger.valueOf(10_000_000)));
            assertEquals(1, approves.get());
            mineAt = nonceReads.get() + 3;   // it mines a little later
            Method prepare = SwapEngine.class.getDeclaredMethod("ensureAllowanceBlocking", EthHtlc.class, String.class, BigInteger.class);
            prepare.setAccessible(true);
            Throwable failed = invokeQuietly(prepare, tether);
            assertEquals("one approve between the two paths and engines", 1, approves.get());
            assertNull(failed);
        } finally { service.shutdown(); }
    }

    /** Third review of 0.2.73 (F7, medium): the approve's coordination lived five minutes in memory. After a restart (or
     *  those five minutes) a buy read allowance zero while the earlier approve was still mining, and approved again —
     *  Tether reverts the second once the first mines. The journal says the approve is still mining: the buy waits for it
     *  and sends nothing. */
    @Test public void aBuyAfterARestartWaitsForTheJournaledApproveInsteadOfApprovingAgain() throws Exception {
        journalApprove(MAX);   // sent before the restart, not mined
        mineAt = 3;            // it mines a little later
        final AtomicInteger approves = new AtomicInteger();
        EthHtlc tether = mock(EthHtlc.class);
        when(tether.allowance(anyString())).thenAnswer(i -> onChain.get());
        when(tether.approve(anyString(), any())).thenAnswer(i -> { approves.incrementAndGet(); return "0x" + "ad".repeat(32); });
        Method prepare = SwapEngine.class.getDeclaredMethod("ensureAllowanceBlocking", EthHtlc.class, String.class, BigInteger.class);
        prepare.setAccessible(true);
        Throwable failed = invokeQuietly(prepare, tether);
        assertEquals("no second approve", 0, approves.get());
        assertNull(failed);
    }

    /** F7, the maker's path after a restart: the journaled approve is still mining, the allowance reads zero. The cycle
     *  waits (a later poll answers); it sends nothing. Once it mined, the allowance is read and the lock may go. */
    @Test public void aMakerAfterARestartWaitsForTheJournaledApprove() throws Exception {
        journalApprove(MAX);
        final AtomicInteger approves = new AtomicInteger();
        EthHtlc tether = mock(EthHtlc.class);
        when(tether.allowance(anyString())).thenAnswer(i -> onChain.get());
        when(tether.approve(anyString(), any())).thenAnswer(i -> { approves.incrementAndGet(); return "0x" + "ad".repeat(32); });
        Method maker = SwapEngine.class.getDeclaredMethod("approveIfReady", EthHtlc.class, String.class, BigInteger.class);
        maker.setAccessible(true);
        assertFalse((Boolean) maker.invoke(engine, tether, TOKEN, BigInteger.valueOf(10_000_000)));
        assertEquals("never a second approve while the first mines", 0, approves.get());
        onChain.set(MAX); mined.set(1);
        assertTrue("mined: the allowance is there", (Boolean) maker.invoke(engine, tether, TOKEN, BigInteger.valueOf(10_000_000)));
        assertEquals(0, approves.get());
    }
}
