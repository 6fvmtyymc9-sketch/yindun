package com.yindun.guard;

import static com.yindun.guard.GuardUi.*;

import android.content.Context;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;

/** 红屏和来电提醒共用线性标志。 */
final class AlarmView {
    private AlarmView() {}

    static void addBackground(Context ctx, View outer) {
        outer.setBackgroundColor(BAD);
    }

    static View mark(Context ctx) {
        return icon(ctx, R.drawable.ic_shield, BRAND);
    }

    static View warning(Context ctx) {
        ImageView icon = icon(ctx, R.drawable.ic_warning, CARD);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        return icon;
    }

    static void action(Button button, boolean main) {
        button.setAllCaps(false);
        button.setTextSize(BUTTON);
        weight(button, MEDIUM);
        button.setTextColor(main ? BAD : CARD);
        button.setBackground(shape(button.getContext(), main ? CARD : BAD, R_BUTTON, CARD));
        button.setPadding(0, 0, 0, 0);
        button.setStateListAnimator(null);
        lines(button, 1);
    }
}
