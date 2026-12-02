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

import com.eurobuddha.dexicon.maker.MyOrder;
import com.eurobuddha.dexicon.resting.PriceMath;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * BASIC › ③ Exchange: MINIMA at your own price. One FAST order through {@link MainActivity#placeOrder} (the relay
 * book Advanced's TRADE uses): a price someone already offers fills at once, any other rests as your order until
 * matched. Your resting orders sit underneath with Cancel.
 */
final class BasicExchange {
    private final MainActivity act;
    private final LinearLayout root, sideRow, chips, status, orders;
    private final EditText amount, price;
    private final TextView avail, total, ctaBtn;
    private boolean buy = true, priceSeeded;
    private String ordersSig = "";

    BasicExchange(MainActivity act) {
        this.act = act;
        Context c = act;
        root = BasicView.page(c);
        root.addView(BasicView.venueHead(c, "③", "Exchange", "Buy or sell MINIMA at your own price", null), Ui.wide(c, 2, 12));
        sideRow = new LinearLayout(c);
        root.addView(sideRow, Ui.wide(c, 0, 12));
        LinearLayout card = BasicView.card(c, 20, 16);
        card.addView(BasicView.text(c, "How much MINIMA", 12.5f, Design.DIM(), Design.sans()));
        amount = BasicPools.amountInput(c);
        card.addView(amount);
        avail = BasicView.text(c, "", 12f, Design.DIM(), Design.sans());
        card.addView(avail);
        card.addView(BasicView.divider(c), Ui.wide(c, 10, 12));
        card.addView(BasicView.text(c, "Your price · MxUSD per MINIMA", 12.5f, Design.DIM(), Design.sans()));
        price = BasicPools.amountInput(c);
        price.setTextSize(24f);
        card.addView(price);
        chips = new LinearLayout(c);
        card.addView(chips, Ui.wide(c, 6, 0));
        card.addView(BasicView.divider(c), Ui.wide(c, 12, 10));
        total = BasicView.text(c, "", 14f, Design.TEXT(), Design.sansBold());
        card.addView(total);
        root.addView(card, Ui.wide(c, 0, 12));
        status = new LinearLayout(c); status.setOrientation(LinearLayout.VERTICAL);
        root.addView(status, Ui.wide(c, 0, 12));
        ctaBtn = BasicView.cta(c, "", false);
        ctaBtn.setOnClickListener(v -> confirm());
        root.addView(ctaBtn);
        orders = new LinearLayout(c); orders.setOrientation(LinearLayout.VERTICAL);
        root.addView(orders, Ui.wide(c, 18, 0));
        TextWatcher w = new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int d) {}
            public void onTextChanged(CharSequence s, int a, int b, int d) {}
            public void afterTextChanged(Editable e) { quote(); }
        };
        amount.addTextChangedListener(w);
        price.addTextChangedListener(w);
    }

    View root() { return root; }

    void open(Boolean b) {
        if (b != null && b != buy) { buy = b; amount.setText(""); price.setText(""); priceSeeded = false; }
        render();
    }

    private BigDecimal market() { return act.basicPools().spot(); }

    void render() {
        Context c = act;
        if (market() == null) act.basicPools().shown();   // the market price is the MxUSD pools' price: scan once
        sideRow.removeAllViews();
        sideRow.addView(BasicView.toggle(c, "Buy MINIMA", "Sell MINIMA", buy ? 0 : 1, true, i -> { buy = i == 0; amount.setText(""); price.setText(""); priceSeeded = false; render(); }),
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        avail.setText(!act.paired() ? "" : buy ? "You have " + BasicView.amount(act.mxusdSendable(), 2) + " MxUSD" : "You have " + BasicView.amount(act.minimaSendable(), 2) + " MINIMA");
        chips.removeAllViews();
        BigDecimal m = market();
        if (m != null) {
            if (!priceSeeded) { priceSeeded = true; if (price.getText().toString().trim().isEmpty()) price.setText(fmtPrice(m)); }   // once: a cleared field stays clear
            int[] steps = buy ? new int[]{0, -1, -3, -5} : new int[]{0, 1, 3, 5};
            for (int s : steps) {
                BigDecimal p = m.multiply(BigDecimal.valueOf(100 + s)).divide(BigDecimal.valueOf(100), 12, RoundingMode.HALF_UP);
                TextView ch = Design.pill(c, s == 0 ? "Market" : (s > 0 ? "+" : "−") + Math.abs(s) + "%", Design.SURFACE2(), Design.TEXT());
                ch.setMinHeight(Design.dp(c, 36)); ch.setGravity(Gravity.CENTER);
                ch.setOnClickListener(v -> price.setText(fmtPrice(p)));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                lp.rightMargin = Design.dp(c, 6);
                chips.addView(ch, lp);
            }
        }
        quote();
        renderOrders();
    }

    static String fmtPrice(BigDecimal p) { return p.round(new MathContext(4, RoundingMode.HALF_UP)).stripTrailingZeros().toPlainString(); }

    private static BigDecimal parse(EditText e) {
        try { String s = e.getText().toString().trim(); return s.isEmpty() ? null : new BigDecimal(s); } catch (NumberFormatException x) { return null; }
    }

    /** What a tap would do now, and the one thing in the way. Null when it can't go. */
    private BigDecimal[] ready() {
        BigDecimal a = parse(amount), p = parse(price);
        if (!act.paired() || a == null || p == null || a.signum() <= 0 || p.signum() <= 0) return null;
        return new BigDecimal[]{a, p};
    }

    private void quote() {
        Context c = act;
        status.removeAllViews();
        BigDecimal[] r = ready();
        boolean ok = false;
        String label = buy ? "Place buy order" : "Place sell order";
        if (r == null) {
            total.setText(buy ? "Total 0 MxUSD" : "You get 0 MxUSD");
            if (!act.paired()) status.addView(BasicView.note(c, "Connect your node to trade. Open " + NodeApi.nodeApp(act)[1] + " and enable Dexicon under Apps.", null, null, false));
        } else {
            BigDecimal a = r[0], p = r[1], cost = a.multiply(p).setScale(PriceMath.MXUSD_DP, RoundingMode.UP);
            total.setText((buy ? "Total " : "You get ") + BasicView.amount(cost, 2) + " MxUSD");
            BigDecimal have = buy ? act.mxusdSendable() : act.minimaSendable(), need = buy ? cost : a;
            BigDecimal offered = act.offered(buy, p);
            BigDecimal m = market();
            if (a.compareTo(PriceMath.MIN_ORDER_MINIMA) < 0) {
                status.addView(BasicView.note(c, "The smallest order is " + PriceMath.MIN_ORDER_MINIMA.toPlainString() + " MINIMA.", null, null, false));
            } else if (need.compareTo(have) > 0) {
                status.addView(BasicView.note(c, "Not enough " + (buy ? "MxUSD" : "MINIMA") + ". You have " + BasicView.amount(have, 2) + ".",
                        buy ? "Get MxUSD with USDT" : "Add funds", () -> { if (buy) act.basicGo(BasicView.ATOMIX, true, false); else BasicView.addFunds(act); }, true));
            } else if (offered.signum() > 0) {
                ok = true;
                boolean all = offered.compareTo(a) >= 0;
                label = (buy ? "Buy " : "Sell ") + BasicView.amount(all ? a : offered, 2) + " MINIMA now";
                status.addView(BasicView.note(c, all ? "Fills right away: someone already " + (buy ? "sells" : "buys") + " at this price or better."
                                : "Only " + BasicView.amount(offered, 2) + " MINIMA is on offer at this price. That much fills right away; the rest isn't placed.",
                        null, null, false));
            } else {
                ok = true;
                boolean far = m != null && (buy ? p.compareTo(m.multiply(new BigDecimal("0.8"))) < 0 : p.compareTo(m.multiply(new BigDecimal("1.25"))) > 0);
                status.addView(BasicView.note(c, "Waits for a match: your order rests until someone " + (buy ? "sells" : "buys") + " at this price. Cancel any time."
                        + (far ? " This is far from today's price, so it may wait a long time." : ""), null, null, false));
            }
        }
        ctaBtn.setText(label);
        ctaBtn.setAlpha(ok ? 1f : 0.45f);
        ctaBtn.setEnabled(ok);
    }

    private void confirm() {
        BigDecimal[] r = ready();
        if (r == null) return;
        final BigDecimal a = r[0], p = r[1];
        final boolean b = buy;
        BigDecimal offered = act.offered(b, p);
        boolean now = offered.signum() > 0;
        BigDecimal fills = now ? a.min(offered) : a;
        Context c = act;
        LinearLayout box = new LinearLayout(c); box.setOrientation(LinearLayout.VERTICAL);
        int pd = Design.dp(c, 20); box.setPadding(pd, Design.dp(c, 8), pd, Design.dp(c, 4));
        box.addView(BasicPools.row(c, b ? "You buy" : "You sell", BasicView.amount(fills, 8) + " MINIMA", Design.TEXT()));
        box.addView(BasicPools.row(c, now ? "Price, at most" : "Your price", p.stripTrailingZeros().toPlainString() + " MxUSD", Design.TEXT()));
        box.addView(BasicPools.row(c, b ? "You pay, at most" : "You get, at least", BasicView.amount(fills.multiply(p), 8) + " MxUSD", Design.IN()));
        box.addView(BasicPools.row(c, "When", now ? "right away" : "when matched", Design.TEXT()));
        box.addView(BasicView.sub(c, now ? "The other side signs, then it settles on Minima in about a minute. If they don't sign, nothing is traded."
                : "Your coins stay in your wallet until it's matched. Keep Dexicon running so it can sign the match. Cancel any time."), Ui.wide(c, 10, 0));
        act.track(new AlertDialog.Builder(c, Design.dialogTheme()).setTitle(now ? (b ? "Buy MINIMA now" : "Sell MINIMA now") : (b ? "Place buy order" : "Place sell order"))
                .setView(box)
                .setPositiveButton(now ? "Confirm" : "Place order", (d, w) -> {
                    act.placeOrder(b, p, now ? fills : a, now ? "FAST" : "REST", MainActivity.SRC_FAST, !now);   // the confirmed route: a change asks again   // a rest Basic confirmed skips Advanced's rest dialog
                    amount.setText("");
                    if (now) act.basicShowActivity(null); else act.repaint();
                })
                .setNegativeButton("Cancel", null).show());
    }

    private void renderOrders() {
        Context c = act;
        List<MyOrder> live = new ArrayList<>();
        for (MyOrder o : act.myOrders()) if (o.live()) live.add(o);
        StringBuilder sig = new StringBuilder();
        for (MyOrder o : live) sig.append(o.side).append(o.price).append(o.remaining).append(o.created).append('|');
        if (sig.toString().equals(ordersSig)) return;
        ordersSig = sig.toString();
        orders.removeAllViews();
        if (live.isEmpty()) return;
        orders.addView(BasicView.label(c, "YOUR ORDERS"), Ui.wide(c, 0, 6));
        for (MyOrder o : live) {
            BasicJourney.Journey j = BasicJourney.order(o.side, o.price, o.amount, o.remaining, o.created * 1000);
            LinearLayout k = BasicView.card(c, 16, 14);
            k.setOrientation(LinearLayout.HORIZONTAL); k.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout col = new LinearLayout(c); col.setOrientation(LinearLayout.VERTICAL);
            col.addView(BasicView.text(c, j.title, 14f, Design.TEXT(), Design.sansBold()));
            col.addView(BasicView.text(c, j.line, 12f, Design.DIM(), Design.sans()));
            k.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            TextView cancel = BasicView.text(c, "Cancel", 13f, Design.TEXT(), Design.sansBold());
            cancel.setGravity(Gravity.CENTER); cancel.setMinHeight(Design.dp(c, 40));
            cancel.setPadding(Design.dp(c, 14), 0, Design.dp(c, 14), 0);
            cancel.setBackground(Design.roundBg(c, Design.SURFACE2(), 12));
            cancel.setOnClickListener(v -> act.track(new AlertDialog.Builder(c, Design.dialogTheme())
                    .setTitle("Cancel this order?").setMessage(j.title + ". Whatever hasn't filled stays in your wallet.")
                    .setPositiveButton("Cancel order", (d, w) -> { act.cancelOrder(o, true); ordersSig = ""; })
                    .setNegativeButton("Keep it", null).show()));
            Design.pressable(cancel);
            k.addView(cancel);
            orders.addView(k, Ui.wide(c, 0, 8));
        }
    }
}
