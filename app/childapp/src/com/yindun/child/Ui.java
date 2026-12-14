package com.yindun.child;

import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.widget.ScrollView;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 与 guard.html 和另一端的原生组件保持一致。字号为 sp，尺寸为 dp。 */
final class Ui {
    private Ui() {}

    static final int BG = 0xFFF5F6F8, CARD = 0xFFFFFFFF, LINE = 0xFFE6E8EC, LINE2 = 0xFFEEF0F3;
    static final int INK = 0xFF111827, INK2 = 0xFF4B5563, INK3 = 0xFF8A919E;
    static final int BRAND = 0xFF14315C, ICON_BG = 0xFFEEF2F7;
    static final int OK = 0xFF11845B, OK_BG = 0xFFE8F5EF, WARN = 0xFFB45309, WARN_BG = 0xFFFDF3E3;
    static final int BAD = 0xFFC2261A, BAD_BG = 0xFFFCEBEA;
    static final int STATUS = 20, PAGE = 18, SECTION = 15, MAIN = 15, BODY = 14, NOTE = 13, TIME = 12, BUTTON = 15;
    static final int NORMAL = 400, MEDIUM = 600, BOLD = 700;
    static final int R_CARD = 16, R_BUTTON = 14, R_SMALL = 10, R_ICON = 10, R_TAG = 6;
    static final int EDGE = 16, PAD = 16, GAP = 22, ROW = 56, ICON = 36, STRIPE = 5;

    static int px(Context c, int dp) {
        return Math.round(dp * c.getResources().getDisplayMetrics().density);
    }

    static void light(Window w) {
        w.setStatusBarColor(BG);
        int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= 26) {
            w.setNavigationBarColor(BG);
            flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        w.getDecorView().setSystemUiVisibility(flags);
    }

    static void weight(TextView t, int weight) {
        t.setTypeface(Build.VERSION.SDK_INT >= 28 ? Typeface.create(Typeface.DEFAULT, weight, false)
                : weight == MEDIUM ? Typeface.create("sans-serif-medium", Typeface.NORMAL)
                : weight == BOLD ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
    }

    static TextView label(Context c, String value, int size, int color, int weight) {
        TextView t = new TextView(c);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color);
        weight(t, weight);
        return t;
    }

    static TextView lines(TextView t, int max) {
        t.setMaxLines(max);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    static GradientDrawable shape(Context c, int fill, int radius, int border) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(px(c, radius));
        if (border != 0) d.setStroke(px(c, 1), border);
        return d;
    }

    static LinearLayout column(Context c) {
        LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    static LinearLayout row(Context c) {
        LinearLayout box = new LinearLayout(c);
        box.setGravity(Gravity.CENTER_VERTICAL);
        return box;
    }

    static LinearLayout list(Context c) {
        LinearLayout box = column(c);
        box.setBackground(shape(c, CARD, R_CARD, LINE));
        box.setClipToOutline(true);
        return box;
    }

    static void divide(LinearLayout box) {
        Context c = box.getContext();
        View line = new View(c);
        line.setBackgroundColor(LINE2);
        box.addView(line, new LinearLayout.LayoutParams(-1, px(c, 1)));
    }

    static LinearLayout listRow(LinearLayout box) {
        Context c = box.getContext();
        if (box.getChildCount() > 0) divide(box);
        LinearLayout item = row(c);
        int x = px(c, PAD), y = px(c, 12);
        item.setPadding(x, y, x, y);
        item.setMinimumHeight(px(c, ROW));
        box.addView(item, new LinearLayout.LayoutParams(-1, -2));
        return item;
    }

    static LinearLayout statusCard(Context c, final int tone) {
        LinearLayout box = list(c);
        int p = px(c, PAD);
        box.setPadding(p, p, p, p);
        if (tone != 0) stripe(box, tone);
        return box;
    }

    static void stripe(View box, int tone) {
        Context c = box.getContext();
        final int width = px(c, STRIPE);
        final Paint paint = new Paint();
        paint.setColor(tone);
        GradientDrawable frame = new GradientDrawable() {
            @Override public void draw(Canvas canvas) {
                super.draw(canvas);
                canvas.drawRect(0, 0, width, getBounds().height(), paint);
            }
        };
        frame.setCornerRadius(px(c, R_CARD));
        frame.setColor(CARD);
        frame.setStroke(px(c, 1), LINE);
        box.setBackground(frame);
        box.setClipToOutline(true);
    }

    static ImageView icon(Context c, int resource, int color) {
        ImageView v = new ImageView(c);
        v.setImageResource(resource);
        v.setImageTintList(ColorStateList.valueOf(color));
        v.setScaleType(ImageView.ScaleType.CENTER);
        return v;
    }

    static ImageView iconBlock(Context c, int resource, int tone) {
        ImageView v = icon(c, resource, tone == BAD || tone == WARN ? tone : INK2);
        v.setBackground(shape(c, tone == BAD ? BAD_BG : tone == WARN ? WARN_BG : ICON_BG, R_ICON, 0));
        int side = px(c, ICON);
        v.setLayoutParams(new LinearLayout.LayoutParams(side, side));
        return v;
    }

    static ImageView addIcon(LinearLayout row, int resource, int tone) {
        ImageView v = iconBlock(row.getContext(), resource, tone);
        ((LinearLayout.LayoutParams) v.getLayoutParams()).setMarginEnd(px(row.getContext(), 12));
        row.addView(v);
        return v;
    }

    static LinearLayout iconRow(int resource, int tone, TextView caption) {
        LinearLayout row = row(caption.getContext());
        addIcon(row, resource, tone);
        row.addView(caption, new LinearLayout.LayoutParams(0, -2, 1f));
        return row;
    }

    static TextView tag(Context c, String value, int tone) {
        int bg = tone == BAD ? BAD_BG : tone == WARN ? WARN_BG : tone == OK ? OK_BG : ICON_BG;
        TextView t = lines(label(c, value, TIME, tone, MEDIUM), 1);
        t.setBackground(shape(c, bg, R_TAG, 0));
        t.setPadding(px(c, 8), px(c, 4), px(c, 8), px(c, 4));
        return t;
    }

    static TextView primary(Context c, String value, boolean risk) {
        return button(c, value, risk ? BAD : BRAND, CARD, 0);
    }

    static TextView smallButton(Context c, String value, boolean primary) {
        TextView t = lines(label(c, value, BUTTON, primary ? CARD : INK, MEDIUM), 1);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(px(c, 44));
        t.setBackground(shape(c, primary ? BRAND : LINE2, R_SMALL, 0));
        return t;
    }

    static TextView secondary(Context c, String value) {
        return button(c, value, CARD, INK, LINE);
    }

    static TextView button(Context c, String value, int bg, int ink, int border) {
        TextView t = lines(label(c, value, BUTTON, ink, MEDIUM), 1);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(px(c, 44));
        t.setBackground(shape(c, bg, R_BUTTON, border));
        return t;
    }

    /** 把内容和操作放在同一滚动区域，弹出键盘后仍能访问按钮。 */
    static final class Sheet {
        private final Context c;
        private final AlertDialog dialog;
        private final LinearLayout box, actions;

        Sheet(Context context) {
            c = context;
            dialog = new AlertDialog.Builder(c).create();
            box = column(c);
            int pad = px(c, PAD);
            box.setPadding(pad, pad, pad, pad);
            actions = row(c);
        }

        Sheet setTitle(String value) {
            TextView title = lines(label(c, value, PAGE, INK, BOLD), 1);
            title.setPadding(0, 0, 0, px(c, PAD));
            return setView(title);
        }

        Sheet setView(View view) {
            box.addView(view, new LinearLayout.LayoutParams(-1, -2));
            return this;
        }

        Sheet setMessage(String message) {
            return setView(label(c, message, BODY, INK2, NORMAL));
        }

        Sheet setItems(String[] items, DialogInterface.OnClickListener onClick) {
            LinearLayout menu = list(c);
            for (int i = 0; i < items.length; i++) {
                LinearLayout item = listRow(menu);
                item.addView(label(c, items[i], MAIN, INK, MEDIUM));
                bind(item, i, onClick);
            }
            return setView(menu);
        }

        private void bind(View button, int which, DialogInterface.OnClickListener onClick) {
            button.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    dialog.dismiss();
                    if (onClick != null) onClick.onClick(dialog, which);
                }
            });
        }

        Sheet setNeutralButton(String value, DialogInterface.OnClickListener click) {
            TextView t = secondary(c, value);
            t.setTextColor(BRAND);
            bind(t, DialogInterface.BUTTON_NEUTRAL, click);
            return setView(t);
        }

        Sheet setPositiveButton(String value, DialogInterface.OnClickListener click) {
            TextView t = primary(c, value, "解除绑定".equals(value));
            bind(t, DialogInterface.BUTTON_POSITIVE, click);
            actions.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
            return this;
        }

        Sheet setNegativeButton(String value, DialogInterface.OnClickListener click) {
            TextView t = secondary(c, value);
            bind(t, DialogInterface.BUTTON_NEGATIVE, click);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1f);
            if (actions.getChildCount() > 0) lp.setMarginEnd(px(c, 8));
            actions.addView(t, 0, lp);
            return this;
        }

        AlertDialog show() {
            actions.setPadding(0, px(c, PAD), 0, 0);
            setView(actions);
            ScrollView scroll = new ScrollView(c);
            scroll.addView(box);
            dialog.setView(scroll);
            dialog.show();
            Window window = dialog.getWindow();
            window.setBackgroundDrawable(shape(c, CARD, R_CARD, LINE));
            window.setElevation(0);
            window.setLayout(Math.min(px(c, 440), c.getResources().getDisplayMetrics().widthPixels - px(c, EDGE * 2)), -2);
            return dialog;
        }
    }
}
