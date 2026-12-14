package com.yindun.guard;

import static com.yindun.guard.GuardUi.*;

import android.app.Activity;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** 演练和上报共用的标题栏、滚动容器与卡片。 */
abstract class GuardPage extends Activity {
    protected ScrollView scroll;
    protected LinearLayout body;
    protected ImageView titleIcon;
    protected TextView titleSub;

    protected void buildShell(int icon, String title, String subtitle) {
        light(getWindow());
        int edge = dp(EDGE);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(edge, dp(12), edge, dp(12));
        top.setBackgroundColor(CARD);
        titleIcon = addIcon(top, icon, BRAND);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(lines(label(title, PAGE, INK, true), 1));
        titleSub = label(subtitle, NOTE, INK3, false);
        titleSub.setPadding(0, dp(4), 0, 0);
        titles.addView(titleSub);
        top.addView(titles, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView back = GuardUi.label(this, "返回", BUTTON, BRAND, MEDIUM);
        back.setGravity(Gravity.CENTER);
        back.setPadding(dp(12), 0, 0, 0);
        back.setMinHeight(dp(48));
        back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        top.addView(back);
        root.addView(top);

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(edge, dp(16), edge, dp(28));
        scroll.addView(body, new ScrollView.LayoutParams(-1, -2));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(root);
    }

    protected int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    protected LinearLayout card() {
        LinearLayout c = statusCard(this, 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(12);
        c.setLayoutParams(lp);
        return c;
    }

    protected TextView label(String text, int sp, int color, boolean bold) {
        return GuardUi.label(this, text, sp, color, bold ? BOLD : NORMAL);
    }

    protected TextView sectionTitle(String s) {
        TextView t = lines(label(s, SECTION, INK, true), 1);
        t.setPadding(0, body.getChildCount() == 0 ? 0 : dp(GAP), 0, dp(8));
        return t;
    }

    protected GradientDrawable roundRect(int fill, int stroke, int strokeDp) {
        return shape(this, fill, R_CARD, strokeDp > 0 ? stroke : 0);
    }
}
