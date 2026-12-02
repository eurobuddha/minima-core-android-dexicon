package com.eurobuddha.dexicon;

import com.eurobuddha.dexicon.ui.Ui;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.eurobuddha.atomix.swap.OtcDb;
import com.eurobuddha.atomix.swap.SwapDb;
import com.eurobuddha.dexicon.doors.DoorHost;
import com.eurobuddha.dexicon.doors.DoorPlan;
import com.eurobuddha.dexicon.maker.MyOrder;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;

/** BASIC › Activity: what is running (step, time to expect), what finished (one line each), and a detail page per trade. */
final class BasicActivity {
    private static final int EARLIER = 12;
    private final MainActivity act;
    private final LinearLayout root;
    /** The trade whose detail page is open, or null for the list. */
    private String open;
    private String sig = "";

    BasicActivity(MainActivity act) { this.act = act; this.root = BasicView.page(act); }

    View root() { return root; }

    /** Open one trade's detail page (from Home's live strip or a card). */
    void openDetail(String key) { open = key; sig = ""; render(); }

    /** Back from a detail page returns to the list. */
    boolean back() { if (open == null) return false; open = null; sig = ""; render(); return true; }

    /** Every trade Basic can describe, newest first: AtomiX swaps I started, private deals, ③ trades and orders, ② swaps. */
    List<BasicJourney.Journey> all() {
        List<BasicJourney.Journey> out = new ArrayList<>();
        long nowMs = System.currentTimeMillis();
        TimeZone tz = TimeZone.getDefault();
        DoorHost h = DoorHost.get(act);
        try {
            java.util.Set<String> hidden = h.dismissed();
            for (SwapDb.Swap s : h.swaps())
                if ("INITIATOR".equals(s.role) && !hidden.contains(s.hash)) out.add(BasicJourney.atomix(s, h.events(s.hash), nowMs / 1000, h.lastMinimaBlock(), tz));
            for (OtcDb.Deal d : h.otcDeals()) out.add(BasicJourney.otc(d, d.market() == null ? "coins" : DoorPlan.coin(d.market())));
        } catch (RuntimeException e) { android.util.Log.w("Dexicon", "basic activity: atomix " + e); }
        try {
            for (JSONObject a : act.db().activities(40)) if (!a.optString("id").startsWith("wal_") && !a.optString("id").startsWith("recv_")) out.add(BasicJourney.exchange(a, act.chainBlock(), nowMs));
            for (MyOrder o : act.myOrders()) if (o.live()) out.add(BasicJourney.order(o.side, o.price, o.amount, o.remaining, o.created * 1000));
        } catch (RuntimeException e) { android.util.Log.w("Dexicon", "basic activity: exchange " + e); }
        for (com.eurobuddha.pandapools.ActivityLog.Entry e : com.eurobuddha.pandapools.ActivityLog.recent(act, 30))
            if (com.eurobuddha.pandapools.ActivityLog.SWAP.equals(e.type)) out.add(BasicJourney.pool(e.display(), e.failed, com.eurobuddha.pandapools.NodeApi.ERR_WRITE_UNCERTAIN.equals(e.failMsg), e.confirmed(act.chainBlock()) ? BasicJourney.POOL_CONFIRMS : BasicJourney.depthOf(e.statusText(act.chainBlock())), e.ts));
        out.sort((a, b) -> Long.compare(b.ts, a.ts));
        return out;
    }

    void render() {
        List<BasicJourney.Journey> all = all();
        StringBuilder s = new StringBuilder(String.valueOf(open));
        for (BasicJourney.Journey j : all) s.append(j.key).append(j.at).append(j.end).append(j.now).append(j.expect).append(j.line).append('|');
        if (s.toString().equals(sig)) return;   // unchanged: no relayout
        sig = s.toString();
        root.removeAllViews();
        Context c = act;
        if (open != null) {
            for (BasicJourney.Journey j : all) if (j.key.equals(open)) { detail(j); return; }
            open = null;
        }
        root.addView(BasicView.h1(c, "Activity"), Ui.wide(c, 2, 10));
        List<BasicJourney.Journey> running = new ArrayList<>(), done = new ArrayList<>();
        for (BasicJourney.Journey j : all) (j.running() ? running : done).add(j);
        if (all.isEmpty()) {
            root.addView(BasicView.sub(c, "Nothing yet. Your swaps, orders and deals show here, with where each one is and what to expect."));
            return;
        }
        if (!running.isEmpty()) {
            root.addView(BasicView.label(c, "IN PROGRESS"), Ui.wide(c, 0, 6));
            for (BasicJourney.Journey j : running) root.addView(card(c, j), Ui.wide(c, 0, 10));
        }
        if (!done.isEmpty()) {
            root.addView(BasicView.label(c, "EARLIER"), Ui.wide(c, 8, 2));
            for (int i = 0; i < Math.min(EARLIER, done.size()); i++) root.addView(doneRow(c, done.get(i)));
        }
        TextView adv = BasicView.text(c, "See everything in Advanced  ›", 13f, Design.ACCENT(), Design.sansBold());
        adv.setMinHeight(Design.dp(c, 44)); adv.setGravity(Gravity.CENTER_VERTICAL);
        adv.setOnClickListener(v -> act.setBasic(false, MainActivity.TAB_ACTIVITY));
        root.addView(adv, Ui.wide(c, 10, 0));
    }

    private View card(Context c, BasicJourney.Journey j) {
        LinearLayout k = BasicView.card(c, 18, 14);
        LinearLayout top = new LinearLayout(c); top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(BasicView.text(c, j.venue + "  " + j.title, 15f, Design.TEXT(), Design.sansBold()), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        if (!j.steps.isEmpty()) top.addView(BasicView.text(c, Math.min(j.at + 1, j.steps.size()) + " of " + j.steps.size(), 12f, Design.DIM(), Design.sans()));
        k.addView(top);
        if (!j.line.isEmpty()) k.addView(BasicView.text(c, j.line, 13f, Design.DIM(), Design.sans()), Ui.wide(c, 3, 0));
        if (!j.steps.isEmpty()) k.addView(bar(c, j.steps.size(), j.at), Ui.wide(c, 10, 8));
        LinearLayout now = new LinearLayout(c); now.setGravity(Gravity.CENTER_VERTICAL);
        now.addView(BasicView.text(c, j.now, 13f, j.yourMove ? Design.ACCENT() : Design.TEXT(), Design.sans()), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        now.addView(BasicView.chevron(c));
        k.addView(now);
        if (!j.expect.isEmpty()) k.addView(BasicView.text(c, j.expect, 12f, Design.DIM(), Design.sans()));
        k.setContentDescription(j.title + ". " + j.now + " " + j.expect);
        k.setOnClickListener(v -> openDetail(j.key));
        Design.pressable(k);
        return k;
    }

    private View doneRow(Context c, BasicJourney.Journey j) {
        LinearLayout r = new LinearLayout(c); r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, Design.dp(c, 10), 0, Design.dp(c, 10)); r.setMinimumHeight(Design.dp(c, 52));
        r.addView(endMark(c, j.end, 26));
        LinearLayout col = new LinearLayout(c); col.setOrientation(LinearLayout.VERTICAL);
        col.addView(BasicView.text(c, j.endTitle, 14f, Design.TEXT(), Design.sansBold()));
        col.addView(BasicView.text(c, when(j.ts) + (j.line.isEmpty() ? "" : " · " + j.line), 12f, Design.DIM(), Design.sans()));
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f); cl.leftMargin = Design.dp(c, 12);
        r.addView(col, cl);
        r.addView(BasicView.text(c, j.venue, 14f, Design.DIM(), Design.sansBold()));
        r.setOnClickListener(v -> openDetail(j.key));
        Design.pressable(r);
        return r;
    }

    private static String when(long ms) {
        if (ms <= 0) return "";
        java.util.Calendar now = java.util.Calendar.getInstance(), t = java.util.Calendar.getInstance();
        t.setTimeInMillis(ms);
        String hm = BasicJourney.hhmm(ms, TimeZone.getDefault());
        if (now.get(java.util.Calendar.YEAR) == t.get(java.util.Calendar.YEAR) && now.get(java.util.Calendar.DAY_OF_YEAR) == t.get(java.util.Calendar.DAY_OF_YEAR)) return "Today " + hm;
        now.add(java.util.Calendar.DAY_OF_YEAR, -1);
        if (now.get(java.util.Calendar.YEAR) == t.get(java.util.Calendar.YEAR) && now.get(java.util.Calendar.DAY_OF_YEAR) == t.get(java.util.Calendar.DAY_OF_YEAR)) return "Yesterday " + hm;
        return new java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US).format(new java.util.Date(ms));
    }

    /** n segments: done ones green, the current one orange, the rest quiet. */
    static View bar(Context c, int n, int at) {
        LinearLayout b = new LinearLayout(c);
        for (int i = 0; i < n; i++) {
            View s = new View(c);
            s.setBackground(Design.roundBg(c, i < at ? Design.IN() : i == at ? Design.ACCENT() : Design.SURFACE2(), 3));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, Design.dp(c, 5), 1f);
            if (i > 0) lp.leftMargin = Design.dp(c, 4);
            b.addView(s, lp);
        }
        b.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return b;
    }

    private static TextView endMark(Context c, BasicJourney.End e, int sizeDp) {
        int bg = e == BasicJourney.End.DONE ? Design.IN() : e == BasicJourney.End.NEEDS_YOU ? Design.RED() : Design.SURFACE2();
        int ink = e == BasicJourney.End.DONE ? 0xFF04130D : e == BasicJourney.End.NEEDS_YOU ? 0xFFFFFFFF : Design.DIM();
        TextView t = BasicView.text(c, e == BasicJourney.End.DONE ? "✓" : e == BasicJourney.End.NEEDS_YOU ? "!" : "↺", 13f, ink, Design.sansBold());
        t.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable(); g.setShape(GradientDrawable.OVAL); g.setColor(bg);
        t.setBackground(g);
        int s = Design.dp(c, sizeDp);
        t.setLayoutParams(new LinearLayout.LayoutParams(s, s));
        t.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return t;
    }

    // ---- one trade, in full plain words ----

    private void detail(BasicJourney.Journey j) {
        Context c = act;
        TextView back = BasicView.text(c, "‹  Activity", 13.5f, Design.DIM(), Design.sansBold());
        back.setMinHeight(Design.dp(c, 44)); back.setGravity(Gravity.CENTER_VERTICAL);
        back.setOnClickListener(v -> { open = null; sig = ""; render(); });
        root.addView(back);
        root.addView(BasicView.h1(c, j.title), Ui.wide(c, 2, 2));
        if (!j.line.isEmpty()) root.addView(BasicView.sub(c, j.venue + "  " + j.line), Ui.wide(c, 0, 14));
        if (j.end != null) root.addView(ending(c, j), Ui.wide(c, 0, 14));
        for (int i = 0; i < j.steps.size(); i++) {
            boolean doneStep = i < j.at, cur = i == j.at && j.running();
            root.addView(step(c, i, j.steps.get(i), doneStep, cur, cur ? j.now + (j.expect.isEmpty() ? "" : " " + j.expect + ".") : null, i == j.steps.size() - 1));
        }
        if (j.steps.isEmpty() && j.running()) root.addView(BasicView.sub(c, j.now + " " + j.expect + "."), Ui.wide(c, 0, 10));
        if (j.running() && !j.safety.isEmpty()) {
            LinearLayout safe = new LinearLayout(c); safe.setOrientation(LinearLayout.VERTICAL);
            safe.setBackground(Design.roundBg(c, Design.isDark() ? 0x1F3FD0A2 : 0x1412A97E, 14));
            int p = Design.dp(c, 12); safe.setPadding(p, p, p, p);
            safe.addView(BasicView.text(c, "If something goes wrong", 13f, Design.TEXT(), Design.sansBold()));
            safe.addView(BasicView.sub(c, j.safety));
            root.addView(safe, Ui.wide(c, 8, 10));
            if ("①".equals(j.venue) && !j.key.startsWith("d:"))
                root.addView(BasicView.sub(c, "Can I close the app? Yes. Keep the node running and Dexicon finishes this."), Ui.wide(c, 0, 10));
        }
        if (j.yourMove) {
            TextView go = BasicView.cta(c, "Answer the offer", false);
            go.setOnClickListener(v -> act.basicGo(BasicView.ATOMIX, null, true));
            root.addView(go, Ui.wide(c, 6, 10));
        }
        if (j.end == BasicJourney.End.DONE && j.title.startsWith("Swapping USDT to MxUSD")) {
            TextView go = BasicView.cta(c, "Buy MINIMA with it", false);
            go.setOnClickListener(v -> act.basicGo(BasicView.POOLS, true, false));
            root.addView(go, Ui.wide(c, 6, 10));
        }
        TextView adv = BasicView.text(c, "See full details in Advanced  ›", 13f, Design.ACCENT(), Design.sansBold());
        adv.setMinHeight(Design.dp(c, 44)); adv.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        adv.setOnClickListener(v -> act.setBasic(false, MainActivity.TAB_ACTIVITY));
        root.addView(adv, Ui.wide(c, 6, 0));
    }

    private static View ending(Context c, BasicJourney.Journey j) {
        LinearLayout e = new LinearLayout(c);
        int bg = j.end == BasicJourney.End.DONE ? (Design.isDark() ? 0x1F3FD0A2 : 0x1412A97E)
                : j.end == BasicJourney.End.NEEDS_YOU ? (Design.isDark() ? 0x29FF5C5C : 0x1AE5484D) : Design.SURFACE2();
        e.setBackground(Design.roundBg(c, bg, 16));
        int p = Design.dp(c, 14); e.setPadding(p, p, p, p);
        e.addView(endMark(c, j.end, 30));
        LinearLayout col = new LinearLayout(c); col.setOrientation(LinearLayout.VERTICAL);
        col.addView(BasicView.text(c, j.endTitle, 15f, Design.TEXT(), Design.sansBold()));
        if (!j.endBody.isEmpty()) col.addView(BasicView.sub(c, j.endBody));
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f); cl.leftMargin = Design.dp(c, 12);
        e.addView(col, cl);
        return e;
    }

    private static View step(Context c, int i, String title, boolean done, boolean cur, String desc, boolean last) {
        LinearLayout r = new LinearLayout(c);
        LinearLayout rail = new LinearLayout(c); rail.setOrientation(LinearLayout.VERTICAL); rail.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView dot = BasicView.text(c, done ? "✓" : String.valueOf(i + 1), 12f, done ? 0xFF04130D : cur ? Design.ON_ACCENT() : Design.DIM(), Design.sansBold());
        dot.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable(); g.setShape(GradientDrawable.OVAL);
        g.setColor(done ? Design.IN() : cur ? Design.ACCENT() : Design.SURFACE2());
        dot.setBackground(g);
        rail.addView(dot, new LinearLayout.LayoutParams(Design.dp(c, 28), Design.dp(c, 28)));
        if (!last) {
            View line = new View(c); line.setBackgroundColor(done ? Design.IN() : Design.SURFACE2());
            rail.addView(line, new LinearLayout.LayoutParams(Design.dp(c, 2), 0, 1f));
        }
        r.addView(rail, new LinearLayout.LayoutParams(Design.dp(c, 28), LinearLayout.LayoutParams.MATCH_PARENT));
        LinearLayout col = new LinearLayout(c); col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(Design.dp(c, 12), Design.dp(c, 4), 0, Design.dp(c, 18));
        col.addView(BasicView.text(c, title, 15f, done || cur ? Design.TEXT() : Design.DIM(), cur ? Design.sansBold() : Design.sans()));
        if (desc != null) col.addView(BasicView.sub(c, desc));
        r.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return r;
    }

    // ---- Home's live strip: the newest running trade ----

    void liveStrip(LinearLayout into) {
        BasicJourney.Journey run = null;
        for (BasicJourney.Journey j : all()) if (j.running() && !j.key.startsWith("o:")) { run = j; break; }
        into.removeAllViews();
        if (run == null) return;
        Context c = act;
        LinearLayout s = new LinearLayout(c); s.setGravity(Gravity.CENTER_VERTICAL);
        s.setBackground(Design.roundBg(c, Design.ACCENT_SOFT(), 16));
        int p = Design.dp(c, 12); s.setPadding(p, Design.dp(c, 10), p, Design.dp(c, 10));
        LinearLayout col = new LinearLayout(c); col.setOrientation(LinearLayout.VERTICAL);
        col.addView(BasicView.text(c, run.title, 14f, Design.TEXT(), Design.sansBold()));
        col.addView(BasicView.text(c, run.now + (run.expect.isEmpty() ? "" : " · " + run.expect), 12f, Design.DIM(), Design.sans()));
        s.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        if (!run.steps.isEmpty()) {
            View b = bar(c, run.steps.size(), run.at);
            LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(Design.dp(c, 44), LinearLayout.LayoutParams.WRAP_CONTENT);
            bl.leftMargin = Design.dp(c, 10); bl.rightMargin = Design.dp(c, 6);
            s.addView(b, bl);
        }
        s.addView(BasicView.chevron(c));
        final String key = run.key;
        s.setContentDescription(run.title + ". " + run.now);
        s.setOnClickListener(v -> act.basicShowActivity(key));
        Design.pressable(s);
        into.addView(s, Ui.wide(c, 0, 12));
    }
}
