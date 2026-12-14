package com.yindun.child;

import static com.yindun.child.Ui.*;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 子女端首页、预警详情及家人管理。 */
public class MainActivity extends Activity implements Hub.Listener {
    private static final String[] STAGE_NAME = {"", "建立信任", "制造恐慌", "隔离家人", "索要钱款"};

    private FrameLayout host;          // 首页 / 详情 两个页面在这里切换
    private View detailPage;

    private TextView tvName, tvState, tvAvatar;
    private View dotState;
    private LinearLayout summary, listBox, tabs, pairBanner;
    private boolean developerVisible, receivedSnapshot;
    private long synced;
    private String renderedDay;
    private String filter = "全部";
    private List<Alert> last = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Conf.get().init(this);
        Notify.init(this);

        light(getWindow());
        host = new FrameLayout(this);
        host.setBackgroundColor(BG);
        View homePage = buildHome();
        host.addView(homePage, new FrameLayout.LayoutParams(-1, -1));
        setContentView(host);

        askNotificationPermission();

        // 起前台服务：保住进程，SSE 才能在后台活着
        Intent svc = new Intent(this, WatchService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
        else startService(svc);

        Hub.get().start(this);
        Hub.get().addListener(this);
    }

    @Override
    protected void onDestroy() {
        Hub.get().removeListener(this);
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        clock.run();
        refreshName();
    }

    @Override protected void onPause() {
        host.removeCallbacks(clock);
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        if (detailPage != null) { closeDetail(); return; }
        super.onBackPressed();
    }

    // ==========================================================================
    //  首页
    // ==========================================================================

    private View buildHome() {
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout page = column(this);
        page.setPadding(dp(EDGE), dp(12), dp(EDGE), dp(24));
        scroll.addView(page, new ScrollView.LayoutParams(-1, -2));

        LinearLayout bar = row(this);
        LinearLayout person = row(this);
        person.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showElders(); }
        });
        FrameLayout avatar = new FrameLayout(this);
        tvAvatar = label(this, "", PAGE, BRAND, BOLD);
        tvAvatar.setGravity(Gravity.CENTER);
        tvAvatar.setBackground(shape(this, ICON_BG, 22, 0));
        avatar.addView(tvAvatar);
        dotState = new View(this);
        avatar.addView(dotState, new FrameLayout.LayoutParams(dp(12), dp(12), Gravity.BOTTOM | Gravity.END));
        person.addView(avatar, new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout who = column(this);
        who.setPadding(dp(12), 0, dp(4), 0);
        tvName = lines(label(this, "", PAGE, INK, BOLD), 1);
        tvState = lines(label(this, "", NOTE, INK3, NORMAL), 1);
        tvName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        who.addView(tvName);
        who.addView(tvState);
        person.addView(who, flex());
        bar.addView(person, flex());
        ImageView gear = icon(this, R.drawable.ic_settings, INK2);
        gear.setBackground(shape(this, CARD, 20, LINE));
        gear.setContentDescription("设置");
        gear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showSettings(); }
        });
        bar.addView(gear, new LinearLayout.LayoutParams(dp(40), dp(40)));
        page.addView(bar);

        // 未配对时看的是公开演示账号的真实数据：用一条细提示说清楚，不再用大卡片说"仅显示示例"
        pairBanner = row(this);
        pairBanner.setGravity(Gravity.CENTER_VERTICAL);
        pairBanner.setPadding(dp(14), dp(10), dp(10), dp(10));
        pairBanner.setBackground(shape(this, WARN_BG, 12, WARN_BG));
        pairBanner.addView(lines(label(this, "正在查看演示数据，配对后只显示家人的预警", NOTE, WARN, NORMAL), 2), flex());
        TextView pair = lines(label(this, "去配对", NOTE, BRAND, BOLD), 1);
        pair.setPadding(dp(12), dp(6), dp(4), dp(6));
        pairBanner.addView(pair);
        pairBanner.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showPair(); }
        });
        page.addView(pairBanner, below(16));
        summary = statusCard(this, 0);
        page.addView(summary, below(16));
        tabs = row(this);
        page.addView(tabs, below(GAP));
        listBox = column(this);
        page.addView(listBox);
        refreshName();
        return scroll;
    }

    private LinearLayout.LayoutParams below(int gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(gap);
        return lp;
    }

    private LinearLayout.LayoutParams flex() {
        return new LinearLayout.LayoutParams(0, -2, 1f);
    }

    private void refreshName() {
        pairBanner.setVisibility(Conf.get().paired() ? View.GONE : View.VISIBLE);
        String name = Conf.get().elderName();
        tvName.setText(name + " ▾");
        tvAvatar.setText(first(name));
        renderList(last);
    }

    @Override public void onList(final List<Alert> list) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                last = new ArrayList<>(list);
                // 首次注册时 Hub 也会回放快照，不能把打开页面当作同步。
                if (receivedSnapshot) synced = System.currentTimeMillis();
                receivedSnapshot = true;
                renderList(last);
                renderState(Hub.get().state());
            }
        });
    }

    @Override public void onNew(Alert a) { /* onList 已更新页面 */ }

    @Override public void onState(String state) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if ("live".equals(state)) synced = System.currentTimeMillis();
                renderState(state);
            }
        });
    }

    private final Runnable clock = new Runnable() {
        @Override public void run() {
            renderState(Hub.get().state());
            if (!day(System.currentTimeMillis()).equals(renderedDay)) renderList(last);
            host.postDelayed(this, 30000);
        }
    };

    private void renderState(String state) {
        boolean live = "live".equals(state);
        dotState.setBackground(shape(this, live ? OK : INK3, 6, BG));
        long minutes = Math.max(0, (System.currentTimeMillis() - synced) / 60000);
        String lead = Conf.get().paired() ? "守护中" : "演示模式";
        String sync = synced == 0 ? lead : lead + " · " + (minutes == 0 ? "刚刚" : minutes + " 分钟前") + "同步";
        tvState.setText(live ? sync : "正在重新连接…");
        tvState.setOnClickListener("down".equals(state) ? new View.OnClickListener() {
            @Override public void onClick(View v) { Hub.get().restart(); }
        } : null);
        tvState.setClickable("down".equals(state));
    }

    private static String day(long ts) {
        return ts > 0 ? new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(new Date(ts)) : "";
    }

    private static String dayTitle(long ts) {
        if (ts <= 0) return "更早";
        Calendar now = Calendar.getInstance();
        String key = day(ts);
        if (key.equals(day(now.getTimeInMillis()))) return "今天";
        now.add(Calendar.DATE, -1);
        return key.equals(day(now.getTimeInMillis())) ? "昨天" : key;
    }

    private static String time(Alert a) {
        return a.time.isEmpty() && a.ts > 0
                ? new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(a.ts)) : a.time;
    }

    private String title(Alert a) {
        String t = a.title.isEmpty() ? "可疑情况" : AlertCopy.named(AlertCopy.title(a.title), Conf.get().elderName());
        return AlertCopy.titled(t, kind(a));
    }

    private static String kind(Alert a) {
        return AlertCopy.kind(a.title, a.body, a.why, a.summary);
    }

    /** 列表卡片标题：认得出骗局类别就直接说类别，一屏几条才不会长得一模一样 */
    private String cardTitle(Alert a) {
        String k = kind(a);
        if (k.isEmpty()) return title(a);
        String t = AlertCopy.title(a.title);
        return "疑似" + k + (t.contains("短信") ? "短信" : t.contains("微信") ? "微信" : t.contains("电话") || t.contains("来电") ? "电话" : "");
    }

    private String excerpt(Alert a) {
        String value = a.summary == null ? "" : a.summary.trim();
        if (value.isEmpty() && a.why != null) {
            List<String> evidence = new ArrayList<>();
            for (String part : a.why.split("\\s*[·、+]\\s*")) {
                String clean = AlertCopy.evidence(part);
                if (!clean.isEmpty()) evidence.add(clean);
            }
            value = TextUtils.join(" · ", evidence);
        }
        if (value.isEmpty()) value = a.body;
        return value.isEmpty() ? title(a) : AlertCopy.named(AlertCopy.body(value), Conf.get().elderName());
    }

    private int tone(Alert a) {
        return a.rank() >= 3 ? BAD : a.rank() == 2 ? WARN : INK2;
    }

    private TextView badge(Alert a) {
        return tag(this, a.rank() >= 3 ? "高风险" : a.rank() == 2 ? "可疑" : "留意", tone(a));
    }

    private void stat(LinearLayout parent, String name, String value) {
        LinearLayout cell = column(this);
        cell.addView(lines(label(this, value, STATUS, INK, BOLD), 1));
        cell.addView(lines(label(this, name, TIME, INK3, NORMAL), 1));
        parent.addView(cell, flex());
    }

    private void renderSummary(List<Alert> list) {
        summary.removeAllViews();
        Alert highest = null;
        int today = 0, high = 0, unknown = 0;
        for (Alert a : list) {
            if (a.rank() >= 3) high++;
            if (a.ts <= 0) unknown++;
            if (!renderedDay.equals(day(a.ts))) continue;
            today++;
            if (highest == null || a.rank() > highest.rank()) highest = a;
        }
        Alert latest = list.isEmpty() ? null : list.get(0);
        String name = Conf.get().elderName();
        // 历史接口只留下时分，没有日期时不可断言今天平安。
        String headline = today > 0 ? "今天有 " + today + " 条需要关注"
                : unknown > 0 ? "最近有 " + list.size() + " 条预警" : "今天一切正常";
        if (today == 0 && unknown > 0) {
            for (Alert a : list) if (highest == null || a.rank() > highest.rank()) highest = a;
        }
        LinearLayout head = row(this);
        head.addView(lines(label(this, headline, STATUS, INK, BOLD), 1), flex());
        head.addView(highest == null ? tag(this, "平安", OK) : badge(highest));
        summary.addView(head);
        String description = latest == null ? name + "近期没有可疑情况。"
                : (today == 0 ? "最近一次 · " : "") + time(latest) + " " + excerpt(latest);
        TextView note = lines(label(this, description, BODY, INK2, NORMAL), 3);
        note.setLineSpacing(dp(4), 1);
        summary.addView(note, below(8));
        LinearLayout stats = row(this);
        stats.setPadding(0, dp(12), 0, 0);
        stat(stats, "全部预警", String.valueOf(list.size()));
        stat(stats, "其中高风险", String.valueOf(high));
        stat(stats, latest != null && !"今天".equals(dayTitle(latest.ts)) ? "最近一次（" + dayTitle(latest.ts) + "）" : "最近一次",
                latest == null || time(latest).isEmpty() ? "—" : time(latest));
        summary.addView(new View(this), new LinearLayout.LayoutParams(-1, dp(16)));
        divide(summary);
        summary.addView(stats);

        LinearLayout actions = row(this);
        TextView call = smallButton(this, "给" + name + "打电话", true);
        call.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        call.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { callElder(); }
        });
        actions.addView(call, flex());
        TextView detail = smallButton(this, "查看详情", false);
        detail.setEnabled(latest != null);
        detail.setTextColor(latest == null ? INK3 : INK);
        detail.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { if (latest != null) openDetail(latest); }
        });
        LinearLayout.LayoutParams lp = flex();
        lp.leftMargin = dp(8);
        actions.addView(detail, lp);
        summary.addView(actions, below(16));
    }

    private void renderTabs(boolean transfer) {
        tabs.removeAllViews();
        if (!transfer && filter.equals("转账")) filter = "全部";
        for (String name : new String[]{"全部", "电话", "短信", "微信", "转账"}) {
            if (!transfer && name.equals("转账")) continue;
            boolean on = name.equals(filter);
            LinearLayout tab = column(this);
            TextView t = lines(label(this, name, MAIN, on ? INK : INK3, on ? MEDIUM : NORMAL), 1);
            t.setGravity(Gravity.CENTER);
            tab.addView(t, new LinearLayout.LayoutParams(-1, dp(36)));
            View bar = new View(this);
            bar.setBackgroundColor(on ? BRAND : LINE);
            tab.addView(bar, new LinearLayout.LayoutParams(-1, dp(on ? 2 : 1)));
            tab.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { filter = name; renderList(last); }
            });
            tabs.addView(tab, flex());
        }
    }

    private void renderList(List<Alert> list) {
        renderedDay = day(System.currentTimeMillis());
        renderSummary(list);
        boolean transfer = false;
        for (Alert a : list) if ("转账".equals(a.channelWord())) transfer = true;
        renderTabs(transfer);
        listBox.removeAllViews();
        Map<String, List<Alert>> groups = new TreeMap<>(Collections.reverseOrder());
        for (Alert a : list) {
            if (!"全部".equals(filter) && !filter.equals(a.channelWord())) continue;
            String key = day(a.ts);
            if (!groups.containsKey(key)) groups.put(key, new ArrayList<>());
            groups.get(key).add(a);
        }
        for (List<Alert> group : groups.values()) {
            TextView date = label(this, dayTitle(group.get(0).ts), NOTE, INK3, NORMAL);
            date.setPadding(dp(4), dp(16), 0, 0);
            listBox.addView(date);
            for (Alert a : group) listBox.addView(card(a), below(8));
        }
        if (!groups.isEmpty()) return;
        LinearLayout empty = statusCard(this, 0);
        empty.setGravity(Gravity.CENTER_HORIZONTAL);
        empty.addView(iconBlock(this, R.drawable.ic_shield, INK2));
        TextView heading = label(this, list.isEmpty() ? "一切正常" : "该分类暂无预警记录", SECTION, INK, BOLD);
        heading.setGravity(Gravity.CENTER);
        empty.addView(heading, below(12));
        TextView copy = label(this, list.isEmpty() ? Conf.get().elderName() + "收到可疑短信、来电或转账时，会第一时间推送到这里"
                : "选择「全部」查看其他预警", NOTE, INK3, NORMAL);
        copy.setGravity(Gravity.CENTER);
        empty.addView(copy, below(4));
        listBox.addView(empty, below(16));
    }

    private View card(Alert a) {
        LinearLayout card = statusCard(this, 0);
        card.setOrientation(LinearLayout.HORIZONTAL);
        String channel = a.channelWord();
        int res = "电话".equals(channel) ? R.drawable.ic_phone : "短信".equals(channel) ? R.drawable.ic_mail
                : "微信".equals(channel) ? R.drawable.ic_chat : "转账".equals(channel) ? R.drawable.ic_wallet : R.drawable.ic_warning;
        addIcon(card, res, tone(a)).setContentDescription(source(a));
        LinearLayout col = column(this);
        card.addView(col, flex());
        LinearLayout head = row(this);
        head.addView(lines(label(this, cardTitle(a), MAIN, INK, MEDIUM), 1), flex());
        TextView time = label(this, time(a), TIME, INK3, NORMAL);
        time.setPadding(dp(8), 0, 0, 0);
        head.addView(time);
        col.addView(head);
        String value = a.body.isEmpty() ? excerpt(a) : AlertCopy.named(AlertCopy.body(a.body), Conf.get().elderName());
        TextView copy = lines(label(this, value, NOTE, INK2, NORMAL), 2);
        copy.setLineSpacing(dp(4), 1);
        col.addView(copy, below(4));
        LinearLayout foot = row(this);
        boolean blocked = "block".equals(a.level) && !"通话复盘".equals(source(a));
        foot.addView(tag(this, blocked ? "已拦截" : "已提醒", tone(a)));
        TextView origin = lines(label(this, source(a), TIME, INK3, NORMAL), 1);
        origin.setPadding(dp(8), 0, dp(8), 0);
        foot.addView(origin);
        if (Conf.get().handled(a.id)) foot.addView(tag(this, "已处理", OK));
        col.addView(foot, below(8));
        card.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { openDetail(a); }
        });
        return card;
    }

    private static String source(Alert a) {
        if (a.why != null && a.why.startsWith("通话录音复盘")) return "通话复盘";
        return a.channelWord();
    }

    // ==========================================================================
    //  详情页
    // ==========================================================================

    private void openDetail(final Alert a) {
        if (detailPage != null) host.removeView(detailPage);
        String name = Conf.get().elderName();

        LinearLayout root = column(this);
        root.setBackgroundColor(BG);
        root.setClickable(true);

        LinearLayout bar = hbox();
        bar.setPadding(dp(4), 0, dp(16), 0);
        ImageView back = icon(this, R.drawable.ic_back, INK2);
        back.setContentDescription("返回");
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { closeDetail(); }
        });
        bar.addView(back, new LinearLayout.LayoutParams(dp(44), dp(52)));
        bar.addView(text("预警详情", PAGE, INK, true));
        root.addView(bar);

        ScrollView sv = new ScrollView(this);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout col = vbox();
        col.setPadding(dp(16), 0, dp(16), dp(20));
        sv.addView(col);
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));

        // ---------- 概要 ----------
        LinearLayout sum = statusCard(this, tone(a));
        LinearLayout r1 = hbox();
        r1.addView(badge(a));
        TextView src = tag(this, source(a), INK2);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
        slp.leftMargin = dp(8);
        r1.addView(src, slp);
        sum.addView(r1);
        // 标题里的「（冒充客服退款）」是补充说明，跟着正文一起排会在词中间断行。
        // 详情页把括号内容拆成一行小字，主标题才能完整落在一行里。
        String full = title(a);
        String main = full, sub = null;
        int pi = full.indexOf('（');
        if (pi > 0 && full.endsWith("）")) {
            main = full.substring(0, pi).trim();
            sub = full.substring(pi + 1, full.length() - 1).trim();
        }
        TextView title = lines(text(main, STATUS, INK, true), 1);
        title.setLineSpacing(dp(4), 1f);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, -2);
        tlp.topMargin = dp(12);
        sum.addView(title, tlp);
        if (sub != null && sub.length() > 0) {
            TextView st = text(sub, NOTE, INK3, false);
            LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(-1, -2);
            stlp.topMargin = dp(4);
            sum.addView(st, stlp);
        }
        TextView meta = text(dayTitle(a.ts) + " " + time(a), TIME, INK3, false);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-1, -2);
        mlp.topMargin = dp(4);
        sum.addView(meta, mlp);

        int st = stageOf(a);
        if (st > 0) {
            View hr = new View(this);
            hr.setBackgroundColor(LINE2);
            LinearLayout.LayoutParams hrlp = new LinearLayout.LayoutParams(-1, dp(1));
            hrlp.topMargin = dp(16);
            sum.addView(hr, hrlp);
            TextView sl = text("骗局进度", TIME, INK3, false);
            LinearLayout.LayoutParams sllp = new LinearLayout.LayoutParams(-1, -2);
            sllp.topMargin = dp(12);
            sum.addView(sl, sllp);
            LinearLayout grid = hbox();
            for (int i = 1; i <= 4; i++) {
                LinearLayout cell = vbox();
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                View b = new View(this);
                b.setBackground(round(i <= st ? (i > 2 ? BAD : WARN) : LINE, 3));
                cell.addView(b, new LinearLayout.LayoutParams(-1, dp(4)));
                TextView l = lines(text(STAGE_NAME[i], TIME, i == st ? BAD : INK2, i == st), 1);
                LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(-2, -2);
                llp.topMargin = dp(4);
                cell.addView(l, llp);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, -2, 1f);
                if (i > 1) clp.leftMargin = dp(4);
                grid.addView(cell, clp);
            }
            LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(-1, -2);
            glp.topMargin = dp(8);
            sum.addView(grid, glp);
        }
        col.addView(sum);

        // ---------- 发生了什么 ----------
        List<String> qs = quotes(a.body);
        // 原文摘录单独成块，正文只留「来自 xx：提到…」这句，避免同一句话出现两遍
        String plain = AlertCopy.named(AlertCopy.body(stripQuotes(a.body).replace("： ", "：")), name).replaceAll("[：:]\\s*$", "");
        if (plain.length() > 0 || !qs.isEmpty() || (a.summary != null && a.summary.length() > 0)) {
            LinearLayout what = panel();
            what.addView(text("事件详情", SECTION, INK, true));
            if (a.summary != null && a.summary.length() > 0) {
                TextView sm = text("情况摘要 · " + AlertCopy.named(AlertCopy.body(a.summary), name), BODY, BRAND, false);
                sm.setLineSpacing(dp(4), 1f);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.topMargin = dp(8);
                what.addView(sm, lp);
            }
            if (plain.length() > 0) {
                TextView b = text(plain, BODY, INK2, false);
                b.setLineSpacing(dp(4), 1f);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.topMargin = dp(8);
                what.addView(b, lp);
            }
            for (String q : qs) {
                TextView qt = text("“" + q + "”", NOTE, INK2, false);
                qt.setBackground(round(BG, R_ICON));
                qt.setPadding(dp(8), dp(8), dp(8), dp(8));
                qt.setLineSpacing(dp(4), 1f);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                lp.topMargin = dp(4);
                what.addView(qt, lp);
            }
            col.addView(what, panelLp());
        }

        // ---------- 判定依据 ----------
        if (a.why != null && a.why.trim().length() > 0) {
            LinearLayout why = panel();
            why.addView(text("判定依据", SECTION, INK, true));
            FlowRow chips = new FlowRow(this, dp(4));
            for (String part : a.why.split("\\s*[·、+]\\s*")) {
                String value = AlertCopy.evidence(part);
                if (value.isEmpty()) continue;
                TextView ch = tag(this, value, BRAND);
                chips.addView(ch);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = dp(8);
            why.addView(chips, lp);
            if (chips.getChildCount() > 0) col.addView(why, panelLp());
        }

        // ---------- 建议 ----------
        LinearLayout tip = panel();
        tip.addView(text("处置建议", SECTION, INK, true));
        String[] steps = a.rank() >= 3
                ? new String[]{"立即致电" + name + "，确认未转账、未透露验证码",
                "提醒" + name + "：公检法机关与银行不会通过电话要求转账",
                "如资金已转出，请立即拨打 96110 反诈专线"}
                : new String[]{"致电" + name + "，了解来电情况",
                "提醒" + name + "：陌生人提出涉及钱款的要求，应先挂断并与家人核实",
                "如无法判断，可拨打 96110 反诈专线咨询"};
        for (int i = 0; i < steps.length; i++) {
            LinearLayout row = hbox();
            row.setGravity(Gravity.TOP);
            row.setMinimumHeight(dp(ROW));
            TextView n = text(String.valueOf(i + 1), TIME, CARD, true);
            n.setGravity(Gravity.CENTER);
            n.setBackground(round(BRAND, 11));
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(dp(22), dp(22));
            nlp.topMargin = dp(1);
            row.addView(n, nlp);
            TextView s = text(steps[i], BODY, INK, false);
            s.setLineSpacing(dp(4), 1f);
            LinearLayout.LayoutParams slp2 = new LinearLayout.LayoutParams(0, -2, 1f);
            slp2.leftMargin = dp(8);
            row.addView(s, slp2);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(-1, -2);
            rlp.topMargin = dp(4);
            tip.addView(row, rlp);
        }
        col.addView(tip, panelLp());

        if (a.why != null && a.why.contains("转写来源")) {
            TextView note = text("通话录音已在云端删除，仅保留上述关键语句", TIME, INK3, false);
            note.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = dp(12);
            col.addView(note, lp);
        }

        // ---------- 底部操作 ----------
        LinearLayout act = hbox();
        act.setBackgroundColor(CARD);
        act.setPadding(dp(16), dp(12), dp(16), dp(16));
        TextView call = primary(this, "给" + name + "打电话", a.rank() >= 2);
        call.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        call.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { callElder(); }
        });
        act.addView(call, new LinearLayout.LayoutParams(0, dp(48), 1.5f));
        final boolean done = Conf.get().handled(a.id);
        TextView mark = secondary(this, done ? "撤销处理" : "标记已处理");
        mark.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                Conf.get().handled(a.id, !done);
                closeDetail();
                renderList(last);
            }
        });
        LinearLayout.LayoutParams mlp2 = new LinearLayout.LayoutParams(0, dp(48), 1f);
        mlp2.leftMargin = dp(8);
        act.addView(mark, mlp2);
        View top = new View(this);
        top.setBackgroundColor(LINE);
        root.addView(top, new LinearLayout.LayoutParams(-1, dp(1)));
        root.addView(act, new LinearLayout.LayoutParams(-1, -2));

        detailPage = root;
        host.addView(root, new FrameLayout.LayoutParams(-1, -1));
        root.setTranslationX(getResources().getDisplayMetrics().widthPixels);
        root.animate().translationX(0).setDuration(220).start();
    }

    private void closeDetail() {
        final View v = detailPage;
        detailPage = null;
        if (v == null) return;
        v.animate().translationX(getResources().getDisplayMetrics().widthPixels).setDuration(200)
                .withEndAction(new Runnable() {
                    @Override public void run() { host.removeView(v); }
                }).start();
    }

    private LinearLayout panel() { return statusCard(this, 0); }

    private LinearLayout.LayoutParams panelLp() { return below(GAP); }

    private void callElder() {
        String p = Conf.get().elderPhone();
        if (p.length() < 5) {
            Toast.makeText(this, "请先在「设置」中填写" + Conf.get().elderName() + "的手机号码", Toast.LENGTH_LONG).show();
            showSettings();
            return;
        }
        // 用拨号盘而不是直接拨出：子女端不需要电话权限，也让子女自己按下拨号键
        startActivity(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + p)));
    }

    // ==========================================================================
    //  解析：阶段、原话
    // ==========================================================================

    private static final Pattern STAGE = Pattern.compile("S([1-4])");
    private static final Pattern QUOTE = Pattern.compile("「([^」]{2,60})」");

    /** 从判据里认出"第几步"（云端写成 "S4要钱" 这种） */
    private int stageOf(Alert a) {
        Matcher m = STAGE.matcher(a.why == null ? "" : a.why);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    private List<String> quotes(String body) {
        List<String> out = new ArrayList<>();
        Matcher m = QUOTE.matcher(body == null ? "" : body);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    private String stripQuotes(String body) {
        if (body == null) return "";
        return QUOTE.matcher(body).replaceAll("").replaceAll("\\s+$", "").trim();
    }

    // ==========================================================================
    //  设置
    // ==========================================================================

    private void showSettings() {
        LinearLayout box = vbox();

        final EditText edName = field(box, "老人称呼", Conf.get().elderName(), InputType.TYPE_CLASS_TEXT);
        final EditText edPhone = field(box, "老人手机号码（用于一键致电）", Conf.get().elderPhone(), InputType.TYPE_CLASS_PHONE);
        TextView pairState = text(pairedText(), NOTE, Conf.get().paired() ? OK : INK3, true);
        LinearLayout.LayoutParams psl = new LinearLayout.LayoutParams(-2, -2);
        psl.topMargin = dp(16);
        box.addView(pairState, psl);

        final CheckBox cbSound = new CheckBox(this);
        cbSound.setText("收到预警时响铃并振动");
        cbSound.setTextSize(BODY);
        cbSound.setTextColor(INK);
        cbSound.setButtonTintList(android.content.res.ColorStateList.valueOf(BRAND));
        cbSound.setChecked(Conf.get().sound());
        LinearLayout.LayoutParams cblp = new LinearLayout.LayoutParams(-2, -2);
        cblp.topMargin = dp(12);
        box.addView(cbSound, cblp);

        TextView note = text("保存后将自动重新连接", NOTE, INK3, false);
        note.setPadding(0, dp(12), 0, dp(12));
        box.addView(note);
        LinearLayout developer = column(this);
        developer.addView(text("开发者选项", SECTION, INK, true));
        EditText edServer = field(developer, "服务器地址", Conf.get().server(), InputType.TYPE_TEXT_VARIATION_URI);
        developer.setVisibility(developerVisible ? View.VISIBLE : View.GONE);
        box.addView(developer);
        note.setOnClickListener(new View.OnClickListener() {
            private long lastTap;
            private int taps;
            @Override public void onClick(View v) {
                long now = android.os.SystemClock.uptimeMillis();
                taps = now - lastTap > 1000 ? 1 : taps + 1;
                lastTap = now;
                if (taps == 5) {
                    developerVisible = true;
                    developer.setVisibility(View.VISIBLE);
                    edServer.requestFocus();
                }
            }
        });

        new Ui.Sheet(this)
                .setTitle("设置")
                .setView(box)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        Conf.get().elderName(edName.getText().toString());
                        Conf.get().elderPhone(edPhone.getText().toString().replaceAll("\\s+", ""));
                        Conf.get().server(edServer.getText().toString());
                        Conf.get().sound(cbSound.isChecked());
                        Hub.get().restart();
                        refreshName();
                        Toast.makeText(MainActivity.this, "已保存，正在重新连接", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton(Conf.get().paired() ? "重新配对" : "配对", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { showPair(); }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 输入老人手机上显示的 6 位配对码 */
    private void showPair() {
        LinearLayout box = vbox();
        TextView tip = text("请在老人手机「银盾 → 设置 → 初始设置向导 → 子女端配对」中获取配对码，10 分钟内有效。", BODY, INK2, false);
        tip.setLineSpacing(dp(4), 1f);
        box.addView(tip);
        final EditText ed = new EditText(this);
        ed.setInputType(InputType.TYPE_CLASS_NUMBER);
        inputStyle(ed);
        ed.setTextSize(STATUS);
        ed.setGravity(Gravity.CENTER);
        ed.setHint("6 位数字");
        ed.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(6)});
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(12);
        box.addView(ed, lp);
        new Ui.Sheet(this)
                .setTitle("与老人手机配对")
                .setView(box)
                .setPositiveButton("配对", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        final String code = ed.getText().toString().trim();
                        if (code.length() != 6) {
                            Toast.makeText(MainActivity.this, "请输入 6 位配对码", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        new Thread(new Runnable() {
                            @Override public void run() {
                                final String err = Hub.pair(code);
                                runOnUiThread(new Runnable() {
                                    @Override public void run() {
                                        if (err == null) {
                                            final boolean isNew = Hub.lastPairIsNew;
                                            final String eid = Hub.lastPairElderId;
                                            Hub.get().restart();
                                            last = new ArrayList<>();
                                            refreshName();
                                            if (isNew) {
                                                // 新绑定的老人云端只回 elderId 和 token，不知道该怎么称呼，
                                                // 所以立刻问一句 —— 界面上到处是称呼，先问清楚比事后去设置里改体面。
                                                Toast.makeText(MainActivity.this, "配对成功，正在同步预警记录", Toast.LENGTH_SHORT).show();
                                                askName(eid, Conf.get().elderName());
                                            } else {
                                                Toast.makeText(MainActivity.this, "已与「" + Conf.get().elderName() + "」重新配对", Toast.LENGTH_SHORT).show();
                                            }
                                        } else {
                                            Toast.makeText(MainActivity.this, err, Toast.LENGTH_LONG).show();
                                        }
                                    }
                                });
                            }
                        }).start();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ==========================================================================
    //  老人切换（一个子女照看两位老人）
    // ==========================================================================

    /** 面板：看哪位老人。点一行切过去，长按可以改名或解除绑定 */
    private void showElders() {
        final List<Conf.Elder> all = Conf.get().elders();
        final String cur = Conf.get().elderId();

        LinearLayout box = vbox();
        LinearLayout people = list(this);
        box.addView(people);

        final AlertDialog[] holder = new AlertDialog[1];

        for (int i = 0; i < all.size(); i++) {
            final Conf.Elder e = all.get(i);
            final boolean on = e.id.equals(cur);

            LinearLayout row = listRow(people);
            TextView av = text(first(e.name), PAGE, on ? CARD : BRAND, true);
            av.setGravity(Gravity.CENTER);
            av.setBackground(round(on ? BRAND : ICON_BG, 20));
            LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(dp(40), dp(40));
            row.addView(av, alp);

            LinearLayout mid = vbox();
            mid.addView(lines(label(this, e.name, MAIN, INK, MEDIUM), 1));
            String sub = e.isDemo() ? "尚未与老人手机配对" : e.token.isEmpty() ? "未配对" : "已配对";
            TextView sv = text(sub, TIME, INK3, false);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, -2);
            slp.topMargin = dp(4);
            mid.addView(sv, slp);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, -2, 1f);
            mlp.leftMargin = dp(12);
            row.addView(mid, mlp);
            row.addView(tag(this, on ? "当前" : "切换", on ? BRAND : INK2));

            if (!on) {
                row.setOnClickListener(new View.OnClickListener() {
                    @Override public void onClick(View v) {
                        if (holder[0] != null) holder[0].dismiss();
                        switchElder(e.id);
                    }
                });
            }
            row.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    if (holder[0] != null) holder[0].dismiss();
                    manageElder(e.id, e.name, all.size() > 1);
                    return true;
                }
            });

        }

        TextView tip = text("点一下就换成看这位老人；长按可以改称呼或解除绑定。", TIME, INK3, false);
        tip.setLineSpacing(dp(4), 1f);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-1, -2);
        tlp.topMargin = dp(12);
        tlp.leftMargin = dp(8);
        box.addView(tip, tlp);

        holder[0] = new Ui.Sheet(this)
                .setTitle("看哪位老人")
                .setView(box)
                .setPositiveButton("添加另一位", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) { showPair(); }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 切过去：换凭证 → 断开重连 → 清空列表 → 重新拉这一位的预警 */
    private void switchElder(String id) {
        if (!Conf.get().switchTo(id)) return;
        last = new ArrayList<>();
        refreshName();
        Hub.get().restart();
        Toast.makeText(this, "已切换到 " + Conf.get().elderName(), Toast.LENGTH_SHORT).show();
    }

    /** 长按管理：改名 / 解除绑定 */
    private void manageElder(final String id, final String name, final boolean canRemove) {
        final List<String> items = new ArrayList<>();
        items.add("改称呼");
        if (canRemove) items.add("解除绑定");
        new Ui.Sheet(this)
                .setTitle(name)
                .setItems(items.toArray(new String[0]), new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int which) {
                        if (which == 0) askName(id, name);
                        else confirmRemove(id, name);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void askName(final String id, String old) {
        final EditText ed = new EditText(this);
        inputStyle(ed);
        ed.setText(old);
        ed.setSingleLine(true);
        ed.setInputType(InputType.TYPE_CLASS_TEXT);
        ed.setSelection(ed.getText().length());
        new Ui.Sheet(this)
                .setTitle("怎么称呼这位老人")
                .setView(ed)
                .setPositiveButton("保存", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        String v = ed.getText().toString().trim();
                        if (v.length() == 0) return;
                        Conf.get().name(id, v);
                        refreshName();
                        Toast.makeText(MainActivity.this, "以后就显示「" + v + "」", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmRemove(final String id, final String name) {
        new Ui.Sheet(this)
                .setTitle("解除与「" + name + "」的绑定？")
                .setMessage("解除后这位老人的预警就看不到了。想再看需要重新拿配对码。")
                .setPositiveButton("解除绑定", new android.content.DialogInterface.OnClickListener() {
                    @Override public void onClick(android.content.DialogInterface d, int w) {
                        boolean wasCurrent = id.equals(Conf.get().elderId());
                        if (!Conf.get().remove(id)) {
                            Toast.makeText(MainActivity.this, "至少要留一位老人", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if (wasCurrent) {
                            last = new ArrayList<>();
                            refreshName();
                            Hub.get().restart();
                        }
                        Toast.makeText(MainActivity.this, "已解除「" + name + "」", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static String first(String s) {
        return s == null || s.length() == 0 ? "老" : s.substring(0, s.offsetByCodePoints(0, 1));
    }

    /** 设置里那行配对状态：说清"正在看谁、一共绑了几位" */
    private String pairedText() {
        if (!Conf.get().paired()) return "尚未与老人手机配对";
        String s = "正在看：" + Conf.get().elderName();
        int n = Conf.get().elderCount();
        if (n > 1) s += "\n共绑定 " + n + " 位老人，点顶部称呼可切换";
        return s;
    }

    private void inputStyle(EditText ed) {
        ed.setTextSize(BODY);
        ed.setTextColor(INK);
        ed.setHintTextColor(INK3);
        ed.setBackground(shape(this, BG, R_SMALL, LINE));
        ed.setPadding(dp(12), dp(12), dp(12), dp(12));
    }

    private EditText field(LinearLayout box, String label, String value, int type) {
        TextView t = text(label, NOTE, INK3, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = dp(12);
        box.addView(t, lp);
        EditText e = new EditText(this);
        e.setText(value);
        inputStyle(e);
        e.setSingleLine(true);
        e.setInputType(type);
        box.addView(e);
        return e;
    }

    // ==========================================================================
    //  小工具
    // ==========================================================================

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) return;
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1001);
    }

    private LinearLayout vbox() { return column(this); }
    private LinearLayout hbox() { return row(this); }

    private TextView text(String s, int sp, int color, boolean bold) {
        return label(this, s, sp, color, bold ? BOLD : NORMAL);
    }

    private GradientDrawable round(int color, int radius) {
        return shape(this, color, radius, 0);
    }

    private int dp(int v) { return px(this, v); }

    /** 自动换行的一排小标签 */
    static class FlowRow extends ViewGroup {
        private final int gap;

        FlowRow(Context c, int gap) { super(c); this.gap = gap; }

        @Override
        protected void onMeasure(int ws, int hs) {
            int max = MeasureSpec.getSize(ws), x = 0, y = 0, lineH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View v = getChildAt(i);
                v.measure(MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED);
                if (x > 0 && x + v.getMeasuredWidth() > max) { x = 0; y += lineH + gap; lineH = 0; }
                x += v.getMeasuredWidth() + gap;
                lineH = Math.max(lineH, v.getMeasuredHeight());
            }
            setMeasuredDimension(max, y + lineH);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int max = r - l, x = 0, y = 0, lineH = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View v = getChildAt(i);
                int w = v.getMeasuredWidth(), h = v.getMeasuredHeight();
                if (x > 0 && x + w > max) { x = 0; y += lineH + gap; lineH = 0; }
                v.layout(x, y, x + w, y + h);
                x += w + gap;
                lineH = Math.max(lineH, h);
            }
        }
    }
}
