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

import com.eurobuddha.atomix.IdentityWatch;
import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.EthHtlc;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.atomix.swap.OtcController;
import com.eurobuddha.atomix.swap.OtcDb;
import com.eurobuddha.atomix.swap.OtcOffer;
import com.eurobuddha.dexicon.doors.DoorHost;
import com.eurobuddha.dexicon.doors.DoorPlan;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/**
 * BASIC › ① AtomiX. Two tabs: "Swap USDT ⇄ MxUSD" (USDT → MxUSD / MxUSD → USDT, on AtomiX's MxUSD market) and "Private deals"
 * (MINIMA straight for USDT with a provider, on its MINIMA market). Every trade goes through what Advanced's ① calls —
 * {@link DoorPlan#buildSweepPlan}, {@link DoorsTab#fundsCheck}, {@link DoorHost#take}, the OTC controller — unchanged.
 */
final class BasicAtomix {
    private final MainActivity act;
    private final DoorHost host;
    private final LinearLayout root, tabs, body;
    private boolean otc;
    private boolean sell;   // MxUSD → USDT
    // the swap form, built once so a repaint never interrupts typing
    private final LinearLayout swapBox, sideRow, status;
    private final EditText amount;
    private final TextView payCoin, avail, getAmt, getCoin, rate, explain, ctaBtn;
    private String otcSig = "";
    private final LinearLayout otcBox;

    BasicAtomix(MainActivity act) {
        this.act = act;
        this.host = DoorHost.get(act);
        Context c = act;
        root = BasicView.page(c);
        root.addView(BasicView.venueHead(c, "①", "AtomiX", "Move dollars between Ethereum and Minima", null), Ui.wide(c, 2, 12));
        tabs = new LinearLayout(c);
        root.addView(tabs, Ui.wide(c, 0, 14));
        body = new LinearLayout(c); body.setOrientation(LinearLayout.VERTICAL);
        root.addView(body);

        swapBox = new LinearLayout(c); swapBox.setOrientation(LinearLayout.VERTICAL);
        sideRow = new LinearLayout(c);
        swapBox.addView(sideRow, Ui.wide(c, 0, 12));
        LinearLayout card = BasicView.card(c, 20, 16);
        card.addView(BasicView.text(c, "You pay", 12.5f, Design.DIM(), Design.sans()));
        LinearLayout payRow = new LinearLayout(c); payRow.setGravity(Gravity.CENTER_VERTICAL);
        amount = BasicPools.amountInput(c);
        payRow.addView(amount, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        payCoin = coinPill(c);
        payRow.addView(payCoin);
        card.addView(payRow);
        avail = BasicView.text(c, "", 12f, Design.DIM(), Design.sans());
        avail.setMinHeight(Design.dp(c, 32)); avail.setGravity(Gravity.CENTER_VERTICAL);
        avail.setOnClickListener(v -> {   // tap: use it all
            String all = sell ? host.coinBalance(TradingContext.MXUSDT) : host.usdtRaw == null ? null : EthWallet.format(host.usdtRaw, 6, 6);
            if (all != null) amount.setText(DoorPlan.legMinima(DoorPlan.parseD(all.replace(",", ""), 0)));
        });
        card.addView(avail);
        card.addView(BasicView.divider(c, 12, 12));
        card.addView(BasicView.text(c, "You get about", 12.5f, Design.DIM(), Design.sans()));
        LinearLayout getRow = new LinearLayout(c); getRow.setGravity(Gravity.CENTER_VERTICAL);
        getAmt = BasicView.text(c, "0", 30f, Design.IN(), Design.monoBold());
        getRow.addView(getAmt, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        getCoin = coinPill(c);
        getRow.addView(getCoin);
        card.addView(getRow);
        rate = BasicView.text(c, "", 12f, Design.DIM(), Design.sans());
        card.addView(rate);
        swapBox.addView(card, Ui.wide(c, 0, 12));
        explain = BasicView.sub(c, "");
        swapBox.addView(explain, Ui.wide(c, 0, 10));
        status = new LinearLayout(c); status.setOrientation(LinearLayout.VERTICAL);
        swapBox.addView(status, Ui.wide(c, 0, 12));
        ctaBtn = BasicView.cta(c, "", true);
        ctaBtn.setOnClickListener(v -> review());
        swapBox.addView(ctaBtn);
        otcBox = new LinearLayout(c); otcBox.setOrientation(LinearLayout.VERTICAL);
        amount.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int d) {}
            public void onTextChanged(CharSequence s, int a, int b, int d) {}
            public void afterTextChanged(Editable e) { quote(); }
        });
    }

    View root() { return root; }

    /** Arrive from Home: which tab, and for a swap which way (buy == null: as it was). */
    void open(Boolean buy, boolean privateDeals) {
        otc = privateDeals;
        if (!privateDeals && buy != null) { boolean s = !buy; if (s != sell) { sell = s; amount.setText(""); } }
        otcSig = "";
        useMarket(want(), true);
        render();
    }

    private TradingContext want() { return otc ? TradingContext.MINIMA : TradingContext.MXUSDT; }

    /** Put AtomiX on the market this tab trades — only when nothing would be left behind (no live market, no open deal). */
    private String useMarket(TradingContext m, boolean act0) {
        if (host.market() == m) return null;
        if (host.switching()) return "One moment, AtomiX is switching markets.";
        if (host.makerLive() || host.otcOpen(host.market()) || host.withdrawalPending(host.market()))
            return "You have a market or a private deal open on AtomiX's " + DoorPlan.coin(host.market()) + " side. Finish it, or switch in Advanced.";
        if (!act0) return "";
        String err = host.switchMarket(m, act::repaint);
        return err == null ? "One moment, AtomiX is switching markets." : err;
    }

    private String shellSig = "";

    void render() {
        Context c = act;
        String blocked = !act.paired() ? "Connect your node to swap. Open " + NodeApi.nodeApp(act)[1] + " and enable Dexicon under Apps."
                : !host.ready() ? "Setting up AtomiX on your node. The first start takes a minute or two."
                : IdentityWatch.halted() ? "AtomiX is paused: your node's keys changed. Open Advanced to see what to do."
                : host.gated() ? "Trading is off while AtomiX or PandaPools is also installed on this phone. Open Advanced for the details."
                : null;
        if (blocked == null && host.market() != want()) { String m = useMarket(want(), false); blocked = m == null || m.isEmpty() ? "One moment, AtomiX is switching markets." : m; }
        String key = otc + "|" + sell + "|" + blocked;
        if (!key.equals(shellSig)) {   // rebuild only when the page's shape changes: a repaint never takes the amount field's focus
            shellSig = key;
            tabs.removeAllViews();
            tabs.addView(BasicView.toggle(c, "Swap USDT ⇄ MxUSD", "Private deals", otc ? 1 : 0, false, i -> {
                otc = i == 1; otcSig = ""; useMarket(want(), true); render();
            }), new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            body.removeAllViews();
            if (blocked != null) {
                boolean adv = IdentityWatch.halted() || host.gated();
                boolean canSwitch = host.market() != want() && !host.switching() && !host.makerLive() && !host.otcOpen(host.market()) && !host.withdrawalPending(host.market());
                body.addView(BasicView.note(c, blocked, adv ? "Open Advanced" : canSwitch ? "Switch now" : null, () -> {
                    if (adv) act.setBasic(false, MainActivity.TAB_DOORS); else { useMarket(want(), true); shellSig = ""; render(); }
                }, false));
            } else if (otc) {
                otcSig = "";
                body.addView(otcBox);
            } else {
                body.addView(swapBox);
                sideRow.removeAllViews();
                sideRow.addView(BasicView.toggle(c, "USDT → MxUSD", "MxUSD → USDT", sell ? 1 : 0, true, i -> { sell = i == 1; amount.setText(""); render(); }),
                        new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
                setCoin(payCoin, sell ? "MxUSD" : "USDT");
                setCoin(getCoin, sell ? "USDT" : "MxUSD");
            }
        }
        if (blocked != null) return;
        if (otc) { renderOtc(); return; }
        Ui.set(avail, "Available " + (sell ? BasicView.amount(BasicJourney.dec(host.coinBalance(TradingContext.MXUSDT)), 2)
                : host.usdtRaw == null ? "—" : EthWallet.format(host.usdtRaw, 6, 2)) + (sell ? "" : " on Ethereum") + "  ·  tap to use all");
        quote();
    }

    // ---- the swap: quote, one blocker, review ----

    private java.util.Map<String, com.eurobuddha.atomix.swap.Order> book() { return host.book(TradingContext.MXUSDT); }
    private String me() { return host.myPublicId(TradingContext.MXUSDT); }

    /** The plan for what was typed: MxUSD → USDT sizes by MxUSD; USDT → MxUSD by the USDT you pay (as DoorsTab sizes a buy typed in USDT). */
    DoorPlan.Plan plan() {
        String in = amount.getText().toString().trim();
        if (!DoorPlan.positiveSwapAmount(in)) return null;
        if (sell) return DoorPlan.buildSweepPlan(book(), true, in, 0, me());
        double ask = DoorPlan.bestMakers(book(), me()).bestAsk;
        String coin = DoorPlan.computeMinima(in, ask);
        if (coin == null) return null;
        double slip = DoorsTab.slippage(act);
        DoorPlan.Plan p = DoorPlan.buildSweepPlan(book(), false, coin, slip, me());
        double typed = DoorPlan.parseD(in, 0);
        if (!p.legs.isEmpty() && p.totalUsdt > typed + 1e-9) {   // each part rounds its USDT up: shave once so it never asks for more than typed
            String less = DoorPlan.legMinima(DoorPlan.parseD(coin, 0) - (p.totalUsdt - typed) / ask - 1e-6);
            if (DoorPlan.positiveSwapAmount(less)) p = DoorPlan.buildSweepPlan(book(), false, less, slip, me());
        }
        return p;
    }

    private void quote() {
        if (otc || swapBox.getParent() == null) return;
        Context c = act;
        status.removeAllViews();
        DoorPlan.Best q = DoorPlan.bestMakers(book(), me());
        double best = sell ? q.bestBid : q.bestAsk;
        String paying = sell ? "MxUSD" : "USDT", getting = sell ? "USDT" : "MxUSD";
        rate.setText(best > 0 ? "1 " + paying + " ≈ " + trim(sell ? best : 1 / best, 4) + " " + getting : "");
        String in = amount.getText().toString().trim();
        DoorPlan.Plan p = plan();
        boolean ok = false;
        if (!(best > 0)) {
            getAmt.setText("—");
            status.addView(BasicView.note(c, "No providers at the moment. We'll keep looking; try again shortly.", null, null, false));
            explain.setText("");
        } else if (in.isEmpty()) {
            getAmt.setText("0");
            explain.setText(sell ? "Turn MxUSD back into USDT on Ethereum. Usually 5–15 minutes, and if no one locks, your MxUSD comes back by itself."
                    : "Bring dollars over from Ethereum as MxUSD, Minima's own dollar. Usually 5–15 minutes, and if no one locks, your USDT comes back by itself.");
        } else if (p == null) {
            getAmt.setText("—");
            status.addView(BasicView.note(c, "Enter an amount, like 50.", null, null, false));
        } else if (p.legs.isEmpty()) {
            getAmt.setText("—");
            status.addView(BasicView.note(c, safe(DoorPlan.emptyMsg(p), "Nothing on offer for that amount right now."), null, null, false));
        } else {
            String pay = trim(sell ? p.filledMinima : p.totalUsdt, 2), get = trim(sell ? p.totalUsdt : p.filledMinima, 2);
            getAmt.setText(get);
            explain.setText(sell ? "You lock " + pay + " MxUSD. A provider locks " + get + " USDT for you on Ethereum, then you collect it. Usually 5–15 minutes. If no one locks, your MxUSD comes back by itself."
                    : "You lock " + pay + " USDT on Ethereum. A provider locks " + get + " MxUSD for you on Minima, then you collect it. Usually 5–15 minutes. If no one locks, your USDT comes back by itself.");
            String v = DoorsTab.fundsCheck(host, p, "", sell ? 0 : DoorsTab.slippage(act));
            if (!v.isEmpty()) status.addView(blocker(v));
            else if (p.partial) {
                final String instead = trim(sell ? p.filledMinima : p.totalUsdt, 6);
                status.addView(BasicView.note(c, "Only " + trim(p.filledMinima, 2) + " MxUSD " + (sell ? "can be swapped to USDT" : "is on offer") + " right now.",
                        "Swap for " + trim(sell ? p.totalUsdt : p.filledMinima, 2) + (sell ? " USDT" : " MxUSD") + " instead", () -> amount.setText(instead), false));
            } else {
                ok = true;
                BigInteger gas = host.gasReserve((sell ? EthHtlc.GAS_WITHDRAW : EthHtlc.GAS_LOCK).multiply(BigInteger.valueOf(p.legs.size())));
                status.addView(BasicView.text(c, "✓ " + paying + " ready    ✓ Ethereum fee about " + (gas == null ? "—" : EthWallet.format(gas, 18, 5)) + " ETH",
                        12.5f, Design.IN(), Design.sans()));
            }
        }
        ctaBtn.setText(sell ? (ok ? "Swap for " + trim(p.totalUsdt, 2) + " USDT" : "Swap MxUSD → USDT") : (ok ? "Swap for " + trim(p.filledMinima, 2) + " MxUSD" : "Swap USDT → MxUSD"));
        ctaBtn.setAlpha(ok ? 1f : 0.45f);
        ctaBtn.setEnabled(ok);
    }

    /** DoorsTab.fundsCheck's answer, as one plain line with the one thing to do. */
    private View blocker(String v) {
        Context c = act;
        if (v.contains("Not enough ETH")) return BasicView.note(c, "You need a little ETH to pay Ethereum's network fee.", "Add ETH", () -> new WalletActions(act).receive(), true);
        if (v.startsWith("Need ≈")) return BasicView.note(c, "Not enough USDT. You have " + (host.usdtRaw == null ? "—" : EthWallet.format(host.usdtRaw, 6, 2)) + ".", "Add funds", () -> new WalletActions(act).receive(), true);
        if (v.startsWith("You only have")) return BasicView.note(c, "Not enough MxUSD. " + v, null, null, true);
        return BasicView.note(c, safe(v, "This swap can't start right now. Try again shortly."), null, null, false);
    }

    private void review() {
        DoorPlan.Plan plan = plan();
        if (plan == null || plan.legs.isEmpty()) return;
        String v = DoorsTab.fundsCheck(host, plan, "", sell ? 0 : DoorsTab.slippage(act));
        if (!v.isEmpty()) { act.toast(safe(v, "Check the amount and try again.")); return; }
        host.scanBooks(null);   // a fresh book by the time you confirm; each part re-checks its maker before locking
        final TradingContext market = TradingContext.MXUSDT;
        final boolean s = sell;
        Context c = act;
        LinearLayout box = new LinearLayout(c); box.setOrientation(LinearLayout.VERTICAL);
        int pd = Design.dp(c, 20); box.setPadding(pd, Design.dp(c, 8), pd, Design.dp(c, 4));
        box.addView(kv(c, "You pay", trim(s ? plan.filledMinima : plan.totalUsdt, 6) + (s ? " MxUSD" : " USDT"), Design.TEXT()));
        box.addView(kv(c, "You get about", trim(s ? plan.totalUsdt : plan.filledMinima, 6) + (s ? " USDT" : " MxUSD"), Design.IN()));
        BigInteger gas = host.gasReserve((s ? EthHtlc.GAS_WITHDRAW : EthHtlc.GAS_LOCK).multiply(BigInteger.valueOf(plan.legs.size())));
        box.addView(kv(c, "Ethereum fee", "about " + (gas == null ? "—" : EthWallet.format(gas, 18, 5)) + " ETH", Design.TEXT()));
        box.addView(kv(c, "Time", "usually 5–15 min", Design.TEXT()));
        if (plan.legs.size() > 1) box.addView(kv(c, "Providers", String.valueOf(plan.legs.size()), Design.TEXT()));
        String back = BasicJourney.hhmm(System.currentTimeMillis() + 2 * 3600_000L, java.util.TimeZone.getDefault());
        LinearLayout safe = new LinearLayout(c); safe.setOrientation(LinearLayout.VERTICAL);
        safe.setBackground(Design.roundBg(c, Design.isDark() ? 0x1F3FD0A2 : 0x1412A97E, 14));
        int p = Design.dp(c, 12); safe.setPadding(p, p, p, p);
        safe.addView(BasicView.text(c, "Safe by design", 13f, Design.TEXT(), Design.sansBold()));
        safe.addView(BasicView.sub(c, "If the provider never locks, your " + (s ? "MxUSD" : "USDT") + " comes back by itself from about " + back + ", app open or not."));
        box.addView(safe, Ui.wide(c, 12, 8));
        box.addView(BasicView.sub(c, "Keep Dexicon's node running until it's done; it finishes the swap for you."));
        android.widget.ScrollView sv = new android.widget.ScrollView(c); sv.addView(box);
        act.track(new AlertDialog.Builder(c, Design.dialogTheme()).setTitle("Confirm your swap").setView(sv)
                .setPositiveButton("Start swap", (d, w) -> {
                    String err = host.take(market, plan, "", new DoorHost.Progress() {
                        @Override public void stage(String st) { act.setStage(st); }
                        @Override public void done(String m, boolean error) {
                            act.setStage("");
                            if (error) { Notifier.alert(act, "AtomiX swap stopped", safe(m, "Not every part started. Any part that did start keeps going; see each one in Activity.")); BasicAtomix.this.stopped(m); }
                            act.repaint();
                        }
                    });
                    if (err != null) { act.toast(safe(err, "The swap could not start. Try again in a moment.")); return; }
                    amount.setText("");
                    act.ensureKeepAlive();
                    act.basicShowActivity(null);
                })
                .setNegativeButton("Cancel", null).show());
    }

    /** A take that ended badly, said calmly: the engine's own message when it is plain, else where to look. */
    private void stopped(String m) {
        String body = safe(m, "Not every part started. Any part that did start keeps going; see each one in Activity.");
        act.track(new AlertDialog.Builder(act, Design.dialogTheme()).setTitle("The swap didn't fully start").setMessage(body)
                .setPositiveButton("OK", null).show());
    }

    static boolean hasId(String s) { return s.matches("(?s).*(0x[0-9a-fA-F]{6,}|\\bMx[0-9A-Z]{20,}).*"); }
    /** The engine's words when they are plain and id-free, else {@code fallback}: Basic never prints an id. */
    static String safe(String m, String fallback) { String p = plain(m); return p.isEmpty() || hasId(p) ? fallback : p; }
    static String plain(String s) { return s == null ? "" : DoorHost.mx(s).replace(" — ", ". ").trim(); }

    static String trim(double v, int dp) {
        if (!Double.isFinite(v)) return "—";
        return BasicView.amount(java.math.BigDecimal.valueOf(v), dp);
    }

    private static LinearLayout kv(Context c, String k, String v, int color) {
        LinearLayout r = new LinearLayout(c); r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, Design.dp(c, 9), 0, Design.dp(c, 9));
        r.addView(BasicView.text(c, k, 13.5f, Design.DIM(), Design.sans()), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        r.addView(BasicView.text(c, v, 14f, color, Design.monoBold()));
        return r;
    }

    private static TextView coinPill(Context c) {
        TextView t = BasicView.text(c, "", 14f, Design.TEXT(), Design.sansBold());
        t.setBackground(Design.roundBg(c, Design.SURFACE2(), 14));
        t.setPadding(Design.dp(c, 12), Design.dp(c, 8), Design.dp(c, 12), Design.dp(c, 8));
        return t;
    }
    static void setCoin(TextView pill, String coin) { pill.setText(coin); }

    // ---- private deals (OTC): MINIMA straight for USDT ----

    private void renderOtc() {
        Context c = act;
        long now = System.currentTimeMillis();
        if (now - otcScanAt > 60_000) { otcScanAt = now; host.readBalances(null); host.scanOtcBoard(act::repaint); }
        List<OtcOffer> lps = providers();
        List<OtcDb.Deal> open = new ArrayList<>();
        for (OtcDb.Deal d : host.otcDeals()) if (!OtcController.isTerminal(d.status)) open.add(d);
        // 0.4.0: never empty - every reset sets otcSig to "", so an empty board (no provider online, no deal) matched it
        // and returned before the page was ever built: Private deals stayed blank instead of "No providers online".
        StringBuilder sig = new StringBuilder("otc|");
        for (OtcOffer o : lps) sig.append(o.commsPublicId).append(o.sells()).append(o.sellSize).append(o.buys()).append(o.buySize).append('|');
        for (OtcDb.Deal d : open) sig.append(d.ref).append(d.status).append(d.whoseTurn).append(d.amount).append(d.price).append('|');
        if (sig.toString().equals(otcSig)) return;
        otcSig = sig.toString();
        otcBox.removeAllViews();
        otcBox.addView(BasicView.sub(c, "Buy or sell MINIMA directly for USDT. You suggest an amount and a price; a provider accepts, "
                + "makes a counter-offer, or declines. It then settles as the same safe swap."), Ui.wide(c, 0, 14));
        otcBox.addView(BasicView.label(c, "PROVIDERS ONLINE"), Ui.wide(c, 0, 6));
        if (lps.isEmpty()) otcBox.addView(BasicView.sub(c, "No providers online right now. Check back soon."), Ui.wide(c, 0, 10));
        for (int i = 0; i < lps.size(); i++) otcBox.addView(provider(c, lps.get(i), "Provider " + (char) ('A' + Math.min(i, 25))), Ui.wide(c, 0, 8));
        if (!open.isEmpty()) {
            otcBox.addView(BasicView.label(c, "YOUR DEALS"), Ui.wide(c, 10, 6));
            for (OtcDb.Deal d : open) otcBox.addView(deal(c, d), Ui.wide(c, 0, 8));
        }
    }
    private long otcScanAt;

    /** Providers with liquidity, in a stable order (by their key) so "Provider A" stays A between scans. */
    private List<OtcOffer> providers() {
        List<OtcOffer> l = new ArrayList<>();
        for (OtcOffer o : host.otcBoard().values()) if (o.hasLiquidity() && o.commsPublicId != null && !o.commsPublicId.isEmpty()) l.add(o);
        l.sort((a, b) -> a.commsPublicId.compareTo(b.commsPublicId));
        return l;
    }

    private View provider(Context c, OtcOffer o, String name) {
        LinearLayout r = BasicView.card(c, 16, 14);
        r.setOrientation(LinearLayout.HORIZONTAL); r.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout col = new LinearLayout(c); col.setOrientation(LinearLayout.VERTICAL);
        col.addView(BasicView.text(c, name, 14.5f, Design.TEXT(), Design.sansBold()));
        StringBuilder s = new StringBuilder();
        if (o.sells()) s.append("Sells up to ").append(BasicView.amount(java.math.BigDecimal.valueOf(o.sellSize), 0)).append(" MINIMA");
        if (o.buys()) s.append(s.length() > 0 ? " · buys up to " : "Buys up to ").append(BasicView.amount(java.math.BigDecimal.valueOf(o.buySize), 0)).append(s.length() > 0 ? "" : " MINIMA");
        col.addView(BasicView.text(c, s.toString(), 12f, Design.DIM(), Design.sans()));
        r.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        if (o.sells()) r.addView(smallBtn(c, "Buy", true, () -> offer(o, name, OtcOffer.LP_SELLS_MINIMA, null)));
        if (o.buys()) r.addView(smallBtn(c, "Sell", false, () -> offer(o, name, OtcOffer.LP_BUYS_MINIMA, null)));
        return r;
    }

    private View deal(Context c, OtcDb.Deal d) {
        BasicJourney.Journey j = BasicJourney.otc(d, d.market() == null ? "coins" : DoorPlan.coin(d.market()));
        LinearLayout k = BasicView.card(c, 16, 14);
        k.addView(BasicView.text(c, j.title, 14.5f, Design.TEXT(), Design.sansBold()));
        k.addView(BasicView.text(c, j.now, 12.5f, j.yourMove ? Design.ACCENT() : Design.DIM(), Design.sans()), Ui.wide(c, 3, 0));
        if (j.yourMove && d.inActiveMarket()) {
            LinearLayout row = new LinearLayout(c); row.setPadding(0, Design.dp(c, 10), 0, 0);
            row.addView(smallBtn(c, "Accept " + d.price, true, () -> {
                if (refuse()) return;
                String fundErr = host.otcCheckFunds(d.role, d.side, d.amount, d.price);
                if (fundErr != null) { act.toast(safe(fundErr, "Not enough funds for this deal.")); return; }
                if (refuse()) return;
                host.otc().accept(d, res("Accepted. It settles as a swap now."));
            }));
            row.addView(smallBtn(c, "Counter", false, () -> offer(null, null, d.side, d)));
            row.addView(smallBtn(c, "Decline", false, () -> host.otc().reject(d, res("Declined"))));
            k.addView(row);
        } else if (j.yourMove) {
            k.addView(BasicView.sub(c, "This deal is on AtomiX's " + (d.market() == null ? "other" : DoorPlan.coin(d.market())) + " market. Answer it in Advanced."), Ui.wide(c, 6, 0));
        }
        return k;
    }

    private static TextView smallBtn(Context c, String s, boolean primary, Runnable on) {
        TextView b = BasicView.text(c, s, 13f, primary ? Design.ON_ACCENT() : Design.TEXT(), Design.sansBold());
        b.setGravity(Gravity.CENTER); b.setMinHeight(Design.dp(c, 40));
        b.setPadding(Design.dp(c, 14), 0, Design.dp(c, 14), 0);
        b.setBackground(Design.roundBg(c, primary ? Design.ACCENT() : Design.SURFACE2(), 12));
        b.setOnClickListener(v -> on.run());
        Design.pressable(b);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Design.dp(c, 6);
        b.setLayoutParams(lp);
        return b;
    }

    private OtcController.SendResult res(String ok) {
        return new OtcController.SendResult() {
            @Override public void ok() { act.runOnUiThread(() -> { act.toast(ok); act.repaint(); }); }
            @Override public void err(String m) { act.runOnUiThread(() -> { act.toast(safe(m, "That didn't go through. Try again in a moment.")); act.repaint(); }); }
        };
    }

    /** Nothing is agreed while the gate is shut, a switch is under way, or AtomiX is not on MINIMA. */
    private boolean refuse() {
        if (host.gated()) { act.toast("Trading is off while AtomiX or PandaPools is also installed on this phone."); return true; }
        if (host.switching()) { act.toast(DoorHost.SWITCHING); return true; }
        if (host.market() != TradingContext.MINIMA) { act.toast("AtomiX switched markets. Open Private deals again."); return true; }
        return false;
    }

    /** Make an offer to {@code lp} ({@code counter} == null), or a counter-offer on {@code counter}: amount + USDT price. */
    private void offer(OtcOffer lp, String name, String dealSide, OtcDb.Deal counter) {
        if (refuse()) return;
        Context c = act;
        boolean buy = counter == null ? OtcOffer.LP_SELLS_MINIMA.equals(dealSide) : (OtcOffer.LP_SELLS_MINIMA.equals(counter.side) == OtcDb.ROLE_INSTIGATOR.equals(counter.role));
        final double cap = lp == null ? Double.MAX_VALUE : lp.capFor(dealSide);
        DoorPlan.Best q = DoorPlan.bestMakers(host.book(TradingContext.MINIMA), host.myPublicId(TradingContext.MINIMA));
        double market = buy ? q.bestAsk : q.bestBid;
        LinearLayout box = new LinearLayout(c); box.setOrientation(LinearLayout.VERTICAL);
        int p = Design.dp(c, 20); box.setPadding(p, Design.dp(c, 8), p, Design.dp(c, 4));
        box.addView(BasicView.text(c, lp == null ? "Amount" : "Amount (up to " + BasicView.amount(java.math.BigDecimal.valueOf(cap), 0) + ")", 12.5f, Design.DIM(), Design.sans()));
        EditText amt = BasicPools.amountInput(c);
        if (counter != null) amt.setText(counter.amount);
        box.addView(amt);
        box.addView(BasicView.text(c, "Your price · USDT per MINIMA", 12.5f, Design.DIM(), Design.sans()), Ui.wide(c, 10, 0));
        EditText pr = BasicPools.amountInput(c);
        if (counter != null) pr.setText(counter.price);
        else if (market > 0) pr.setText(DoorHost.sig(market));
        box.addView(pr);
        if (market > 0) {
            LinearLayout chips = new LinearLayout(c);
            double[] steps = buy ? new double[]{0, -0.01, -0.03} : new double[]{0, 0.01, 0.03};
            for (double s : steps) {
                String label = s == 0 ? "Market " + DoorHost.sig(market) : (s > 0 ? "+" : "−") + Math.round(Math.abs(s) * 100) + "%";
                TextView ch = Design.pill(c, label, Design.SURFACE2(), Design.TEXT());
                ch.setMinHeight(Design.dp(c, 36));
                ch.setOnClickListener(v -> pr.setText(new java.math.BigDecimal(market * (1 + s), new java.math.MathContext(4)).stripTrailingZeros().toPlainString()));
                LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT); lp2.rightMargin = Design.dp(c, 6);
                chips.addView(ch, lp2);
            }
            box.addView(chips, Ui.wide(c, 8, 0));
        }
        TextView total = BasicView.sub(c, "");
        Runnable sum = () -> {
            double a = DoorPlan.parseD(amt.getText().toString(), 0), x = DoorPlan.parseD(pr.getText().toString(), 0);
            total.setText(a > 0 && x > 0 ? "You'd " + (buy ? "pay " : "get ") + trim(a * x, 2) + " USDT. Nothing moves until you both agree; then it settles like any AtomiX swap, usually within 15 minutes." : "Nothing moves until you both agree.");
        };
        TextWatcher w = new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int d) {}
            public void onTextChanged(CharSequence s, int a, int b, int d) {}
            public void afterTextChanged(Editable e) { sum.run(); }
        };
        amt.addTextChangedListener(w); pr.addTextChangedListener(w); sum.run();
        box.addView(total, Ui.wide(c, 12, 0));
        android.widget.ScrollView sv = new android.widget.ScrollView(c); sv.addView(box);
        String title = counter != null ? "Counter-offer" : (buy ? "Buy MINIMA from " : "Sell MINIMA to ") + name;
        act.track(new AlertDialog.Builder(c, Design.dialogTheme()).setTitle(title).setView(sv)
                .setPositiveButton(counter != null ? "Send counter" : "Send offer", (dg, wh) -> {
                    if (refuse()) return;
                    double a = DoorPlan.parseD(amt.getText().toString(), 0), x = DoorPlan.parseD(pr.getText().toString(), 0);
                    if (!(a > 0) || !(x > 0) || !Double.isFinite(a) || !Double.isFinite(x) || !OtcController.validTerms(DoorHost.plain(a), DoorHost.sig(x))) { act.toast("Enter an amount and a price"); return; }
                    if (counter == null) {
                        if (a > cap + 1e-9) { act.toast("That's more than " + name + " offers"); return; }
                        String fundErr = host.otcCheckFunds(OtcDb.ROLE_INSTIGATOR, dealSide, DoorHost.plain(a), DoorHost.sig(x));
                        if (fundErr != null) { act.toast(safe(fundErr, "Not enough funds for this deal.")); return; }
                        host.otc().propose(lp, dealSide, DoorHost.plain(a), DoorHost.sig(x), res("Offer sent"));
                    } else {
                        if (!counter.inActiveMarket()) { act.toast("This deal is on another AtomiX market. Answer it in Advanced."); return; }
                        String fundErr = host.otcCheckFunds(counter.role, counter.side, DoorHost.plain(a), DoorHost.sig(x));
                        if (fundErr != null) { act.toast(safe(fundErr, "Not enough funds for this deal.")); return; }
                        host.otc().counter(counter, DoorHost.plain(a), DoorHost.sig(x), res("Counter-offer sent"));
                    }
                })
                .setNegativeButton("Cancel", null)
                .setOnDismissListener(dg -> act.repaint())
                .show());
    }
}
