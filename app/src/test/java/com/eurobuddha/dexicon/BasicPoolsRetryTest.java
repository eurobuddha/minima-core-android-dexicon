package com.eurobuddha.dexicon;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.app.AlertDialog;
import android.os.Looper;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.eurobuddha.dexicon.fill.Tokens;
import com.eurobuddha.dexicon.ui.Screen;
import com.eurobuddha.pandapools.ActivityLog;
import com.eurobuddha.pandapools.NodeApi;
import com.eurobuddha.pandapools.Pool;
import com.eurobuddha.pandapools.PoolBook;
import com.eurobuddha.pandapools.PoolRepository;
import com.eurobuddha.pandapools.PoolTxn;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.MockedConstruction;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Exercise the real page's callbacks and handler timers without sending anything to a node. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class BasicPoolsRetryTest {
    private static final String MOVED = "An input is spent, pending in another transaction, or unreadable. Refresh and verify reserves before retrying. Nothing was signed.";
    private MainActivity act;
    private BasicPools page;
    private PoolRepository repository;
    private PoolBook.Listener listener;
    private Pool pool;
    private TextView button;
    private final List<PoolTxn.Result> posts = new ArrayList<>();
    private MockedConstruction<PoolTxn> transactions;

    @Before public void setUp() throws Exception {
        AppCompatActivity activity = Robolectric.buildActivity(AppCompatActivity.class).get();
        activity.setTheme(R.style.Theme_Dexicon);
        Screen.Host host = mock(Screen.Host.class);
        when(host.activity()).thenReturn(activity);
        act = spy(new MainActivity(host));
        repository = mock(PoolRepository.class);
        doReturn(repository).when(act).pools();
        doReturn(mock(NodeApi.class)).when(act).node();
        doReturn(true).when(act).paired();
        doReturn(new BigDecimal("1000")).when(act).mxusdSendable();
        doAnswer(i -> { i.<Runnable>getArgument(0).run(); return null; }).when(act).runOnUiThread(any());
        doNothing().when(act).basicShowActivity(any());
        doAnswer(i -> { listener = i.getArgument(0); return null; }).when(repository).requestNow(any());
        transactions = mockConstruction(PoolTxn.class, (txn, context) ->
                doAnswer(i -> { posts.add(i.getArgument(2)); return null; }).when(txn).swap(any(), anyBoolean(), any()));
        page = new BasicPools(act);
        page.shown();
        pool = BasicJourneyTest.retryPool("0x01", "0x" + "ab".repeat(32), "0x" + "cd".repeat(32));
        pool.tok = Tokens.MXUSD();
        scan();
        java.lang.reflect.Field field = BasicPools.class.getDeclaredField("ctaBtn");
        field.setAccessible(true);
        button = (TextView) field.get(page);
    }

    @After public void tearDown() {
        if (page != null) page.close();
        if (transactions != null) transactions.close();
    }

    private void scan() { listener.onPools(Collections.singletonList(pool)); }

    private void swap() throws Exception {
        java.lang.reflect.Method method = BasicPools.class.getDeclaredMethod("swap", BigDecimal.class, boolean.class);
        method.setAccessible(true);
        method.invoke(page, new BigDecimal("4"), false);
    }

    private void advance(long ms) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)); }

    private String dialogMessage() {
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        return Shadows.shadowOf(dialog).getMessage().toString();
    }

    private void assertStopped(String reason) {
        assertFalse(page.busy());
        assertFalse(button.getText().toString().contains("re-pricing"));
        assertFalse(button.getText().toString().contains("Swapping"));
        List<ActivityLog.Entry> log = ActivityLog.list(act);
        assertEquals(1, log.size());
        assertEquals(reason, log.get(0).failMsg);
        assertTrue(dialogMessage(), dialogMessage().contains(reason));
    }

    @Test public void onlyChangedPoolCoinsResendAndEveryAttemptPinsItsOwnCoins() throws Exception {
        swap();
        assertEquals("Swapping…", button.getText().toString());
        posts.get(0).onFailed(MOVED);
        assertEquals("Pool price moved · re-pricing…", button.getText().toString());
        scan();
        pool.reserveM = pool.reserveM.multiply(BigDecimal.TEN);
        scan();
        listener.onError("scan failed");
        assertEquals(1, posts.size());
        pool.coinidM = "0x" + "ef".repeat(32);
        scan();
        assertEquals(2, posts.size());
        assertEquals("Swapping…", button.getText().toString());
        scan();
        assertEquals(2, posts.size());
        posts.get(1).onFailed(MOVED);
        scan();
        assertEquals(2, posts.size());
        pool.coinidT = "0x" + "12".repeat(32);
        scan();
        assertEquals(3, posts.size());
        posts.get(2).onPosted("0x" + "34".repeat(32));
        assertFalse(page.busy());
        assertEquals(1, ActivityLog.list(act).size());
        assertFalse(ActivityLog.list(act).get(0).failed);
    }

    @Test public void deterministicFailureIsShownAndLoggedImmediately() throws Exception {
        swap();
        String reason = "This transaction needs 21 inputs; the mobile limit is 20. Consolidate coins or use fewer pools. Nothing was posted.";
        posts.get(0).onFailed(reason);
        assertStopped(reason);
        advance(BasicPools.REPRICE_FOR_MS);
        scan();
        assertEquals(1, posts.size());
        assertEquals(1, ActivityLog.list(act).size());
    }

    @Test public void uncertainWriteEndsImmediatelyAndNeverResends() throws Exception {
        swap();
        posts.get(0).onFailed(NodeApi.ERR_WRITE_UNCERTAIN);
        assertStopped(NodeApi.ERR_WRITE_UNCERTAIN);
        assertFalse(ActivityLog.list(act).get(0).failed);
        pool.coinidM = "0x" + "ef".repeat(32);
        scan();
        advance(BasicPools.REPRICE_FOR_MS);
        assertEquals(1, posts.size());
    }

    @Test public void noScanCallbackStillExpiresAtFiveMinutes() throws Exception {
        swap(); posts.get(0).onFailed(MOVED);
        advance(BasicPools.REPRICE_FOR_MS - 1);
        assertTrue(page.busy());
        advance(1);
        assertStopped("The pool kept moving for 5 minutes. Nothing was spent.");
        clearInvocations(repository);
        advance(20_000);
        verify(repository, never()).refresh();
        assertEquals(1, posts.size());
    }

    @Test public void closeCancelsWaitingRetryAndIgnoresLateScans() throws Exception {
        swap(); posts.get(0).onFailed(MOVED);
        page.close();
        verify(repository).unsubscribe(listener);
        assertStopped("The swap stopped before it was sent; nothing was spent.");
        clearInvocations(repository);
        pool.coinidM = "0x" + "ef".repeat(32);
        scan();
        advance(BasicPools.REPRICE_FOR_MS);
        verify(repository, never()).refresh();
        assertEquals(1, posts.size());
        assertEquals(1, ActivityLog.list(act).size());
    }

    @Test public void inFlightSuccessWinsAfterCloseAndDeadline() throws Exception {
        swap();
        page.close();
        advance(BasicPools.REPRICE_FOR_MS);
        assertTrue(page.busy());
        assertTrue(ActivityLog.list(act).isEmpty());
        String txpowid = "0x" + "34".repeat(32);
        posts.get(0).onPosted(txpowid);
        assertFalse(page.busy());
        assertEquals(txpowid, ActivityLog.list(act).get(0).txpowid);
        assertFalse(ActivityLog.list(act).get(0).failed);
        assertEquals(1, posts.size());
    }

    @Test public void inFlightFailureAfterDeadlineEndsRatherThanRetrying() throws Exception {
        swap();
        advance(BasicPools.REPRICE_FOR_MS);
        assertTrue(page.busy());
        assertTrue(ActivityLog.list(act).isEmpty());
        posts.get(0).onFailed(MOVED);
        assertStopped(MOVED);
        pool.coinidM = "0x" + "ef".repeat(32);
        scan();
        assertEquals(1, posts.size());
    }

    @Test public void closeDuringPostPreventsRetryOnItsLaterFailure() throws Exception {
        swap(); page.close();
        posts.get(0).onFailed(MOVED);
        assertStopped(MOVED);
        advance(BasicPools.REPRICE_FOR_MS);
        assertEquals(1, posts.size());
    }
}
