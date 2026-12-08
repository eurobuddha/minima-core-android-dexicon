// VENDORED VERBATIM from apks/atomix 0.2.75 app/src/test/java/com/eurobuddha/atomix/swap/BuyMakerWithdrawGasTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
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
import com.eurobuddha.atomix.eth.JournalFixture;
import com.eurobuddha.comms.NodeApi;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedConstruction;
import org.web3j.crypto.Credentials;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 0.2.75 (eighth review): a buy's maker locks its MxUSD first and is paid in USDT only by its own Ethereum withdraw,
 *  after the taker has already claimed the MxUSD (and so revealed the secret). If the ETH for that withdraw is spent
 *  first, the taker refunds the USDT at its timelock and the maker has lost its MxUSD. From the moment the counter-leg is
 *  admitted until its withdraw mines, that withdraw's gas is reserved: an automatic forward, a sweep's approval and a
 *  new trade are all refused, and the withdraw goes out. Real engine admission, approval and withdraw; mocked transport;
 *  every send lowers the wallet's balance by its gas. */
public class BuyMakerWithdrawGasTest {
    static final String HASH = "0x" + "4b".repeat(32), SECRET = "0x" + "aa".repeat(32);
    static final Credentials CREDS = Credentials.create("01");
    final BigInteger[] balance = {BigInteger.ZERO};
    final List<SwapDb.Swap> rows = new ArrayList<>();
    SwapEngine maker; SwapDb db; EthRpc rpc; EthWallet wallet; MinimaHtlc minima; SwapEngine.Notifier notifier;
    BigInteger perGas;
    TradingContext saved;
    int approvesSent;

    @Before public void setup() throws Exception {
        SwapEngine.clearPinnedForTest();
        saved = TradingContext.active();
        TradingContext.setActive(TradingContext.MXUSDT, null);
        com.eurobuddha.atomix.Handover.load(mock(android.content.SharedPreferences.class));
        com.eurobuddha.atomix.IdentityWatch.resetForTest();
        JournalFixture.install();
        db = mock(SwapDb.class); rpc = mock(EthRpc.class); wallet = mock(EthWallet.class); minima = mock(MinimaHtlc.class);
        notifier = mock(SwapEngine.Notifier.class);
        JournalFixture.wire(rpc);
        when(rpc.getTransactionCount(anyString())).thenReturn(BigInteger.ZERO);
        doReturn("0x0").when(rpc).call(eq("eth_getTransactionCount"), any());
        when(rpc.callStr(eq("eth_gasPrice"), any())).thenReturn("0x3b9aca00");   // 1 gwei
        when(rpc.baseFeePerGasOrZero()).thenReturn(BigInteger.ZERO);
        when(rpc.latestBlockTimestamp()).thenReturn(System.currentTimeMillis() / 1000);
        // a real approve reaches the wire: it burns its gas, and the allowance then covers everything
        doAnswer(i -> { approvesSent++; balance[0] = balance[0].subtract(perGas.multiply(EthHtlc.GAS_APPROVE));
            return JournalFixture.accept(i.getArgument(0)); }).when(rpc).sendRawTransaction(anyString());
        when(rpc.ethCall(anyString(), anyString())).thenAnswer(i -> approvesSent > 0 ? "0x" + "f".repeat(64) : "0x0");
        when(wallet.creds()).thenReturn(CREDS);
        when(wallet.address()).thenReturn(CREDS.getAddress());
        when(wallet.ethBalanceWei(rpc)).thenAnswer(i -> balance[0]);
        when(db.allSwaps()).thenAnswer(i -> new ArrayList<>(rows));
        when(db.getEvents(anyString())).thenReturn(new ArrayList<>());
        when(minima.activeToken()).thenReturn(TradingContext.MXUSDT.tokenId);
        perGas = EthSend.gasReserveWei(BigInteger.valueOf(1_000_000_000L), BigInteger.ZERO, BigInteger.ONE);
        Handler ui = mock(Handler.class);
        when(ui.post(any())).thenAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return true; });
        maker = new SwapEngine(mock(NodeApi.class), minima, db, wallet, ui, notifier);
        maker.setNetwork(rpc, EthNet.MAINNET);
        maker.setMyMinimaPk("0x" + "CD".repeat(32));
        maker.setNoticeSink((to, h, st, why, m) -> { });
        Order.Pair pair = new Order.Pair(true, 0, 0, 0);
        pair.asks.add(new Order.Level(1.0, 100)); pair.bids.add(new Order.Level(1.0, 100)); Order.sanitize(pair);
        Order mine = new Order(); mine.market = TradingContext.MXUSDT; mine.pairs.put("USDT", pair); maker.setMyOrder(mine);
        clearRetryWindow();   // the engine's retry windows are static: no other test's withdraw of this hash counts here
    }

    @After public void cleanup() {
        SwapEngine.ageStartMarkersForTest(SwapEngine.START_MARKER_TTL_MS + 1);
        SwapEngine.initiatorStarting();
        SwapEngine.HTLC13_TAKERS.clear();
        maker.shutdown();
        SwapEngine.clearPinnedForTest();
        TradingContext.setActive(saved, null);
    }

    /** Dexicon's automatic USDT forward, as its DoorHost sends it: through the engine's admission. */
    private boolean forward() throws Exception {
        try {
            maker.sendAdmitted("doorfwd:" + "55".repeat(32), EthSend.GAS_ERC20, () -> {
                balance[0] = balance[0].subtract(perGas.multiply(EthSend.GAS_ERC20)); return "0x" + "66".repeat(32); });
            return true;
        } catch (SwapEngine.GasRefused refused) { return false; }
    }

    private String sweepApproval() {
        final String[] answer = {null};
        final boolean[] answered = {false};
        maker.sweepAllowance("USDT", "10", why -> { answer[0] = why; answered[0] = true; });
        long deadline = System.currentTimeMillis() + 20_000;
        while (!answered[0] && System.currentTimeMillis() < deadline) Thread.yield();
        assertTrue("the approval answered", answered[0]);
        return answer[0];
    }

    private boolean newTradeLocks() throws Exception {
        try (MockedConstruction<EthHtlc> h = mockConstruction(EthHtlc.class, (eth, context) -> {
            when(eth.allowance(anyString())).thenReturn(BigInteger.TEN.pow(18));
            when(eth.newContract(any(), any(), any(), any(), any(), any(), any(), anyBoolean())).thenAnswer(i -> {
                balance[0] = balance[0].subtract(perGas.multiply(EthHtlc.GAS_LOCK)); return "0x" + "77".repeat(32); });
        })) {
            JSONObject coin = new JSONObject().put("amount", "2").put("state", new JSONObject().put("1", "3").put("6", "0x" + "12".repeat(20)));
            Method m = SwapEngine.class.getDeclaredMethod("lockEthCounterLeg", JSONObject.class, String.class, String.class,
                    TradingContext.class, java.util.function.BooleanSupplier.class);
            m.setAccessible(true);
            m.invoke(maker, coin, "0x" + "88".repeat(32), EthNet.MAINNET.tokens[0].address, TradingContext.MINIMA, (java.util.function.BooleanSupplier) () -> true);
            return !h.constructed().isEmpty() && !mockingDetails(h.constructed().get(0)).getInvocations().stream()
                    .noneMatch(inv -> inv.getMethod().getName().equals("newContract"));
        }
    }

    private boolean withdraw(EthHtlc eth) throws Exception {
        Method w = SwapEngine.class.getDeclaredMethod("broadcastEthWithdraw", EthHtlc.class, String.class, String.class, String.class);
        w.setAccessible(true);
        int before = mockingDetails(eth).getInvocations().size();
        w.invoke(maker, eth, EthHtlc.contractId(HASH), HASH, SECRET);
        return mockingDetails(eth).getInvocations().stream().skip(before).anyMatch(inv -> inv.getMethod().getName().equals("withdraw"));
    }

    @Test public void theMakersWithdrawGasIsSpentByNothingElseAndTheWithdrawGoesOut() throws Exception {
        // the wallet holds one withdraw's gas and 50,000 gas more: less than any forward, approval or lock
        balance[0] = perGas.multiply(EthHtlc.GAS_WITHDRAW.add(BigInteger.valueOf(50_000)));

        // 1. the taker's USDT lock asks for my MxUSD: the counter-leg is admitted, its withdraw counted at once
        doAnswer(i -> {
            SwapDb.Swap s = new SwapDb.Swap();   // the counter-leg's row, as lockMinimaCounterLeg writes it
            s.hash = HASH; s.role = "RESPONDER"; s.myLegIsMinima = true; s.status = SwapDb.ST_LOCKED;
            rows.add(s);
            SwapEngine.releaseGas("wd:" + HASH);   // ...and hands its grant to the row
            ((java.util.function.Consumer<String>) i.getArgument(1)).accept(null);   // (the coin pick itself is not under test)
            return null;
        }).when(minima).myFreeCoins(any(), any());
        SweepGasReserveTest.answerBuyOn(maker, HASH, CREDS.getAddress());
        verify(minima).myFreeCoins(any(), any());
        assertEquals(EthHtlc.GAS_WITHDRAW, maker.heldGasForTest());

        // 2. the taker claims my MxUSD on Minima: the secret is public, my USDT is still to withdraw
        when(db.getSecret(HASH)).thenReturn(SECRET);
        rows.get(0).status = SwapDb.ST_CLAIMING;

        // 3. three spenders try the maker's withdraw gas: all are refused and nothing is spent
        final BigInteger before = balance[0];
        assertFalse("an automatic forward is refused", forward());
        String approval = sweepApproval();
        assertNotNull("a sweep's approval is refused", approval);
        assertEquals("no approve went out", 0, approvesSent);
        assertFalse("a new trade is refused", newTradeLocks());
        assertEquals(before, balance[0]);

        // 4. the withdraw goes out
        EthHtlc eth = mock(EthHtlc.class);
        when(eth.withdraw(anyString(), anyString())).thenAnswer(i -> {
            balance[0] = balance[0].subtract(perGas.multiply(EthHtlc.GAS_WITHDRAW)); return "0x" + "78".repeat(32); });
        assertTrue("the maker's withdraw is sent", withdraw(eth));
    }

    /** Finding 1: a lock's grant lapsed after 15 minutes or a restart while the lock was still unmined, and the balance
     *  still held the ETH that lock would burn, so a second lock passed on it. The journal now counts every unmined send
     *  until it mines, restarts included: with the grants gone, the second lock is refused. */
    @Test public void anUnminedSendIsStillCountedAfterARestart() throws Exception {
        doAnswer(i -> JournalFixture.accept(i.getArgument(0))).when(rpc).sendRawTransaction(anyString());
        // lock A: saved in the journal and broadcast, not mined (the chain's mined nonce is still 0)
        com.eurobuddha.atomix.eth.EthTx.sendOperation(rpc, CREDS, EthNet.MAINNET.chainId, EthNet.MAINNET.htlc, "0x", null,
                EthHtlc.GAS_LOCK, () -> true, "lock:" + "a1".repeat(32));
        // the balance still shows lock A's ETH: room for two locks, less one wei
        balance[0] = perGas.multiply(EthHtlc.GAS_LOCK.multiply(BigInteger.valueOf(2))).subtract(BigInteger.ONE);
        SwapEngine.clearPinnedForTest();   // a restart: every grant is gone, the journal is not
        assertFalse("lock B is refused: lock A's gas is still to be burnt", newTradeLocks());
        doReturn("0x1").when(rpc).call(eq("eth_getTransactionCount"), any());   // lock A mines (its gas leaves the balance)
        balance[0] = balance[0].subtract(perGas.multiply(EthHtlc.GAS_LOCK));
        assertFalse("still one wei short", newTradeLocks());
        balance[0] = balance[0].add(BigInteger.ONE);
        assertTrue("with one lock's gas free, lock B goes out", newTradeLocks());
    }

    /** A withdraw or refund that cannot go out for want of ETH says so with the full address and the ETH needed, and
     *  says it again every GAS_NOTICE_REPEAT_MS until it can go out. */
    @Test public void aWithdrawShortOfGasIsAnnouncedAgainUntilItCanGoOut() throws Exception {
        balance[0] = perGas.multiply(BigInteger.valueOf(60_000));   // 100,000 gas short of the withdraw
        EthHtlc eth = mock(EthHtlc.class);
        assertFalse(withdraw(eth));
        String shortEth = new BigDecimal(perGas.multiply(BigInteger.valueOf(100_000))).movePointLeft(18).stripTrailingZeros().toPlainString();
        verify(notifier, times(1)).notify(eq("Add ETH for gas"), argThat(b -> b.contains(CREDS.getAddress()) && b.contains(shortEth)));
        clearRetryWindow();
        assertFalse(withdraw(eth));
        verify(notifier, times(1)).notify(eq("Add ETH for gas"), anyString());   // not again at once
        ageNotice();
        clearRetryWindow();
        assertFalse(withdraw(eth));
        verify(notifier, times(2)).notify(eq("Add ETH for gas"), argThat(b -> b.contains(CREDS.getAddress()) && b.contains(shortEth)));
        balance[0] = perGas.multiply(EthHtlc.GAS_WITHDRAW);
        clearRetryWindow();
        assertTrue("funded, it goes out", withdraw(eth));
    }

    private void clearRetryWindow() throws Exception {
        Field f = SwapEngine.class.getDeclaredField("ethAttempt"); f.setAccessible(true);
        ((Map<?, ?>) f.get(maker)).clear();
    }

    /** As if the last notice was given GAS_NOTICE_REPEAT_MS (10 min) ago. */
    @SuppressWarnings("unchecked")
    private void ageNotice() throws Exception {
        Field f = SwapEngine.class.getDeclaredField("lowEth"); f.setAccessible(true);
        Object told = f.get(maker);
        if (told instanceof Map) ((Map<String, Long>) told).replaceAll((k, v) -> v - 10 * 60_000L);
    }
}
