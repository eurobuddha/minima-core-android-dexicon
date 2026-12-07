// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewRevealMarkerWriteTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.os.Handler;

import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.comms.NodeApi;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.web3j.crypto.Credentials;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Third review of 0.2.73 (commit 1591e401191f41c620042630d907a1a5e7cd4a92), F3 (high): the first reveal recorded its
 * exposure through SwapDb.logEvent, which ignores a failed SQLite insert — the claim was dispatched with no durable record,
 * and a process that died before the answer restarted believing the secret private. The marker is now a checked write:
 * when it does not reach the database, the post is not dispatched. Real SwapDb (SQLite under Robolectric), a trigger that
 * makes the insert fail, the real MinimaHtlc claim and engine.
 */
@RunWith(RobolectricTestRunner.class) @Config(sdk = 33, manifest = Config.NONE)
public class ReviewRevealMarkerWriteTest {
    static final String HASH = "0x" + "44".repeat(32), SECRET = "0x" + "33".repeat(32);
    Context context; SwapDb db; SQLiteOpenHelper helper; SwapEngine engine;
    final List<String> sent = new ArrayList<>();

    @Before public void setUp() throws Exception {
        SwapEngine.clearRetryMarkersForTest();
        com.eurobuddha.comms.SignGate.resetForTest();
        context = RuntimeEnvironment.getApplication(); context.deleteDatabase("atomix.db");
        db = new SwapDb(context);
        Field f = SwapDb.class.getDeclaredField("helper"); f.setAccessible(true); helper = (SQLiteOpenHelper) f.get(db);
        SwapDb.Swap s = new SwapDb.Swap(); s.hash = HASH; s.role = "INITIATOR"; s.status = SwapDb.ST_LOCKED;
        s.direction = "ERC20_TO_MINIMA"; s.buyToken = com.eurobuddha.atomix.TradingContext.MXUSDT.coinLabel;
        db.prepareInitiator(s, SECRET, "4.95", "minima");
        EthWallet wallet = mock(EthWallet.class);
        when(wallet.address()).thenReturn("0x" + "12".repeat(20));
        when(wallet.creds()).thenReturn(Credentials.create("01"));
        engine = new SwapEngine(mock(NodeApi.class), htlc(), db, wallet, mock(Handler.class), mock(SwapEngine.Notifier.class));
        EthRpc rpc = mock(EthRpc.class);
        when(rpc.latestBlockTimestamp()).thenReturn(System.currentTimeMillis() / 1000);
        engine.setNetwork(rpc, EthNet.MAINNET);
        engine.setMyMinimaPk("0xAAAA");
    }
    @After public void tearDown() { SwapEngine.clearRetryMarkersForTest(); engine.shutdown(); helper.close(); context.deleteDatabase("atomix.db"); }

    /** A node that answers every command (tip 100) and checks an authorization on dispatch, as NodeApi does. */
    private MinimaHtlc htlc() throws Exception {
        NodeApi node = mock(NodeApi.class);
        org.mockito.stubbing.Answer<Object> reply = inv -> {
            String command = inv.getArgument(0);
            NodeApi.Cb cb = inv.getArgument(inv.getArguments().length - 1);
            if (inv.getArguments().length == 3 && !((BooleanSupplier) inv.getArgument(1)).getAsBoolean()) { cb.onError(NodeApi.ERR_COMMAND_CHANGED); return null; }
            sent.add(command);
            cb.onResult(new JSONObject().put("status", true).put("response", new JSONObject().put("txpowid", "0x" + "ab".repeat(32))
                    .put("block", "100").put("miniaddress", "MxMYADDR").put("publickey", "0xAAAA")
                    .put("valid", new JSONObject().put("basic", true).put("mmrproofs", true).put("scripts", 1))
                    .put("validamounts", true).put("allsignaturesvalid", true).put("validtransaction", true)));
            return null;
        };
        doAnswer(reply).when(node).cmd(anyString(), any(NodeApi.Cb.class));
        doAnswer(reply).when(node).cmd(anyString(), any(BooleanSupplier.class), any(NodeApi.Cb.class));
        MinimaHtlc htlc = new MinimaHtlc(node);
        htlc.setup("MxMYADDR", "0xAAAA", new MinimaHtlc.SetupCb() {
            @Override public void ok(String a, String p) { }
            @Override public void err(String m) { throw new AssertionError(m); }
        });
        sent.clear();
        return htlc;
    }

    private static JSONObject coin() throws Exception {
        return new JSONObject().put("coinid", "0x" + "c1".repeat(32)).put("tokenid", MinimaHtlc.USDT_TOKENID).put("tokenamount", "4.95")
                .put("state", new JSONObject().put("0", "0x0B0B").put("1", "1").put("2", "[minima]").put("6", "0x01")
                        .put("3", "200").put("4", "0xAAAA").put("5", HASH));
    }

    @Test public void aRevealWhoseMarkerDoesNotReachTheDiskIsNotDispatched() throws Exception {
        SQLiteDatabase sql = helper.getWritableDatabase();
        // the disk refuses the exposure record (either name: this commit's attempt marker, or 1591e40's)
        sql.execSQL("CREATE TRIGGER fixture_full BEFORE INSERT ON events WHEN NEW.event IN ('REVEAL_TRIED','SECRET_REVEALED') BEGIN SELECT RAISE(ABORT,'disk full'); END");
        try { engine.checkCanSwapCoin(coin(), 100); } catch (RuntimeException androidLog) { }
        assertFalse("no post without its record: " + sent, sent.stream().anyMatch(c -> c.startsWith("txnpost ")));
        assertTrue("the built transaction is deleted: " + sent, sent.stream().anyMatch(c -> c.startsWith("txndelete ")));
    }

    @Test public void withTheMarkerOnDiskTheRevealGoes() throws Exception {
        try { engine.checkCanSwapCoin(coin(), 100); } catch (RuntimeException androidLog) { }
        assertTrue(sent.toString(), sent.stream().anyMatch(c -> c.startsWith("txnpost ")));
    }
}
