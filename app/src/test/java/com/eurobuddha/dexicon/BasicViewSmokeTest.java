package com.eurobuddha.dexicon;

import static org.junit.Assert.*;

import android.view.View;
import android.widget.TextView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

/** BASIC builds, every page opens, and the switch reaches Advanced and back — on a phone with no node. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class BasicViewSmokeTest {
    @Before public void up() {
        android.app.Application app = org.robolectric.RuntimeEnvironment.getApplication();
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(new android.content.ComponentName(app, NodeTransportService.class),
                new android.os.Messenger(new android.os.Handler(android.os.Looper.getMainLooper(), m -> true)).getBinder());
    }

    static void tap(View root, String text) {
        TextView t = DoorsTabSmokeTest.find(root, text);
        assertNotNull(text, t);
        View v = t;
        while (v != null && !v.hasOnClickListeners()) v = v.getParent() instanceof View ? (View) v.getParent() : null;
        assertNotNull("nothing takes the tap on " + text, v);
        v.performClick();
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
    }

    @Test public void basicOpensEveryPageAndSwitchesToAdvancedAndBack() {
        MainActivity a = DoorsTabSmokeTest.launch(true);
        View root = a.getWindow().getDecorView();
        assertNotNull(DoorsTabSmokeTest.find(root, "What would you like to do?"));
        assertNotNull(DoorsTabSmokeTest.find(root, "Get MxUSD with USDT"));
        assertNotNull(DoorsTabSmokeTest.find(root, "Buy or sell MINIMA for MxUSD"));
        assertNotNull(DoorsTabSmokeTest.find(root, "Buy or sell MINIMA with USDT"));
        tap(root, "Pools");
        assertNotNull(DoorsTabSmokeTest.find(root, "Buy MINIMA"));
        tap(root, "Exchange");
        assertNotNull(DoorsTabSmokeTest.find(root, "Your price · MxUSD per MINIMA"));
        tap(root, "AtomiX");
        tap(root, "Activity");
        tap(root, "Home");
        assertNotNull(DoorsTabSmokeTest.find(root, "What would you like to do?"));
        tap(root, "Advanced");
        root = a.getWindow().getDecorView();
        assertNull(DoorsTabSmokeTest.find(root, "What would you like to do?"));
        assertNotNull(DoorsTabSmokeTest.find(root, "Trade"));
        tap(root, "Basic");
        root = a.getWindow().getDecorView();
        assertNotNull(DoorsTabSmokeTest.find(root, "What would you like to do?"));
        tap(root, Design.isDark() ? "☀" : "☾");   // the theme rebuild keeps Basic
        assertNotNull(DoorsTabSmokeTest.find(a.getWindow().getDecorView(), "What would you like to do?"));
    }
}
