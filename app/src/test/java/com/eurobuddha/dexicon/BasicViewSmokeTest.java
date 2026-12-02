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

    /** Every bare View in a Basic page is a hairline: measured at phone size it stays ≤ 2dp tall (0.3.88 had a divider fill the Pools card). */
    @Test public void hairlinesStayHairlines() {
        MainActivity a = DoorsTabSmokeTest.launch(true);
        for (View page : new View[]{ a.basicPools().root(), a.basicExchange().root(), a.basicAtomix().root() }) {
            page.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2280, View.MeasureSpec.AT_MOST));
            page.layout(0, 0, 1080, page.getMeasuredHeight());
            assertHairlines(page, Design.dp(a, 2));
        }
    }

    private static void assertHairlines(View v, int max) {
        if (v.getClass() == View.class) assertTrue("a bare View is " + v.getHeight() + "px tall", v.getHeight() <= max);
        if (v instanceof android.view.ViewGroup) for (int i = 0; i < ((android.view.ViewGroup) v).getChildCount(); i++) assertHairlines(((android.view.ViewGroup) v).getChildAt(i), max);
    }

    @Test public void basicOpensEveryPageAndSwitchesToAdvancedAndBack() {
        MainActivity a = DoorsTabSmokeTest.launch(true);
        View root = a.getWindow().getDecorView();
        assertNotNull(DoorsTabSmokeTest.find(root, "What would you like to do?"));
        assertNotNull(DoorsTabSmokeTest.find(root, "Swap MxUSD with USDT"));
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
