package com.eurobuddha.dexicon;

import com.eurobuddha.dexicon.ui.Ui;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.dexicon.doors.DoorHost;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * BASIC view (owner, 2 Dec 2026; mockups in docs/basic-view-mockups): the same three venues as Advanced, each on a
 * stripped-down page, plain words, calm progress, no addresses or transaction ids. It only calls what Advanced's
 * screens call and reads what they read: no backend change. Advanced is today's app, one switch away.
 */
final class BasicView {

    static final int HOME = 0, ATOMIX = 1, POOLS = 2, EXCHANGE = 3, ACTIVITY = 4;
    private static final String[] TAB_NAMES = {"Home", "AtomiX", "Pools", "Exchange", "Activity"};
    private static final int[] TAB_ICONS = {R.drawable.ic_tab_home, R.drawable.ic_tab_swap, R.drawable.ic_tab_pools, R.drawable.ic_tab_trade, R.drawable.ic_tab_activity};
    static final int USDT_TEAL = 0xFF26A69A, MXUSD_GREEN = 0xFF26A17B;

    // ---- the mode: Basic or Advanced (prefs dexicon_design / view) ----

    private static final String PREFS = "dexicon_design", KEY = "view";

    /** Basic on a fresh install; someone who already traded here keeps the Advanced screens they know. */
    static boolean on(MainActivity act) {
        android.content.SharedPreferences p = act.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!p.contains(KEY)) {
            boolean used;
            try { used = !act.db().activities(1).isEmpty() || !act.db().myOrders().isEmpty() || !DoorHost.get(act).swaps().isEmpty(); }
            catch (RuntimeException e) { used = true; }   // unreadable: the screens they may already know
            p.edit().putString(KEY, used ? "advanced" : "basic").apply();
        }
        return "basic".equals(p.getString(KEY, "advanced"));
    }
    static void set(Context c, boolean basic) { c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, basic ? "basic" : "advanced").apply(); }

    // ---- the shell ----

    private final MainActivity act;
    private FrameLayout content;
    private final ScrollView[] panes = new ScrollView[TAB_NAMES.length];
    private final LinearLayout[] tabCell = new LinearLayout[TAB_NAMES.length];
    private final ImageView[] tabIcon = new ImageView[TAB_NAMES.length];
    private final TextView[] tabText = new TextView[TAB_NAMES.length];
    private int tab = HOME;
    private Home home;

    BasicView(MainActivity act) { this.act = act; }

    int tab() { return tab; }

    View build() {
        Context c = act;
        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Design.BG());
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            androidx.core.graphics.Insets bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars() | androidx.core.view.WindowInsetsCompat.Type.displayCutout());
            androidx.core.graphics.Insets ime = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime());
            if (HostMode.on()) v.setPadding(0, 0, 0, 0);   // the host pads for its own bars (as Advanced)
            else v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            return insets;
        });
        root.addView(header(c, act, true));

        content = new FrameLayout(c);
        root.addView(content, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        home = new Home();
        View[] pages = {home.root, act.basicAtomix().root(), act.basicPools().root(), act.basicExchange().root(), act.basicActivity().root()};
        for (int i = 0; i < pages.length; i++) {
            ScrollView sv = new ScrollView(c);
            sv.setFillViewport(true);
            sv.addView(pages[i], new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));
            sv.setFocusableInTouchMode(true);
            sv.setDescendantFocusability(android.view.ViewGroup.FOCUS_BEFORE_DESCENDANTS);
            panes[i] = sv;
        }

        LinearLayout bar = new LinearLayout(c);
        bar.setBackgroundColor(Design.SURFACE());
        bar.setPadding(Design.dp(c, 6), Design.dp(c, 7), Design.dp(c, 6), Design.dp(c, 9));
        for (int i = 0; i < TAB_NAMES.length; i++) {
            final int idx = i;
            LinearLayout cell = new LinearLayout(c);
            cell.setOrientation(LinearLayout.VERTICAL); cell.setGravity(Gravity.CENTER);
            cell.setPadding(0, Design.dp(c, 6), 0, Design.dp(c, 5)); cell.setMinimumHeight(Design.dp(c, 48));
            ImageView ic = new ImageView(c); ic.setImageResource(TAB_ICONS[i]);
            cell.addView(ic, new LinearLayout.LayoutParams(Design.dp(c, 22), Design.dp(c, 22)));
            TextView t = text(c, TAB_NAMES[i], 10.5f, Design.DIM(), Design.sans());
            t.setGravity(Gravity.CENTER); t.setMaxLines(1); t.setPadding(0, Design.dp(c, 4), 0, 0);
            androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(t, 7, 11, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            cell.addView(t, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            cell.setContentDescription(TAB_NAMES[i]);
            cell.setOnClickListener(v -> show(idx));
            Design.pressable(cell);
            tabCell[i] = cell; tabIcon[i] = ic; tabText[i] = t;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp.leftMargin = Design.dp(c, 3); lp.rightMargin = Design.dp(c, 3);
            bar.addView(cell, lp);
        }
        root.addView(bar);
        show(tab);
        return root;
    }

    /** The header both views share: logo, the Basic | Advanced switch, the theme, and the host's way back. */
    static View header(Context c, MainActivity act, boolean basic) {
        int pad = Design.dp(c, 12);
        LinearLayout header = new LinearLayout(c);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(pad, pad, pad, Design.dp(c, 6));
        TextView logo = text(c, "◆ DEXICON", 15f, Design.TEXT(), Design.monoBold());
        header.addView(logo, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sl.rightMargin = Design.dp(c, 6);
        header.addView(modeSwitch(c, act, basic), sl);
        TextView version = Design.pill(c, "", Design.SURFACE2(), Design.DIM2());
        if (act.host().bindUpdateButton(version)) header.addView(version, sl);
        TextView theme = Design.pill(c, Design.isDark() ? "☀" : "☾", Design.SURFACE2(), Design.DIM());
        theme.setMinWidth(Design.dp(c, 44)); theme.setMinHeight(Design.dp(c, 40));
        theme.setContentDescription(Design.isDark() ? "Switch to the light theme" : "Switch to the dark theme");
        theme.setOnClickListener(v -> act.toggleTheme());
        Design.pressable(theme);
        header.addView(theme);
        Runnable leave = HostMode.exit();
        if (leave != null) {
            TextView close = Design.pill(c, "✕", Design.SURFACE2(), Design.DIM());
            close.setMinWidth(Design.dp(c, 44)); close.setMinHeight(Design.dp(c, 40));
            close.setContentDescription("Back to " + HostMode.host());
            close.setOnClickListener(v -> leave.run());
            Design.pressable(close);
            LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            cl.leftMargin = Design.dp(c, 6);
            header.addView(close, cl);
        }
        return header;
    }

    /** Basic | Advanced, in both headers: one tap to the other view. */
    static View modeSwitch(Context c, MainActivity act, boolean basic) {
        LinearLayout seg = new LinearLayout(c);
        seg.setBackground(Design.roundBg(c, Design.SURFACE2(), 12));
        int sp = Design.dp(c, 3); seg.setPadding(sp, sp, sp, sp);
        for (int i = 0; i < 2; i++) {
            boolean isBasic = i == 0, on = isBasic == basic;
            TextView s = text(c, isBasic ? "Basic" : "Advanced", 12f, on ? Design.ON_ACCENT() : Design.DIM(), on ? Design.sansBold() : Design.sans());
            s.setGravity(Gravity.CENTER); s.setMinHeight(Design.dp(c, 34));
            s.setPadding(Design.dp(c, 11), 0, Design.dp(c, 11), 0);
            if (on) s.setBackground(Design.roundBg(c, Design.ACCENT(), 10));
            s.setContentDescription(isBasic ? "Basic view: the simple screens" : "Advanced view: every detail");
            if (!on) s.setOnClickListener(v -> act.setBasic(isBasic));
            seg.addView(s);
        }
        return seg;
    }

    void show(int idx) {
        tab = idx;
        content.removeAllViews();
        content.addView(panes[idx], new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        for (int i = 0; i < tabCell.length; i++) {
            boolean on = i == idx;
            tabCell[i].setBackground(Design.roundBg(act, on ? Design.ACCENT_SOFT() : 0x00000000, 14));
            tabIcon[i].setColorFilter(on ? Design.TEXT() : Design.DIM());
            tabText[i].setTextColor(on ? Design.TEXT() : Design.DIM());
            tabText[i].setTypeface(on ? Design.sansBold() : Design.sans());
            tabCell[i].setSelected(on);
        }
        if (idx == POOLS) act.basicPools().shown();
        render();
    }

    /** Back: any page returns Home; Home leaves as usual. */
    boolean back() {
        if (tab == ACTIVITY && act.basicActivity().back()) return true;
        if (tab != HOME) { show(HOME); return true; }
        return false;
    }

    void render() {
        if (home == null) return;
        switch (tab) {
            case HOME: home.render(); break;
            case ATOMIX: act.basicAtomix().render(); break;
            case POOLS: act.basicPools().render(); break;
            case EXCHANGE: act.basicExchange().render(); break;
            default: act.basicActivity().render();
        }
    }

    // ---- Home: three goals, the three venues, what you have ----

    private final class Home {
        final LinearLayout root;
        final LinearLayout live;
        final TextView minima, mxusd, usdt, eth;

        Home() {
            Context c = act;
            root = page(c);
            live = new LinearLayout(c); live.setOrientation(LinearLayout.VERTICAL);
            root.addView(live);
            root.addView(h1(c, "What would you like to do?"), Ui.wide(c, 2, 10));
            LinearLayout goals = card(c, 20, 0);
            goals.addView(goalRow(c, coin(c, "MxUSD"), "Swap MxUSD with USDT", "USDT → MxUSD, or MxUSD → USDT", () -> act.basicGo(ATOMIX, Boolean.TRUE, false)));
            goals.addView(divider(c));
            goals.addView(goalRow(c, coin(c, "MINIMA"), "Buy or sell MINIMA for MxUSD", "Today's price or your own", this::askMxUsd));
            goals.addView(divider(c));
            goals.addView(goalRow(c, coin(c, "USDT"), "Buy or sell MINIMA with USDT", "Private deal (OTC) on AtomiX", this::askOtc));
            root.addView(goals, Ui.wide(c, 0, 14));

            root.addView(label(c, "OR GO STRAIGHT TO"), Ui.wide(c, 0, 4));
            root.addView(venueRow(c, "①", "AtomiX", null, "USDT ⇄ MxUSD · direct deals", () -> show(ATOMIX)));
            root.addView(venueRow(c, "②", "Pools", "EASIEST", "MxUSD → MINIMA at today's price", () -> show(POOLS)));
            root.addView(venueRow(c, "③", "Exchange", null, "MINIMA at your own price", () -> show(EXCHANGE)));

            LinearLayout have = card(c, 18, 14);
            LinearLayout top = new LinearLayout(c); top.setGravity(Gravity.CENTER_VERTICAL);
            top.addView(label(c, "YOU HAVE"), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            TextView add = text(c, "+ Add funds", 13f, Design.ACCENT(), Design.sansBold());
            add.setMinHeight(Design.dp(c, 40)); add.setGravity(Gravity.CENTER_VERTICAL);
            add.setOnClickListener(v -> addFunds(act)); Design.pressable(add);
            top.addView(add);
            have.addView(top);
            LinearLayout r1 = new LinearLayout(c), r2 = new LinearLayout(c);
            minima = balance(c, r1, "MINIMA"); mxusd = balance(c, r1, "MxUSD");
            usdt = balance(c, r2, "USDT"); eth = balance(c, r2, "ETH");
            have.addView(r1); have.addView(r2, Ui.wide(c, 10, 0));
            LinearLayout.LayoutParams hl = Ui.wide(c, 16, 24);
            root.addView(have, hl);
        }

        void render() {
            DoorHost h = DoorHost.get(act);
            Ui.set(minima, act.paired() ? amount(act.minimaSendable(), 2) : "—");
            Ui.set(mxusd, act.paired() ? amount(act.mxusdSendable(), 2) : "—");
            Ui.set(usdt, h.usdtRaw == null ? "—" : EthWallet.format(h.usdtRaw, 6, 2));
            Ui.set(eth, h.ethWei == null ? "—" : EthWallet.format(h.ethWei, 18, 4));
            act.basicActivity().liveStrip(live);
        }

        /** Buy or sell MINIMA for MxUSD: which way, then today's price (② Pools) or your own (③ Exchange). */
        private void askMxUsd() {
            ask(act, "Buy or sell MINIMA?", new String[]{"Buy MINIMA", "Sell MINIMA"}, new String[]{null, null}, side -> {
                boolean buy = side == 0;
                ask(act, "At what price?", new String[]{"Today's price", "My own price"},
                        new String[]{"Fastest · ② Pools, about 1 minute", "Wait for someone to match it · ③ Exchange"},
                        when -> act.basicGo(when == 0 ? POOLS : EXCHANGE, buy, false));
            });
        }

        /** Buy or sell MINIMA with USDT: AtomiX's private deals. */
        private void askOtc() {
            ask(act, "Buy or sell MINIMA?", new String[]{"Buy MINIMA", "Sell MINIMA"},
                    new String[]{"Pay USDT on Ethereum", "Get USDT on Ethereum"}, side -> act.basicGo(ATOMIX, side == 0, true));
        }
    }

    /** A question with plain choices, as a dialog: the choice's index goes to {@code then}. */
    static void ask(MainActivity act, String title, String[] options, String[] subs, java.util.function.IntConsumer then) {
        Context c = act;
        LinearLayout box = new LinearLayout(c); box.setOrientation(LinearLayout.VERTICAL);
        int p = Design.dp(c, 20); box.setPadding(p, Design.dp(c, 8), p, Design.dp(c, 4));
        AlertDialog[] d = new AlertDialog[1];
        for (int i = 0; i < options.length; i++) {
            final int idx = i;
            LinearLayout o = new LinearLayout(c); o.setOrientation(LinearLayout.VERTICAL);
            o.setBackground(Design.stroked(c, Design.SURFACE2(), 14));
            int op = Design.dp(c, 14); o.setPadding(op, op, op, op); o.setMinimumHeight(Design.dp(c, 52));
            o.addView(text(c, options[i], 15f, Design.TEXT(), Design.sansBold()));
            if (subs[i] != null) o.addView(text(c, subs[i], 12.5f, Design.DIM(), Design.sans()));
            o.setOnClickListener(v -> { if (d[0] != null) d[0].dismiss(); then.accept(idx); });
            Design.pressable(o);
            box.addView(o, Ui.wide(c, 0, 8));
        }
        d[0] = act.track(new AlertDialog.Builder(c, Design.dialogTheme()).setTitle(title).setView(box).setNegativeButton("Cancel", null).show());
    }

    /** Add funds: the Minima address or the Ethereum one — whole, as a QR, and copied whole. */
    static void addFunds(MainActivity act) {
        ask(act, "Add funds", new String[]{"MINIMA or MxUSD", "USDT or ETH"},
                new String[]{"Send them to your Minima address", "Send them to your Ethereum address"}, which -> {
            if (which == 1) { new WalletActions(act).receive(); return; }
            String addr = act.receiveAddress();
            if (addr == null || addr.isEmpty()) { act.toast("Your Minima address isn't ready yet. Try again in a moment."); return; }
            Context c = act;
            LinearLayout box = new LinearLayout(c); box.setOrientation(LinearLayout.VERTICAL); box.setGravity(Gravity.CENTER_HORIZONTAL);
            int p = Design.dp(c, 20); box.setPadding(p, Design.dp(c, 12), p, Design.dp(c, 4));
            TextView a = text(c, addr, 13f, Design.TEXT(), Design.mono());
            a.setTextIsSelectable(true); a.setGravity(Gravity.CENTER);
            box.addView(a);
            Bitmap qr = com.eurobuddha.comms.QrUtil.qr(addr, Design.dp(c, 220));
            if (qr != null) {
                ImageView iv = new ImageView(c); iv.setImageBitmap(qr);
                iv.setPadding(Design.dp(c, 8), Design.dp(c, 8), Design.dp(c, 8), Design.dp(c, 8));
                iv.setBackgroundColor(0xFFFFFFFF);
                iv.setContentDescription("QR code of " + addr);
                LinearLayout.LayoutParams q = new LinearLayout.LayoutParams(Design.dp(c, 220), Design.dp(c, 220)); q.topMargin = Design.dp(c, 16);
                box.addView(iv, q);
            }
            TextView n = text(c, "Send MINIMA or MxUSD on Minima to this address.", 12f, Design.DIM2(), Design.sans());
            n.setGravity(Gravity.CENTER); n.setPadding(0, Design.dp(c, 14), 0, 0);
            box.addView(n);
            act.track(new AlertDialog.Builder(c, Design.dialogTheme()).setTitle("Add MINIMA or MxUSD").setView(box)
                    .setPositiveButton("Copy address", (d, w) -> act.copy("Minima address", addr))
                    .setNegativeButton("Close", null).show());
        });
    }

    // ---- the Basic kit, shared by its pages ----

    static TextView text(Context c, String s, float sp, int color, android.graphics.Typeface tf) { return Ui.text(c, s, sp, color, tf); }

    static LinearLayout page(Context c) {
        LinearLayout p = new LinearLayout(c); p.setOrientation(LinearLayout.VERTICAL);
        int pad = Design.dp(c, 16); p.setPadding(pad, Design.dp(c, 6), pad, Design.dp(c, 16));
        return p;
    }

    static TextView h1(Context c, String s) {
        TextView t = text(c, s, 22f, Design.TEXT(), Design.sansBold());
        t.setLetterSpacing(-0.01f);
        return t;
    }

    static TextView sub(Context c, String s) {
        TextView t = text(c, s, 13.5f, Design.DIM(), Design.sans());
        t.setLineSpacing(0, 1.15f);
        return t;
    }

    static TextView label(Context c, String s) {
        TextView t = text(c, s, 11f, Design.DIM(), Design.sansBold());
        t.setLetterSpacing(0.08f);
        return t;
    }

    static LinearLayout card(Context c, int radius, int padDp) {
        LinearLayout v = new LinearLayout(c); v.setOrientation(LinearLayout.VERTICAL);
        v.setBackground(Design.card(c, radius));
        int p = Design.dp(c, padDp); v.setPadding(p, p, p, p);
        return v;
    }

    static View divider(Context c) {
        View d = new View(c); d.setBackgroundColor(Design.BORDER());
        d.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Design.dp(c, 1))));
        return d;
    }

    /** A 1dp hairline with margins. Never pass the divider Ui.wide params: their WRAP_CONTENT height lets a bare View fill the whole card. */
    static View divider(Context c, int topDp, int bottomDp) {
        View d = divider(c);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) d.getLayoutParams();
        lp.topMargin = Design.dp(c, topDp); lp.bottomMargin = Design.dp(c, bottomDp);
        return d;
    }

    /** A round coin mark: M (MINIMA, orange), $ (MxUSD, green), T (USDT, teal), Ξ (ETH). */
    static TextView coin(Context c, String ticker) {
        int bg; String m; int ink = 0xFFFFFFFF;
        switch (ticker) {
            case "MINIMA": bg = Design.ACCENT(); m = "M"; ink = 0xFF0B0D12; break;
            case "MxUSD": bg = MXUSD_GREEN; m = "$"; break;
            case "USDT": bg = USDT_TEAL; m = "T"; break;
            default: bg = 0xFF627EEA; m = "Ξ";
        }
        TextView t = text(c, m, 13f, ink, Design.sansBold());
        t.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable(); g.setShape(GradientDrawable.OVAL); g.setColor(bg);
        t.setBackground(g);
        t.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int s = Design.dp(c, 30);
        t.setLayoutParams(new LinearLayout.LayoutParams(s, s));
        return t;
    }

    static TextView chevron(Context c) {
        TextView t = text(c, "›", 20f, Design.DIM2(), Design.sans());
        t.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return t;
    }

    private static LinearLayout goalRow(Context c, View badge, String title, String subtitle, Runnable tap) {
        LinearLayout r = new LinearLayout(c); r.setGravity(Gravity.CENTER_VERTICAL);
        int p = Design.dp(c, 14); r.setPadding(p, Design.dp(c, 13), p, Design.dp(c, 13));
        r.setMinimumHeight(Design.dp(c, 60));
        r.addView(badge);
        LinearLayout col = new LinearLayout(c); col.setOrientation(LinearLayout.VERTICAL);
        col.addView(text(c, title, 15.5f, Design.TEXT(), Design.sansBold()));
        col.addView(text(c, subtitle, 12.5f, Design.DIM(), Design.sans()));
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        cl.leftMargin = Design.dp(c, 12); cl.rightMargin = Design.dp(c, 8);
        r.addView(col, cl);
        r.addView(chevron(c));
        r.setContentDescription(title + ". " + subtitle);
        r.setOnClickListener(v -> tap.run());
        Design.pressable(r);
        return r;
    }

    private static LinearLayout venueRow(Context c, String num, String name, String badge, String line, Runnable tap) {
        LinearLayout r = new LinearLayout(c); r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(Design.dp(c, 4), Design.dp(c, 8), Design.dp(c, 4), Design.dp(c, 8));
        r.setMinimumHeight(Design.dp(c, 48));
        TextView n = text(c, num, 15f, Design.ACCENT(), Design.sansBold());
        r.addView(n, new LinearLayout.LayoutParams(Design.dp(c, 26), LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout col = new LinearLayout(c); col.setOrientation(LinearLayout.VERTICAL);
        LinearLayout top = new LinearLayout(c); top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(text(c, name, 14.5f, Design.TEXT(), Design.sansBold()));
        if (badge != null) {
            TextView b = Design.chip(c, badge, Design.IN());
            LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            bl.leftMargin = Design.dp(c, 8);
            top.addView(b, bl);
        }
        col.addView(top);
        col.addView(text(c, line, 12.5f, Design.DIM(), Design.sans()));
        r.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        r.addView(chevron(c));
        r.setContentDescription(name + ". " + line);
        r.setOnClickListener(v -> tap.run());
        Design.pressable(r);
        return r;
    }

    private static TextView balance(Context c, LinearLayout row, String ticker) {
        LinearLayout cell = new LinearLayout(c); cell.setGravity(Gravity.CENTER_VERTICAL);
        TextView b = coin(c, ticker);
        int s = Design.dp(c, 22); b.setLayoutParams(new LinearLayout.LayoutParams(s, s)); b.setTextSize(10f);
        cell.addView(b);
        LinearLayout col = new LinearLayout(c); col.setOrientation(LinearLayout.VERTICAL);
        TextView v = text(c, "—", 15f, Design.TEXT(), Design.monoBold());
        col.addView(v);
        col.addView(text(c, "ETH".equals(ticker) ? "ETH · for fees" : ticker, 11f, Design.DIM(), Design.sans()));
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cl.leftMargin = Design.dp(c, 8);
        cell.addView(col, cl);
        row.addView(cell, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return v;
    }

    /** A plain amount with thousands grouping, cut (never rounded up) to {@code dp} places. */
    static String amount(BigDecimal v, int dp) {
        if (v == null) return "—";
        java.text.DecimalFormat f = new java.text.DecimalFormat("#,##0" + (dp > 0 ? "." + "#".repeat(dp) : ""), java.text.DecimalFormatSymbols.getInstance(java.util.Locale.US));
        f.setRoundingMode(RoundingMode.DOWN);
        return f.format(v);
    }

    /** The big call to action: orange gradient (or the dollar track's green), dark ink, 52dp. */
    static TextView cta(Context c, String s, boolean dollar) {
        TextView t = text(c, s, 16f, dollar ? 0xFFFFFFFF : Design.ON_ACCENT(), Design.sansBold());
        t.setGravity(Gravity.CENTER); t.setMinHeight(Design.dp(c, 54));
        if (dollar) {
            GradientDrawable d = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFF3DBF93, MXUSD_GREEN});
            d.setCornerRadius(Design.dp(c, 16));
            t.setBackground(d);
        } else {
            GradientDrawable d = Design.gradientCta(c); d.setCornerRadius(Design.dp(c, 16));
            t.setBackground(d);
        }
        Design.pressable(t);
        return t;
    }

    /** One plain line under the amounts: what stops the trade, and the one thing to do about it. */
    static LinearLayout note(Context c, String body, String action, Runnable act, boolean warn) {
        LinearLayout n = new LinearLayout(c); n.setOrientation(LinearLayout.VERTICAL);
        int bg = warn ? (Design.isDark() ? 0x29FF5C5C : 0x1AE5484D) : Design.SURFACE2();
        n.setBackground(Design.roundBg(c, bg, 14));
        int p = Design.dp(c, 12); n.setPadding(p, Design.dp(c, 10), p, Design.dp(c, 10));
        n.addView(sub(c, body));
        if (action != null) {
            TextView a = text(c, action + "  ›", 13.5f, Design.ACCENT(), Design.sansBold());
            a.setPadding(0, Design.dp(c, 6), 0, 0); a.setMinHeight(Design.dp(c, 36)); a.setGravity(Gravity.CENTER_VERTICAL);
            a.setOnClickListener(v -> act.run()); Design.pressable(a);
            n.addView(a);
        }
        return n;
    }

    /** Basic's two-way switch (Buy | Sell, Swap | Private deals): {@code on} is 0 or 1. */
    static LinearLayout toggle(Context c, String a, String b, int on, boolean colored, java.util.function.IntConsumer tap) {
        LinearLayout seg = new LinearLayout(c);
        seg.setBackground(Design.roundBg(c, Design.SURFACE2(), 14));
        int sp = Design.dp(c, 4); seg.setPadding(sp, sp, sp, sp);
        String[] s = {a, b};
        for (int i = 0; i < 2; i++) {
            final int idx = i;
            boolean sel = i == on;
            int fill = !sel ? 0 : !colored ? Design.SURFACE() : i == 0 ? Design.IN() : Design.RED();
            TextView t = text(c, s[i], 14f, sel ? (colored ? 0xFFFFFFFF : Design.TEXT()) : Design.DIM(), sel ? Design.sansBold() : Design.sans());
            if (sel && colored && i == 0) t.setTextColor(0xFF04130D);
            t.setGravity(Gravity.CENTER); t.setMinHeight(Design.dp(c, 42));
            if (sel) t.setBackground(Design.roundBg(c, fill, 11));
            t.setOnClickListener(v -> { if (idx != on) tap.accept(idx); });
            seg.addView(t, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        return seg;
    }

    /** The venue heading: ① AtomiX + what it is for. */
    static LinearLayout venueHead(Context c, String num, String name, String line, String badge) {
        LinearLayout h = new LinearLayout(c); h.setOrientation(LinearLayout.VERTICAL);
        LinearLayout top = new LinearLayout(c); top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(text(c, num + "  " + name, 22f, Design.TEXT(), Design.sansBold()));
        if (badge != null) {
            LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            bl.leftMargin = Design.dp(c, 10);
            top.addView(Design.chip(c, badge, Design.IN()), bl);
        }
        h.addView(top);
        h.addView(sub(c, line));
        return h;
    }
}
