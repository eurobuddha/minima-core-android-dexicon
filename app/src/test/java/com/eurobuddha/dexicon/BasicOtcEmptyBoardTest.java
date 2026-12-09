package com.eurobuddha.dexicon;

import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.dexicon.ui.Screen;
import com.eurobuddha.dexicon.doors.DoorHost;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedStatic;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.HashMap;

/** 0.4.0: Basic › AtomiX › Private deals with no provider online and no deal stayed blank (an empty board's signature
 *  equalled the reset ""), so the page never said "No providers online right now". */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class BasicOtcEmptyBoardTest {

    private static boolean shows(View v, String text) {
        if (v instanceof TextView && ((TextView) v).getText().toString().contains(text)) return true;
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) if (shows(((ViewGroup) v).getChildAt(i), text)) return true;
        return false;
    }

    @Test public void anEmptyBoardStillDrawsThePage() throws Exception {
        AppCompatActivity activity = Robolectric.buildActivity(AppCompatActivity.class).get();
        activity.setTheme(R.style.Theme_Dexicon);
        Screen.Host screen = mock(Screen.Host.class);
        when(screen.activity()).thenReturn(activity);
        MainActivity act = spy(new MainActivity(screen));
        doReturn(true).when(act).paired();
        DoorHost host = mock(DoorHost.class);
        when(host.ready()).thenReturn(true);
        when(host.market()).thenReturn(TradingContext.MINIMA);
        when(host.otcBoard()).thenReturn(new HashMap<>());
        when(host.otcDeals()).thenReturn(new ArrayList<>());
        try (MockedStatic<DoorHost> doors = mockStatic(DoorHost.class)) {
            doors.when(() -> DoorHost.get(any())).thenReturn(host);
            BasicAtomix page = new BasicAtomix(act);
            page.open(null, true);
            java.lang.reflect.Field f = BasicAtomix.class.getDeclaredField("otcBox");
            f.setAccessible(true);
            LinearLayout otcBox = (LinearLayout) f.get(page);
            assertTrue("Private deals drew nothing", otcBox.getChildCount() > 0);
            assertTrue(shows(otcBox, "No providers online right now"));
            assertTrue(shows(page.root(), "No providers online right now"));
        }
    }
}
