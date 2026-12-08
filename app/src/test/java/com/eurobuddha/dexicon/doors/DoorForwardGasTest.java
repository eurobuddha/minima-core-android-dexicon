package com.eurobuddha.dexicon.doors;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.app.Application;
import android.os.Looper;

import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.EthSend;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.atomix.swap.MinimaHtlc;
import com.eurobuddha.atomix.swap.SwapDb;
import com.eurobuddha.atomix.swap.SwapEngine;
import com.eurobuddha.comms.CommsIdentity;
import com.eurobuddha.dexicon.TradingGate;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Map;

/** 0.3.99 (AtomiX 0.2.75, eighth review): the automatic USDT forward sent straight to Ethereum, spending gas a swap still
 *  settling needs for its withdraw (a buy's maker, whose MxUSD the taker has already claimed, then loses it). The forward
 *  is now admitted by the engine like every new Ethereum send; refused, nothing is sent, no attempt is used up, and it
 *  stays pending for the next pass. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class DoorForwardGasTest {
    static final String HASH = "0x" + "5c".repeat(32), TO = "0x" + "31".repeat(20);
    private DoorHost host;
    private SwapEngine engine;
    private Object realEngine, realWallet, realMinima;

    private static Field field(Class<?> c, String name) throws Exception { Field f = c.getDeclaredField(name); f.setAccessible(true); return f; }
    private void set(String name, Object v) throws Exception { field(DoorHost.class, name).set(host, v); }

    @Before public void up() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(new android.content.ComponentName(app, com.eurobuddha.dexicon.NodeTransportService.class),
                new android.os.Messenger(new android.os.Handler(Looper.getMainLooper(), m -> true)).getBinder());
        TradingGate.record(app, new org.json.JSONArray());
        host = DoorHost.get(app);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5));
        realEngine = field(DoorHost.class, "engine").get(host);
        realWallet = field(DoorHost.class, "wallet").get(host);
        realMinima = field(DoorHost.class, "minima").get(host);
        engine = mock(SwapEngine.class);
        EthWallet wallet = mock(EthWallet.class); when(wallet.ready()).thenReturn(true);
        MinimaHtlc minima = mock(MinimaHtlc.class); when(minima.ready()).thenReturn(true);
        set("engine", engine); set("wallet", wallet); set("minima", minima);
        // a completed buy of USDT whose USDT is to be forwarded
        SwapDb db = (SwapDb) field(DoorHost.class, "db").get(host);
        SwapDb.Swap s = new SwapDb.Swap();
        s.hash = HASH; s.role = "INITIATOR"; s.direction = "MINIMA_TO_ERC20"; s.buyToken = "USDT"; s.buyAmount = "5";
        s.sellToken = TradingContext.MXUSDT.coinLabel; s.sellAmount = "5"; s.status = SwapDb.ST_COMPLETE; s.myLegIsMinima = true;
        db.upsertSwap(s);
        assertTrue(DoorForwards.queue(host.prefs(), HASH, "usdt", TO));
    }

    @After public void down() throws Exception {
        set("engine", realEngine); set("wallet", realWallet); set("minima", realMinima);
        host.prefs().edit().remove("fwd_" + DoorForwards.norm(HASH)).commit();
        set("forwarding", false);
    }

    @Test public void aForwardRefusedForGasSendsNothingAndStaysPending() throws Exception {
        when(engine.sendAdmitted(anyString(), any(), any())).thenThrow(new SwapEngine.GasRefused("Not sent: its gas would come from ETH promised to swaps still settling"));
        Method m = DoorHost.class.getDeclaredMethod("processForwards"); m.setAccessible(true);
        m.invoke(host);
        long deadline = System.currentTimeMillis() + 10_000;
        JSONObject f = DoorForwards.get(host.prefs(), HASH);
        while (f.optString("err").isEmpty() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(20);
            f = DoorForwards.get(host.prefs(), HASH);
        }
        verify(engine).sendAdmitted(eq("doorfwd:" + DoorForwards.norm(HASH)), eq(EthSend.GAS_ERC20), any());
        assertEquals("still pending", DoorForwards.PENDING, f.optString("status"));
        assertEquals("no attempt used up", 0, f.optInt("attempts"));
        assertTrue(f.optString("err"), f.optString("err").startsWith("Not sent"));
        assertFalse("the pass is over: the next one tries again", (Boolean) field(DoorHost.class, "forwarding").get(host));
    }
}
