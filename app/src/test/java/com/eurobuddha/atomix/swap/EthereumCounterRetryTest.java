// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/EthereumCounterRetryTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;
import android.os.Handler;
import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.*;
import com.eurobuddha.comms.NodeApi;
import org.json.JSONObject;
import org.junit.*;
import org.mockito.MockedConstruction;
import org.web3j.crypto.Credentials;
import java.math.BigInteger;
import java.lang.reflect.Method;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Real responder method, mocked transport and public synthetic identity only. */
public class EthereumCounterRetryTest {
    static final String HASH="0x"+"44".repeat(32),ADDRESS="0x"+"12".repeat(20),COIN="0x"+"C0".repeat(32);
    SwapEngine engine;SwapDb db;EthRpc rpc;EthWallet wallet;long now;
    @Before public void setup()throws Exception {
        com.eurobuddha.atomix.eth.JournalFixture.install();   // re-review of 0.2.73 (6): a counter-leg reads the wallet's pending debits
        now=System.currentTimeMillis()/1000;db=mock(SwapDb.class);rpc=mock(EthRpc.class);wallet=mock(EthWallet.class);
        when(wallet.creds()).thenReturn(Credentials.create("01"));when(wallet.address()).thenReturn(Credentials.create("01").getAddress());when(wallet.ethBalanceWei(rpc)).thenReturn(BigInteger.TEN.pow(18));
        when(rpc.latestBlockTimestamp()).thenReturn(now);when(rpc.callStr(eq("eth_gasPrice"),any())).thenReturn("0x3b9aca00");when(rpc.baseFeePerGasOrZero()).thenReturn(BigInteger.ZERO);
        // review of 0.2.73: the counter-leg re-reads the tip and the taker's coin (unspent, 900 blocks left) under its gate
        MinimaHtlc minima=mock(MinimaHtlc.class);
        doAnswer(i->{((MinimaHtlc.BlockCb)i.getArgument(0)).ok(100);return null;}).when(minima).currentBlock(any());
        doAnswer(i->{((java.util.function.Consumer<org.json.JSONArray>)i.getArgument(3)).accept(new org.json.JSONArray().put(new JSONObject().put("coinid",COIN)));return null;})
            .when(minima).scanHtlcByHash(anyString(),anyInt(),anyInt(),any(),any());
        engine=new SwapEngine(mock(NodeApi.class),minima,db,wallet,mock(Handler.class),mock(SwapEngine.Notifier.class));engine.setNetwork(rpc,EthNet.MAINNET);engine.setMyMinimaPk("0xaaaa");
    }
    @After public void cleanup(){engine.shutdown();}
    void attempt()throws Exception {
        JSONObject coin=new JSONObject().put("coinid",COIN).put("amount","2").put("state",new JSONObject().put("1","3").put("3","1000").put("6",ADDRESS));
        Method m=SwapEngine.class.getDeclaredMethod("lockEthCounterLeg",JSONObject.class,String.class,String.class,TradingContext.class,java.util.function.BooleanSupplier.class);m.setAccessible(true);
        m.invoke(engine,coin,HASH,EthNet.MAINNET.tokens[0].address,TradingContext.MINIMA,(java.util.function.BooleanSupplier)()->true);
    }
    @Test public void retryKeepsPersistedTimelockBeforeSendingAgain()throws Exception {
        SwapDb.Swap saved=new SwapDb.Swap();saved.myTimelock=now+600;saved.myLegIsMinima=false;when(db.getSwap(HASH)).thenReturn(saved);
        try(MockedConstruction<EthHtlc> h=mockConstruction(EthHtlc.class,(eth,context)->when(eth.allowance(anyString())).thenReturn(BigInteger.TEN.pow(18)))){
            attempt();EthHtlc eth=h.constructed().get(h.constructed().size()-1);   // the lock's own client (review of 0.2.73)
            verify(eth).newContract(eq("0xaaaa"),eq(ADDRESS),eq(HASH),eq(BigInteger.valueOf(saved.myTimelock)),eq(EthNet.MAINNET.tokens[0].address),any(),any(),eq(false));
            verify(db).upsertSwap(argThat(row->row.myTimelock==saved.myTimelock));
        }
    }
    @Test public void expiredSavedCounterLegCannotKeepSpendingGasOnReverts()throws Exception {
        SwapDb.Swap saved=new SwapDb.Swap();saved.myTimelock=now-1;saved.myLegIsMinima=false;when(db.getSwap(HASH)).thenReturn(saved);
        try(MockedConstruction<EthHtlc> h=mockConstruction(EthHtlc.class,(eth,context)->when(eth.allowance(anyString())).thenReturn(BigInteger.TEN.pow(18)))){
            attempt();for(EthHtlc e:h.constructed())verify(e,never()).newContract(any(),any(),any(),any(),any(),any(),any(),anyBoolean());verify(db,never()).upsertSwap(any());
        }
    }
}
