package com.eurobuddha.dexicon.doors;

import static org.junit.Assert.*;

import android.app.Application;
import android.os.Looper;

import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.swap.Order;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** AtomiX 0.2.56 / 0.2.57 host rules on DoorHost: the user's own withdraw is remembered as "Withdrawn by you" (parked per
 *  market, cleared by a market switch for the arriving market), and a saved ladder carries the clean prices that get
 *  signed (the responder arms from the saved ladder). */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class DoorHostWithdrawnByYouTest {
    private DoorHost host;
    private final List<String> said = new ArrayList<>();

    @Before public void up() {
        Application app = RuntimeEnvironment.getApplication();
        com.eurobuddha.dexicon.TradingGate.record(app, new org.json.JSONArray());
        host = DoorHost.get(app);
        idle(5);
        host.switchMarket(TradingContext.MXUSDT, null);
        idle(5);
        quiet();
    }
    @After public void down() { host.switchMarket(TradingContext.MXUSDT, null); idle(5); quiet(); }

    private void quiet() {
        host.prefs().edit().remove("order_config").remove("market_mxusdt").remove("market_minima").remove(DoorHost.WITHDRAWN_BY_USER)
                .remove("withdraw_pending_mxusdt").remove("withdraw_pending_minima").remove("withdraw_pending_at_mxusdt").remove("withdraw_pending_at_minima")
                .remove("withdraw_pending_tip_mxusdt").remove("withdraw_pending_tip_minima")
                .putBoolean("auto_publish", false).putBoolean("otc_enable", false).putBoolean("otc_auto", false).commit();
    }
    private static void idle(int s) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(s)); }
    private boolean byYou() { return host.prefs().getBoolean(DoorHost.WITHDRAWN_BY_USER, false); }

    @Test public void theUsersOwnWithdrawIsRememberedAsWithdrawnByYou() {
        host.prefs().edit().putBoolean("auto_publish", true).commit();
        host.withdrawOrder(said::add);
        assertTrue("remembered as the user's own withdraw", byYou());
        assertFalse("and the market is off", host.prefs().getBoolean("auto_publish", true));
        assertFalse(said.isEmpty());
    }

    @Test public void aLiveEditIsNotAWithdraw() {
        Order o = new Order();
        Order.Pair p = new Order.Pair(true, 0, 0, 0);
        p.asks.add(new Order.Level(0.002, 5000));
        o.pairs.put("USDT", p);
        host.pushOrderEdit(o, said::add);
        assertFalse(byYou());
    }

    /** 0.2.57: a switch clears it for the arriving market; the leaving market's flag is parked and comes back with it. */
    @Test public void parkedPerMarketAndClearedForTheArrivingOne() {
        host.prefs().edit().putBoolean(DoorHost.WITHDRAWN_BY_USER, true).commit();
        assertNull(host.switchMarket(TradingContext.MINIMA, null));
        idle(5);
        assertEquals(TradingContext.MINIMA, host.market());
        assertFalse("MINIMA was not withdrawn by the user", byYou());
        assertNull(host.switchMarket(TradingContext.MXUSDT, null));
        idle(5);
        assertTrue("MxUSD's own withdraw is restored with its market", byYou());
    }

    @Test public void theStatusWordsAreAtomixs() {
        assertEquals("✓ Withdrawn by you — removed from the book. It stays off until you publish it again.", DoorHost.WITHDRAWN_BY_YOU_STATUS);
        assertEquals("Withdraw failed: boom. Your market stays off: no take is answered from it, nothing re-publishes it, and the withdraw is sent again automatically.",
                DoorHost.withdrawFailedStatus("boom"));
    }

    /** 0.2.57: a hand-typed (or float-noisy) price is saved as the clean decimal that gets signed. */
    @Test public void aSavedLadderCarriesTheSignedPrices() {
        Order o = new Order();
        Order.Pair p = new Order.Pair(true, 0, 0, 0);
        p.bids.add(new Order.Level(0.0029105999999999997, 5000));
        p.asks.add(new Order.Level(0.1 + 0.2, 100));
        o.pairs.put("USDT", p);
        assertTrue(host.saveOrder(o));
        Order saved = host.loadOrder();
        assertEquals(0.0029106, saved.pairs.get("USDT").bids.get(0).price, 0.0);
        assertEquals(0.3, saved.pairs.get("USDT").asks.get(0).price, 0.0);
    }
}
