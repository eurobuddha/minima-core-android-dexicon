package com.eurobuddha.dexicon;

import com.eurobuddha.dexicon.ui.Ui;
import android.app.AlertDialog;
import android.content.Context;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.eurobuddha.dexicon.fill.Tokens;
import com.eurobuddha.pandapools.ActivityLog;
import com.eurobuddha.pandapools.Pool;
import com.eurobuddha.pandapools.PoolBook;
import com.eurobuddha.pandapools.PoolRouter;
import com.eurobuddha.pandapools.PoolTxn;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * BASIC › ② Pools: MINIMA for MxUSD at today's price. The same route + transaction as PandaPools' Swap screen
 * ({@link PoolRouter#route}, {@link PoolTxn#swap}, its activity log), only on the pools whose token IS MxUSD by id —
 * never one that merely calls itself that. Buy MINIMA is the first, default tab.
 */
final class BasicPools {
    /** Over this price impact the order is big for the pools: ③ Exchange, at your own price, is suggested instead. */
    static final BigDecimal BIG_IMPACT_PCT = new BigDecimal("3");

    private final MainActivity act;
    private final LinearLayout root, sideRow, status;
    private final EditText amount;
    private final TextView payCoin, avail, getAmt, getCoin, rate, explain, ctaBtn;
    private final List<Pool> pools = new ArrayList<>();
    /** Owner (2 Dec 2026): a swap never stops because a pool moved. It is re-priced on a fresh scan and sent again, until this long has passed. */
    static final long REPRICE_FOR_MS = 5 * 60_000L;
    /** While the page is open the pools are rescanned this often, so the quote follows the pool price. */
    static final long RESCAN_MS = 15_000L;

    private boolean buy = true, posting, scanned, retryOnScan;
    private long lastScan, giveUpAt;
    private BigDecimal pendingIn;
    private boolean pendingDir;
    private final PoolBook.Listener listener = new PoolBook.Listener() {
        @Override public void onPools(List<Pool> all) {
            pools.clear();
            for (Pool p : all) if (p.tok != null && p.tok.equalsIgnoreCase(Tokens.MXUSD())) pools.add(p);
            scanned = true;
            if (retryOnScan) { retryOnScan = false; attempt(); } else quote();
        }
        @Override public void onError(String msg) { scanned = true; if (retryOnScan) { retryOnScan = false; attempt(); } }
    };

    BasicPools(MainActivity act) {
        this.act = act;
        Context c = act;
        root = BasicView.page(c);
        root.addView(BasicView.venueHead(c, "②", "Pools", "Swap MxUSD for MINIMA at today's price", "EASIEST"), Ui.wide(c, 2, 12));
        sideRow = new LinearLayout(c);
        root.addView(sideRow, Ui.wide(c, 0, 12));
        LinearLayout card = BasicView.card(c, 20, 16);
        card.addView(BasicView.text(c, "You pay", 12.5f, Design.DIM(), Design.sans()));
        LinearLayout payRow = new LinearLayout(c); payRow.setGravity(Gravity.CENTER_VERTICAL);
        amount = amountInput(c);
        payRow.addView(amount, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        payCoin = pill(c);
        payRow.addView(payCoin);
        card.addView(payRow);
        avail = BasicView.text(c, "", 12f, Design.DIM(), Design.sans());
        avail.setMinHeight(Design.dp(c, 32)); avail.setGravity(Gravity.CENTER_VERTICAL);
        avail.setOnClickListener(v -> { BigDecimal all = buy ? act.mxusdSendable() : act.minimaSendable(); if (all.signum() > 0) amount.setText(all.stripTrailingZeros().toPlainString()); });
        card.addView(avail);
        card.addView(BasicView.divider(c, 8, 12));
        card.addView(BasicView.text(c, "You get", 12.5f, Design.DIM(), Design.sans()));
        LinearLayout getRow = new LinearLayout(c); getRow.setGravity(Gravity.CENTER_VERTICAL);
        getAmt = BasicView.text(c, "0", 30f, Design.IN(), Design.monoBold());
        getRow.addView(getAmt, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        getCoin = pill(c);
        getRow.addView(getCoin);
        card.addView(getRow);
        rate = BasicView.text(c, "", 13f, Design.TEXT(), Design.sansBold());
        card.addView(rate);
        root.addView(card, Ui.wide(c, 0, 12));
        explain = BasicView.sub(c, "");
        root.addView(explain, Ui.wide(c, 0, 10));
        status = new LinearLayout(c); status.setOrientation(LinearLayout.VERTICAL);
        root.addView(status, Ui.wide(c, 0, 12));
        ctaBtn = BasicView.cta(c, "", false);
        ctaBtn.setOnClickListener(v -> confirm());
        root.addView(ctaBtn);
        amount.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int d) {}
            public void onTextChanged(CharSequence s, int a, int b, int d) {}
            public void afterTextChanged(Editable e) { quote(); }
        });
    }

    View root() { return root; }
    boolean busy() { return posting; }

    /** The page came into view: serve the cached scan at once, then rescan (as PandaPools' onShown). */
    void shown() { if (act.pools() != null) { lastScan = System.currentTimeMillis(); act.pools().requestNow(listener); } }
    /** The views are being rebuilt (theme): stop listening so the old page is not kept alive. */
    void close() { if (act.pools() != null) act.pools().unsubscribe(listener); }

    void open(Boolean b) { if (b != null && b != buy) { buy = b; amount.setText(""); } render(); }

    /** Today's MxUSD per MINIMA across the MxUSD pools (Σ token ÷ Σ MINIMA), or null before the first scan. */
    BigDecimal spot() {
        BigDecimal p = com.eurobuddha.pandapools.VirtualCurve.aggregatePrice(pools);
        return p.signum() > 0 ? p : null;
    }

    void render() {
        Context c = act;
        if (act.pools() != null && System.currentTimeMillis() - lastScan > RESCAN_MS) { lastScan = System.currentTimeMillis(); act.pools().refresh(); }   // the quote follows the pools
        sideRow.removeAllViews();
        sideRow.addView(BasicView.toggle(c, "Buy MINIMA", "Sell MINIMA", buy ? 0 : 1, true, i -> { buy = i == 0; amount.setText(""); render(); }),
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        payCoin.setText(buy ? "MxUSD" : "MINIMA");
        getCoin.setText(buy ? "MINIMA" : "MxUSD");
        avail.setText(act.paired() ? "Available " + BasicView.amount(buy ? act.mxusdSendable() : act.minimaSendable(), 2) + "  ·  tap to use all" : "");
        quote();
    }

    private static BigDecimal parse(String s) {
        try { return s == null || s.trim().isEmpty() ? null : new BigDecimal(s.trim()); } catch (NumberFormatException e) { return null; }
    }

    /** Price impact in percent, as PandaPools' SwapView works it out. */
    static BigDecimal impact(PoolRouter.Route r) {
        if (r.spotBefore == null || r.spotBefore.signum() == 0) return BigDecimal.ZERO;
        return r.effPrice.subtract(r.spotBefore).abs().divide(r.spotBefore, 6, RoundingMode.HALF_UP).multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP);
    }

    static String poolPrice(BigDecimal price) {
        return price.round(new MathContext(4, RoundingMode.DOWN)).stripTrailingZeros().toPlainString();
    }

    static String quotedPrice(PoolRouter.Route route) {
        return "Quoted pool price · 1 MINIMA ≈ " + poolPrice(route.effPrice) + " MxUSD";
    }

    private void quote() {
        Context c = act;
        status.removeAllViews();
        BigDecimal sp = spot();
        rate.setText(act.paired() && sp != null && amount.length() == 0
                ? "Pool price · 1 MINIMA ≈ " + poolPrice(sp) + " MxUSD" : "");
        BigDecimal in = parse(amount.getText().toString());
        boolean ok = false;
        PoolRouter.Route r = null;
        explain.setText((buy ? "Swap straight against the pools at today's price." : "Sell MINIMA to the pools for MxUSD at today's price.")
                + " Settles in about a minute. If the pool price moves first, Dexicon re-prices your swap and sends it at the best price then.");
        if (!act.paired()) {
            getAmt.setText("—");
            status.addView(BasicView.note(c, "Connect your node to swap. Open " + NodeApi.nodeApp(act)[1] + " and enable Dexicon under Apps.", null, null, false));
        } else if (pools.isEmpty()) {
            getAmt.setText("—");
            status.addView(BasicView.note(c, scanned ? "No MxUSD pools are live right now. Try ③ Exchange to set your own price." : "Finding the pools…",
                    scanned ? "Open Exchange" : null, () -> act.basicGo(BasicView.EXCHANGE, buy, false), false));
        } else if (in == null || in.signum() <= 0) {
            getAmt.setText("0");
        } else if (!(r = PoolRouter.route(new ArrayList<>(pools), !buy, in)).ok) {
            getAmt.setText("—");
            status.addView(BasicView.note(c, "That's more than the pools can take at once. Try a smaller amount, or set your own price on ③ Exchange.",
                    "Open Exchange", () -> act.basicGo(BasicView.EXCHANGE, buy, false), false));
        } else {
            getAmt.setText(BasicView.amount(r.totalOut, buy ? 2 : 4));
            rate.setText(quotedPrice(r));
            BigDecimal have = buy ? act.mxusdSendable() : act.minimaSendable();
            BigDecimal imp = impact(r);
            if (r.totalIn.compareTo(have) > 0) {
                status.addView(BasicView.note(c, "Not enough " + (buy ? "MxUSD" : "MINIMA") + ". You have " + BasicView.amount(have, 2) + ".",
                        buy ? "Swap MxUSD with USDT" : "Add funds", () -> { if (buy) act.basicGo(BasicView.ATOMIX, true, false); else BasicView.addFunds(act); }, true));
            } else if (imp.compareTo(BIG_IMPACT_PCT) > 0) {
                ok = true;
                status.addView(BasicView.note(c, "Big order for the pools: the price moves " + imp.toPlainString() + "%. Setting your own price on ③ Exchange may get you more.",
                        "Open Exchange", () -> act.basicGo(BasicView.EXCHANGE, buy, false), true));
            } else {
                ok = true;
                status.addView(BasicView.text(c, "✓ Price moves " + imp.toPlainString() + "%    ✓ Pool fee 0.5%, included", 12.5f, Design.IN(), Design.sans()));
            }
        }
        ok = ok && !posting;
        ctaBtn.setText(posting ? (retryOnScan ? "Pool price moved · re-pricing…" : "Swapping…") : (buy ? "Buy" : "Sell") + (ok && r != null ? " " + BasicView.amount(buy ? r.totalOut : r.totalIn, 2) : "") + " MINIMA");
        ctaBtn.setAlpha(ok ? 1f : 0.45f);
        ctaBtn.setEnabled(ok);
    }

    private void confirm() {
        if (posting || pools.isEmpty()) return;
        final boolean dir = !buy;   // PoolRouter: minimaToToken
        BigDecimal in = parse(amount.getText().toString());
        if (in == null || in.signum() <= 0) return;
        final PoolRouter.Route r = PoolRouter.route(new ArrayList<>(pools), dir, in);   // the pools being confirmed are pinned in r
        if (!r.ok) { act.toast("That's more than the pools can take at once."); return; }
        String pay = BasicView.amount(r.totalIn, 8) + (dir ? " MINIMA" : " MxUSD"), get = BasicView.amount(r.totalOut, 8) + (dir ? " MxUSD" : " MINIMA");
        Context c = act;
        LinearLayout box = new LinearLayout(c); box.setOrientation(LinearLayout.VERTICAL);
        int pd = Design.dp(c, 20); box.setPadding(pd, Design.dp(c, 8), pd, Design.dp(c, 4));
        box.addView(row(c, "You pay", pay, Design.TEXT()));
        box.addView(row(c, "You get about", get, Design.IN()));
        box.addView(BasicView.text(c, quotedPrice(r), 13.5f, Design.TEXT(), Design.sansBold()));
        box.addView(row(c, "Price moves", impact(r).toPlainString() + "%", Design.TEXT()));
        box.addView(row(c, "Time", "about 1 minute", Design.TEXT()));
        box.addView(BasicView.sub(c, "If the pool price moves before your swap goes in, Dexicon re-prices it and swaps at the best price then."), Ui.wide(c, 10, 0));
        act.track(new AlertDialog.Builder(c, Design.dialogTheme()).setTitle(dir ? "Sell MINIMA" : "Buy MINIMA").setView(box)
                .setPositiveButton("Swap", (d, w) -> swap(r.totalIn, dir)).setNegativeButton("Cancel", null).show());
    }

    /** Owner (2 Dec 2026): a moved pool is not a reason to stop. Only a failure that proves nothing went out is retried.
     *  Never "Node rejected txnpost": TxPost also reports a txnpost left PENDING (awaiting approval on the node) that way —
     *  it may still go out, and a re-priced resend on fresh coins would then trade twice. */
    static boolean repriceable(String m) {
        if (m == null || com.eurobuddha.pandapools.NodeApi.ERR_WRITE_UNCERTAIN.equals(m)) return false;
        String l = m.toLowerCase(java.util.Locale.ROOT);
        return l.contains("nothing was signed") || l.contains("nothing was posted") || l.contains("nothing was broadcast")
                || l.contains("already in another queued transaction");
    }

    /** PandaPools SwapView.doSwap, with its receipt line — the transaction id stays in the log for Advanced, never shown here.
     *  The amount you pay is kept; the route is worked out again on the pools as they are now, each time it is sent. */
    private void swap(BigDecimal in, boolean dir) {
        if (posting) return;
        if (act.node() == null) { act.toast("The node is not ready yet - try again in a moment"); return; }
        posting = true; pendingIn = in; pendingDir = dir; giveUpAt = System.currentTimeMillis() + REPRICE_FOR_MS;
        quote();
        attempt();
    }

    private void attempt() {
        if (!posting) return;
        final boolean dir = pendingDir;
        final PoolRouter.Route r = pools.isEmpty() ? null : PoolRouter.route(new ArrayList<>(pools), dir, pendingIn);
        if (r == null || !r.ok) { retry("the pools could not take it just now"); return; }
        final String summary = "−" + r.totalIn.setScale(8, RoundingMode.DOWN).stripTrailingZeros().toPlainString() + (dir ? " MINIMA" : " MxUSD")
                + "  ·  +" + r.totalOut.setScale(8, RoundingMode.DOWN).stripTrailingZeros().toPlainString() + (dir ? " MxUSD" : " MINIMA");
        new PoolTxn(act.node()).swap(r, dir, new PoolTxn.Result() {
            @Override public void onPosted(String txpowid) {
                ActivityLog.record(act, ActivityLog.SWAP, summary, txpowid, act.chainBlock());
                act.runOnUiThread(() -> {
                    posting = false; amount.setText("");
                    act.pools().refresh();
                    act.basicShowActivity(null);
                });
            }
            @Override public void onFailed(String message) {
                act.runOnUiThread(() -> {
                    if (repriceable(message)) { retry(message); return; }
                    ActivityLog.recordFailed(act, ActivityLog.SWAP, summary, message);
                    failed(message);
                });
            }
        });
    }

    /** The pool moved (or was busy): rescan, re-price, send again, until REPRICE_FOR_MS has passed. */
    private void retry(String why) {
        if (System.currentTimeMillis() > giveUpAt) { failed(why); return; }
        retryOnScan = true;
        quote();
        act.uiHandler().postDelayed(() -> { if (act.pools() != null) act.pools().refresh(); else attempt(); }, 4_000);
    }

    private void failed(String message) {
        posting = false; retryOnScan = false; quote();
        boolean unsure = com.eurobuddha.pandapools.NodeApi.ERR_WRITE_UNCERTAIN.equals(message);
        act.track(new AlertDialog.Builder(act, Design.dialogTheme())
                .setTitle(unsure ? "Not sure it went through" : "The swap didn't go through")
                .setMessage(unsure ? "Your node didn't confirm the swap. Check Activity in a minute before trying again."
                                   : message + (repriceable(message) ? "\n\nNothing was spent." : ""))
                .setPositiveButton("OK", null).show());
        act.repaint();
    }

    // ---- small pieces shared with the other Basic pages ----

    static EditText amountInput(Context c) {
        EditText e = new EditText(c);
        MarketTab.decimalInput(e, false);
        e.setHint("0");
        e.setHintTextColor(Design.DIM2());
        e.setTextColor(Design.TEXT());
        e.setTypeface(Design.monoBold());
        e.setTextSize(30f);
        e.setBackground(null);
        e.setPadding(0, Design.dp(c, 4), 0, Design.dp(c, 4));
        e.setSingleLine(true);
        e.setSelectAllOnFocus(false);
        return e;
    }

    private static TextView pill(Context c) {
        TextView t = BasicView.text(c, "", 14f, Design.TEXT(), Design.sansBold());
        t.setBackground(Design.roundBg(c, Design.SURFACE2(), 14));
        t.setPadding(Design.dp(c, 12), Design.dp(c, 8), Design.dp(c, 12), Design.dp(c, 8));
        return t;
    }

    static LinearLayout row(Context c, String k, String v, int color) {
        LinearLayout r = new LinearLayout(c); r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, Design.dp(c, 9), 0, Design.dp(c, 9));
        r.addView(BasicView.text(c, k, 13.5f, Design.DIM(), Design.sans()), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView val = BasicView.text(c, v, 14f, color, Design.monoBold());
        val.setGravity(Gravity.END);
        r.addView(val);
        return r;
    }
}
