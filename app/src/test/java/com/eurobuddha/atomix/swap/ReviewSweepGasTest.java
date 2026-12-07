// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewSweepGasTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.os.Handler;

import com.eurobuddha.atomix.eth.EthHtlc;
import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthSend;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.atomix.eth.JournalFixture;
import com.eurobuddha.comms.NodeApi;
import com.eurobuddha.minimaapi.ethereum.EthereumTransactions;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.web3j.crypto.Credentials;

import java.math.BigInteger;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Review of 0.2.73, finding 6 (medium; SwapEngine :1524 / :1561): the sweep's one gas check used the latest ETH balance
 * and reserved one future withdraw per open swap, but not the gas of a transaction already signed and in flight. The
 * reviewer's scenario: at 1 gwei the balance just covers four sell parts plus the open swap's withdraw; that swap's lock
 * (250,000 gas) is still unmined and will take its gas from the same balance. All four parts still started.
 * Real SwapEngine.sweepGas, real durable journal (JournalFixture), real gas arithmetic.
 */
public class ReviewSweepGasTest {
    static final Credentials KEY = Credentials.create("01");
    static final BigInteger GWEI = BigInteger.valueOf(1_000_000_000L);
    SwapEngine engine; EthRpc rpc; EthWallet wallet; SwapDb db;

    final java.util.List<SwapDb.Swap> openSwaps = new java.util.ArrayList<>();

    @Before public void setup() throws Exception {
        JournalFixture.install();
        SwapEngine.clearSweepGasForTest();
        rpc = mock(EthRpc.class); wallet = mock(EthWallet.class); db = mock(SwapDb.class);
        when(wallet.address()).thenReturn(KEY.getAddress());
        when(rpc.callStr(eq("eth_gasPrice"), any())).thenReturn("0x3b9aca00");   // 1 gwei
        when(rpc.baseFeePerGasOrZero()).thenReturn(BigInteger.ZERO);
        doReturn("0x0").when(rpc).call(eq("eth_getTransactionCount"), any(JSONArray.class));   // nothing of this wallet mined yet
        SwapDb.Swap open = new SwapDb.Swap(); open.hash = "0x" + "51".repeat(32); open.status = SwapDb.ST_LOCKED;
        openSwaps.add(open);
        when(db.allSwaps()).thenAnswer(i -> new java.util.ArrayList<>(openSwaps));
        Handler ui = mock(Handler.class);
        when(ui.post(any())).thenAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return true; });
        engine = new SwapEngine(mock(NodeApi.class), mock(MinimaHtlc.class), db, wallet, ui, mock(SwapEngine.Notifier.class));
        engine.setNetwork(rpc, EthNet.MAINNET);
        // exactly enough for four sell parts and the open swap's withdraw, as the check prices them
        BigInteger perGas = EthSend.gasReserveWei(GWEI, BigInteger.ZERO, BigInteger.ONE);
        BigInteger need = perGas.multiply(SwapEngine.startGasLimit(false).multiply(BigInteger.valueOf(4)).add(EthHtlc.GAS_WITHDRAW));
        when(wallet.ethBalanceWei(rpc)).thenReturn(need);
    }
    @After public void cleanup() { engine.shutdown(); SwapEngine.clearSweepGasForTest(); }

    private int covered() throws Exception {
        final int[] got = {-1};
        CountDownLatch done = new CountDownLatch(1);
        engine.sweepGas(4, false, (n, why, reservation) -> { got[0] = n; done.countDown(); });
        assertTrue(done.await(10, TimeUnit.SECONDS));
        return got[0];
    }

    /** The open swap's lock: signed at nonce 0, 250,000 gas at 1 gwei, accepted by the node, not mined. */
    private void aLockInFlight() throws Exception {
        EthereumTransactions.Rpc accepting = new EthereumTransactions.Rpc() {
            public BigInteger chain() { return BigInteger.ONE; }
            public BigInteger pending(String a) { return BigInteger.ZERO; }
            public String broadcast(String raw) { return org.web3j.crypto.Hash.sha3(raw); }
            public JSONObject receipt(String h) { return null; }
            public JSONObject transaction(String h) { return null; }
        };
        EthereumTransactions.shared().send(accepting, KEY, 1, EthNet.MAINNET.htlc, "0x", BigInteger.ZERO, BigInteger.valueOf(250_000),
                GWEI, "lock:" + "0x" + "51".repeat(32), () -> { });
    }

    @Test public void withNothingInFlightAllFourPartsAreCovered() throws Exception {
        assertEquals(4, covered());
    }

    @Test public void aLockStillInFlightTakesItsGasFirst() throws Exception {
        aLockInFlight();
        assertTrue("the unmined lock's 0.00025 ETH is not there for new parts", covered() < 4);
    }

    /** Once mined (the account's nonce moved past it) it is in the balance already: not counted twice. */
    @Test public void aMinedTransactionIsNotCountedTwice() throws Exception {
        aLockInFlight();
        doReturn("0x1").when(rpc).call(eq("eth_getTransactionCount"), any(JSONArray.class));
        assertEquals(4, covered());
    }

    // ---- Re-review of 0.2.73 (6, partly fixed): the admitted sweep's gas is reserved; unreadable debits fail closed ----

    /** The last start checked: its share is held until {@link #aSwapOpens} (it succeeded) ends it. */
    Object lastStart;
    private String startCheck(boolean buy) throws Exception {
        java.lang.reflect.Method read = SwapEngine.class.getDeclaredMethod("readStartGas");
        read.setAccessible(true); read.invoke(engine);
        lastStart = SwapEngine.takeStartShare(buy);
        java.lang.reflect.Method m = SwapEngine.class.getDeclaredMethod("startGasShortfallSeen", boolean.class, Object.class);
        m.setAccessible(true);
        return (String) m.invoke(engine, buy, lastStart);
    }
    private void aSwapOpens() {
        SwapDb.Swap s = new SwapDb.Swap(); s.hash = "0x" + String.format("%064x", openSwaps.size() + 1000); s.status = SwapDb.ST_STARTED; openSwaps.add(s);
        SwapEngine.endStartShare(lastStart, true);
    }

    /** The reviewer's scenario: the sweep admits its four parts against exactly enough ETH; a buy started meanwhile (not one
     *  of them) must not take that gas. */
    @Test public void aStartAfterTheSweepWasAdmittedCannotTakeItsGas() throws Exception {
        assertEquals(4, covered());
        assertNotNull("the admitted parts' gas is reserved", startCheck(true));
    }

    /** The admitted parts themselves still start, each taking its own share; once they are open swaps (each owing a
     *  withdraw), a fifth start in the same direction finds nothing left. */
    @Test public void theAdmittedPartsStartAndNothingBeyondThem() throws Exception {
        assertEquals(4, covered());
        for (int k = 0; k < 4; k++) { assertNull("part " + (k + 1), startCheck(false)); aSwapOpens(); }
        assertNotNull("the four parts' withdraws hold the rest", startCheck(false));
    }

    /** A maker's counter-leg lock is a new liability too: refused while the sweep's gas is reserved. */
    @Test public void aMakerCounterLegCannotTakeTheAdmittedGas() throws Exception {
        assertEquals(4, covered());
        java.lang.reflect.Method m = SwapEngine.class.getDeclaredMethod("ethGasAffordable", String.class, BigInteger.class, boolean.class);
        m.setAccessible(true);
        assertFalse((Boolean) m.invoke(engine, "0x" + "61".repeat(32), EthHtlc.GAS_LOCK, true));
    }

    /** What the wallet already owes cannot be read: nothing new starts, no sweep part is admitted. */
    @Test public void unreadableDebitsFailClosed() throws Exception {
        java.lang.reflect.Field journal = com.eurobuddha.minimaapi.ethereum.EthereumTransactions.class.getDeclaredField("shared");
        journal.setAccessible(true); journal.set(null, null);   // the journal cannot be read (the next setup installs a new one)
        assertEquals(SwapEngine.GAS_UNREADABLE, startCheck(false));
        assertEquals(0, covered());
    }

    /** The sweep ended with parts never started: their gas is free again. */
    @Test public void aFinishedSweepGivesItsGasBack() throws Exception {
        final Object[] r = {null};
        CountDownLatch done = new CountDownLatch(1);
        engine.sweepGas(4, false, (n, why, reservation) -> { r[0] = reservation; done.countDown(); });
        assertTrue(done.await(10, TimeUnit.SECONDS));
        assertNotNull(startCheck(true));
        SwapEngine.releaseSweepGas(r[0]);
        assertEquals("nothing reserved", BigInteger.ZERO, SwapEngine.reservedSweepGas(null));
    }
}
