// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/SweepGasReserveTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.os.Handler;

import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.EthHtlc;
import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthSend;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.comms.NodeApi;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedConstruction;
import org.web3j.crypto.Credentials;

import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/** 0.2.73, sixth review (S2): a responder lock spent the ETH a sell sweep had admitted for its parts' withdraws, so the
 *  parts could not withdraw. Every lock now leaves the withdraw gas of open sells untouched. Real responder lock and
 *  withdraw methods; mocked transport; the wallet's balance falls by what each send's gas costs. */
public class SweepGasReserveTest {
    static final String HASH = "0x" + "44".repeat(32), ADDRESS = "0x" + "12".repeat(20);
    SwapEngine engine; SwapDb db; EthRpc rpc; EthWallet wallet; long now;
    final BigInteger[] balance = {BigInteger.ZERO};
    final List<SwapDb.Swap> rows = new ArrayList<>();
    BigInteger perGas;

    @Before public void setup() throws Exception {
        SwapEngine.clearPinnedForTest();   // no other test's sweep counts here
        now = System.currentTimeMillis() / 1000;
        db = mock(SwapDb.class); rpc = mock(EthRpc.class); wallet = mock(EthWallet.class);
        when(wallet.creds()).thenReturn(Credentials.create("01"));
        when(wallet.ethBalanceWei(rpc)).thenAnswer(i -> balance[0]);
        when(rpc.latestBlockTimestamp()).thenReturn(now);
        when(rpc.callStr(eq("eth_gasPrice"), any())).thenReturn("0x3b9aca00");   // 1 gwei
        when(rpc.baseFeePerGasOrZero()).thenReturn(BigInteger.ZERO);
        when(db.allSwaps()).thenAnswer(i -> new ArrayList<>(rows));
        perGas = EthSend.gasReserveWei(BigInteger.valueOf(1_000_000_000L), BigInteger.ZERO, BigInteger.ONE);
        engine = new SwapEngine(mock(NodeApi.class), mock(MinimaHtlc.class), db, wallet, mock(Handler.class), mock(SwapEngine.Notifier.class));
        engine.setNetwork(rpc, EthNet.MAINNET);
        engine.setMyMinimaPk("0xaaaa");
        // three sell-sweep parts locked their MINIMA: each still has its USDT withdraw to come
        for (int k = 0; k < 3; k++) {
            SwapDb.Swap s = new SwapDb.Swap();
            s.hash = "0x" + String.valueOf(k + 1).repeat(64); s.role = "INITIATOR"; s.myLegIsMinima = true; s.status = SwapDb.ST_LOCKED;
            rows.add(s);
        }
        // their three withdraws, plus one wei short of a responder lock on top: the old check (lock gas alone) passes
        balance[0] = perGas.multiply(EthHtlc.GAS_WITHDRAW.multiply(BigInteger.valueOf(3)).add(EthHtlc.GAS_LOCK)).subtract(BigInteger.ONE);
    }

    @After public void cleanup() { engine.shutdown(); SwapEngine.clearPinnedForTest(); }

    private void responderLock(MockedConstruction<EthHtlc> h) throws Exception {
        JSONObject coin = new JSONObject().put("amount", "2").put("state", new JSONObject().put("1", "3").put("6", ADDRESS));
        Method m = SwapEngine.class.getDeclaredMethod("lockEthCounterLeg", JSONObject.class, String.class, String.class,
                TradingContext.class, java.util.function.BooleanSupplier.class);
        m.setAccessible(true);
        m.invoke(engine, coin, HASH, EthNet.MAINNET.tokens[0].address, TradingContext.MINIMA, (java.util.function.BooleanSupplier) () -> true);
    }

    @Test public void aResponderLockNeverSpendsTheWithdrawGasOfTheSweepsParts() throws Exception {
        assertEquals(EthHtlc.GAS_WITHDRAW.multiply(BigInteger.valueOf(3)), engine.reservedWithdrawGas());
        try (MockedConstruction<EthHtlc> h = mockConstruction(EthHtlc.class, (eth, context) -> {
            when(eth.allowance(anyString())).thenReturn(BigInteger.TEN.pow(18));
            when(eth.newContract(any(), any(), any(), any(), any(), any(), any(), anyBoolean())).thenAnswer(i -> {
                balance[0] = balance[0].subtract(perGas.multiply(EthHtlc.GAS_LOCK)); return "0x" + "77".repeat(32); });
            when(eth.withdraw(anyString(), anyString())).thenAnswer(i -> {
                balance[0] = balance[0].subtract(perGas.multiply(EthHtlc.GAS_WITHDRAW)); return "0x" + "78".repeat(32); });
        })) {
            responderLock(h);
            verify(h.constructed().get(0), never()).newContract(any(), any(), any(), any(), any(), any(), any(), anyBoolean());
            verify(db, never()).upsertSwap(any());
            // every part withdraws
            EthHtlc eth = mock(EthHtlc.class);
            when(eth.withdraw(anyString(), anyString())).thenAnswer(i -> {
                balance[0] = balance[0].subtract(perGas.multiply(EthHtlc.GAS_WITHDRAW)); return "0x" + "78".repeat(32); });
            Method w = SwapEngine.class.getDeclaredMethod("broadcastEthWithdraw", EthHtlc.class, String.class, String.class, String.class);
            w.setAccessible(true);
            for (SwapDb.Swap s : rows) w.invoke(engine, eth, EthHtlc.contractId(s.hash), s.hash, "0x" + "aa".repeat(32));
            verify(eth, times(3)).withdraw(anyString(), anyString());
        }
    }

    /** The control: with no open withdraw, the same balance locks. Settlement itself (a withdraw) never checks the reserve. */
    @Test public void withNothingReservedTheResponderLocks() throws Exception {
        rows.clear();
        assertEquals(BigInteger.ZERO, engine.reservedWithdrawGas());
        try (MockedConstruction<EthHtlc> h = mockConstruction(EthHtlc.class, (eth, context) -> when(eth.allowance(anyString())).thenReturn(BigInteger.TEN.pow(18)))) {
            responderLock(h);
            verify(h.constructed().get(0)).newContract(any(), any(), any(), any(), any(), any(), any(), eq(false));
        }
    }

    /** A finished swap reserves nothing; a sweep's admitted gas is set aside before a new sweep is admitted. */
    @Test public void finishedSwapsReserveNothingAndANewSweepIsAdmittedOnlyOnFreeGas() {
        rows.get(0).status = SwapDb.ST_COMPLETE; rows.get(1).status = SwapDb.ST_REFUNDED;
        assertEquals(EthHtlc.GAS_WITHDRAW, engine.reservedWithdrawGas());
        int[] covered = {-1};
        android.os.Handler ui = mock(android.os.Handler.class);
        when(ui.post(any())).thenAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return true; });
        SwapEngine e2 = new SwapEngine(mock(NodeApi.class), mock(MinimaHtlc.class), db, wallet, ui, mock(SwapEngine.Notifier.class));
        e2.setNetwork(rpc, EthNet.MAINNET);
        try {
            e2.sweepGas(3, false, (n, why) -> covered[0] = n);
            long deadline = System.currentTimeMillis() + 10_000;
            while (covered[0] < 0 && System.currentTimeMillis() < deadline) Thread.yield();
            // balance: 3 withdraws + a lock - 1 wei; 1 withdraw reserved -> 2 withdraws + a lock - 1 wei free = 4 parts' gas
            assertEquals(3, covered[0]);
            rows.get(0).status = SwapDb.ST_LOCKED; rows.get(1).status = SwapDb.ST_LOCKED;
            covered[0] = -1;
            e2.sweepGas(3, false, (n, why) -> covered[0] = n);
            deadline = System.currentTimeMillis() + 10_000;
            while (covered[0] < 0 && System.currentTimeMillis() < deadline) Thread.yield();
            // 3 withdraws reserved: only the lock's 375000 gas is free -> 2 parts of 160000
            assertEquals(2, covered[0]);
        } finally { e2.shutdown(); }
    }
}
