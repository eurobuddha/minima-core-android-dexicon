// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewGasShareLifeTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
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

import org.json.JSONArray;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.web3j.crypto.Credentials;

import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Third review of 0.2.73 (commit 1591e401191f41c620042630d907a1a5e7cd4a92):
 *  - F4 (medium): a start took its sweep gas share at admission, before its swap row existed; until the row (and its
 *    open-swap reserve) appeared, that gas was counted nowhere and a concurrent start could spend it. The share now stays
 *    reserved, as that start's, until the start ends.
 *  - F9 (medium): an engine torn down mid-sweep left its admitted shares reserved until their TTL (up to 55 minutes for six
 *    parts). Its shutdown now gives them back.
 * Real SwapEngine.sweepGas and start check, real journal (JournalFixture), real gas arithmetic. Written against both the
 * fixed and the 1591e40 shapes of the package-private helpers, so it runs (and fails) on 1591e40 too.
 */
public class ReviewGasShareLifeTest {
    static final Credentials KEY = Credentials.create("01");
    static final BigInteger GWEI = BigInteger.valueOf(1_000_000_000L);
    SwapEngine engine; EthRpc rpc; EthWallet wallet; SwapDb db;
    BigInteger perGas;

    @Before public void setup() throws Exception {
        JournalFixture.install();
        SwapEngine.clearSweepGasForTest();
        rpc = mock(EthRpc.class); wallet = mock(EthWallet.class); db = mock(SwapDb.class);
        when(wallet.address()).thenReturn(KEY.getAddress());
        when(rpc.callStr(eq("eth_gasPrice"), any())).thenReturn("0x3b9aca00");   // 1 gwei
        when(rpc.baseFeePerGasOrZero()).thenReturn(BigInteger.ZERO);
        doReturn("0x0").when(rpc).call(eq("eth_getTransactionCount"), any(JSONArray.class));
        SwapDb.Swap open = new SwapDb.Swap(); open.hash = "0x" + "51".repeat(32); open.status = SwapDb.ST_LOCKED;
        when(db.allSwaps()).thenReturn(java.util.Collections.singletonList(open));   // one swap already open
        engine = engine();
        perGas = EthSend.gasReserveWei(GWEI, BigInteger.ZERO, BigInteger.ONE);
        // one sell part's gas, the open swap's withdraw, and one wei less than a buy's gas
        BigInteger balance = perGas.multiply(SwapEngine.startGasLimit(false).add(EthHtlc.GAS_WITHDRAW).add(SwapEngine.startGasLimit(true))).subtract(BigInteger.ONE);
        when(wallet.ethBalanceWei(rpc)).thenReturn(balance);
    }
    @After public void cleanup() { engine.shutdown(); SwapEngine.clearSweepGasForTest(); }

    private SwapEngine engine() {
        Handler ui = mock(Handler.class);
        when(ui.post(any())).thenAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return true; });
        SwapEngine e = new SwapEngine(mock(NodeApi.class), mock(MinimaHtlc.class), db, wallet, ui, mock(SwapEngine.Notifier.class));
        e.setNetwork(rpc, EthNet.MAINNET);
        return e;
    }

    private int admit(SwapEngine e, int parts) throws Exception {
        final int[] got = {-1};
        CountDownLatch done = new CountDownLatch(1);
        e.sweepGas(parts, false, (n, why, reservation) -> { got[0] = n; done.countDown(); });
        assertTrue(done.await(10, TimeUnit.SECONDS));
        return got[0];
    }

    /** The pre-start check of a {@code buy} or sell start, as the engine runs it (its share taken, not yet ended). */
    private String startCheck(boolean buy) throws Exception {
        Method read = SwapEngine.class.getDeclaredMethod("readStartGas");
        read.setAccessible(true); read.invoke(engine);
        Method check;
        try {
            check = SwapEngine.class.getDeclaredMethod("startGasShortfallSeen", boolean.class, Object.class);
            check.setAccessible(true);
            Method take = SwapEngine.class.getDeclaredMethod("takeStartShare", boolean.class);
            take.setAccessible(true);
            return (String) check.invoke(engine, buy, take.invoke(null, buy));
        } catch (NoSuchMethodException at1591e40) {
            check = SwapEngine.class.getDeclaredMethod("startGasShortfallSeen", boolean.class);
            check.setAccessible(true);
            return (String) check.invoke(engine, buy);
        }
    }
    private static BigInteger reserved() throws Exception {
        try { return (BigInteger) SwapEngine.class.getDeclaredMethod("reservedSweepGas", Object.class).invoke(null, (Object) null); }
        catch (NoSuchMethodException at1591e40) { return (BigInteger) SwapEngine.class.getDeclaredMethod("reservedSweepGas", boolean.class, boolean.class).invoke(null, false, false); }
    }

    /** F4, the reviewer's scenario: the sweep's one sell part has passed its check but its swap row does not exist yet;
     *  a concurrent buy must not see that part's gas as free. */
    @Test public void aStartsShareStaysReservedUntilItsSwapExists() throws Exception {
        assertEquals(1, admit(engine, 1));
        assertNotNull("before the part starts its gas is reserved", startCheck(true));
        assertNull("the part itself starts", startCheck(false));
        assertNotNull("its row is not there yet: its gas is still not free", startCheck(true));
    }

    /** F4: a start that failed gives its share back to the sweep (another part may use it). */
    @Test public void aFailedStartGivesItsShareBack() throws Exception {
        assertEquals(1, admit(engine, 1));
        Object start = SwapEngine.takeStartShare(false);
        SwapEngine.endStartShare(start, false);
        assertEquals("the share is still the sweep's", perGas.multiply(SwapEngine.startGasLimit(false)), SwapEngine.reservedSweepGas(null));
        SwapEngine.endStartShare(SwapEngine.takeStartShare(false), true);
        assertEquals("a start that succeeded spent it", BigInteger.ZERO, SwapEngine.reservedSweepGas(null));
    }

    /** F9: the Activity's engine is torn down after admitting its parts and before they start: the gas is free at once. */
    @Test public void aTornDownEngineGivesItsSweepGasBack() throws Exception {
        SwapEngine activity = engine();
        assertEquals(1, admit(activity, 1));
        assertTrue(reserved().signum() > 0);
        activity.shutdown();
        assertEquals("nothing reserved after teardown", BigInteger.ZERO, reserved());
    }

    /** F9: only the torn-down engine's shares go; the other engine's sweep keeps its gas. */
    @Test public void anotherEnginesSweepKeepsItsGas() throws Exception {
        assertEquals(1, admit(engine, 1));
        SwapEngine other = engine();
        other.shutdown();
        assertTrue(reserved().signum() > 0);
    }
}
