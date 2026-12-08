package com.eurobuddha.dexicon.doors;

import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

import android.app.Application;
import android.os.Looper;

import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.atomix.swap.MinimaHtlc;
import com.eurobuddha.atomix.swap.SwapEngine;
import com.eurobuddha.comms.CommsIdentity;
import com.eurobuddha.dexicon.TradingGate;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Map;

/** 0.3.97, as AtomiX 0.2.73 after its fifth review (critical): a sweep never stands settlement down. A sell sweep could
 *  hold SWEEP_ACTIVE for about 40 minutes (its funding wait plus the split's mining), longer than a 30-minute counter-leg;
 *  DoorHost.poll skipped engine.poll() (claims, reveals, withdraws, refunds) for all of it. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class DoorHostSettlementTest {
    private Application app;
    private DoorHost host;
    private SwapEngine engine;
    private Object realEngine, realWallet, realMinima;

    private static Field field(Class<?> c, String name) throws Exception { Field f = c.getDeclaredField(name); f.setAccessible(true); return f; }
    private void set(String name, Object v) throws Exception { field(DoorHost.class, name).set(host, v); }

    @Before public void up() throws Exception {
        app = RuntimeEnvironment.getApplication();
        // no node in a JVM test: the IPC transport's bindService must not deliver a null binder (as DoorHostGateTest)
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(new android.content.ComponentName(app, com.eurobuddha.dexicon.NodeTransportService.class),
                new android.os.Messenger(new android.os.Handler(Looper.getMainLooper(), m -> true)).getBinder());
        TradingGate.record(app, new org.json.JSONArray());
        host = DoorHost.get(app);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5));
        host.prefs().edit().putBoolean("auto_publish", true).putBoolean("otc_enable", false).putBoolean("otc_auto", false).commit();
        // a booted host: node paired, wallet and HTLC key ready, both markets' identities derived
        field(com.eurobuddha.dexicon.NodeApi.class, "enabled").set(field(DoorHost.class, "dnode").get(host), Boolean.TRUE);
        realEngine = field(DoorHost.class, "engine").get(host);
        realWallet = field(DoorHost.class, "wallet").get(host);
        realMinima = field(DoorHost.class, "minima").get(host);
        engine = mock(SwapEngine.class);
        EthWallet wallet = mock(EthWallet.class); when(wallet.ready()).thenReturn(true);
        MinimaHtlc minima = mock(MinimaHtlc.class); when(minima.ready()).thenReturn(true);
        set("engine", engine); set("wallet", wallet); set("minima", minima); set("keysLoaded", true);
        @SuppressWarnings("unchecked") Map<TradingContext, CommsIdentity> ids = (Map<TradingContext, CommsIdentity>) field(DoorHost.class, "ids").get(host);
        for (TradingContext m : DoorHost.MARKETS) ids.put(m, mock(CommsIdentity.class));
    }

    @After public void down() throws Exception {
        com.eurobuddha.atomix.MainActivity.SWEEP_ACTIVE = false;
        set("engine", realEngine); set("wallet", realWallet); set("minima", realMinima); set("keysLoaded", false);
        ((Map<?, ?>) field(DoorHost.class, "ids").get(host)).clear();
        field(com.eurobuddha.dexicon.NodeApi.class, "enabled").set(field(DoorHost.class, "dnode").get(host), null);
        host.prefs().edit().putBoolean("auto_publish", false).commit();
    }

    /** MakerService's pass, every 90 s for 40 minutes of a sweep: settlement polls on every pass; the coin keeper waits. */
    @Test public void aSweepOfFortyMinutesNeverDelaysSettlement() throws Exception {
        com.eurobuddha.atomix.MainActivity.SWEEP_ACTIVE = true;
        int passes = 40 * 60 / 90;
        for (int k = 0; k < passes; k++) { set("lastPollMs", 0L); host.poll(); }   // past the 30 s overlap guard each pass
        verify(engine, times(passes)).poll();
        verify(engine, never()).maintainLadderCoins(anyBoolean());
        com.eurobuddha.atomix.MainActivity.SWEEP_ACTIVE = false;
        set("lastPollMs", 0L); host.poll();
        verify(engine, times(passes + 1)).poll();
        verify(engine).maintainLadderCoins(true);
    }
}
