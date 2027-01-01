package com.ysp.tv;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

/** 各个界面共用的小件：提示、剪贴板、设置项、屏显数字牌。 */
final class Ui {

    private Ui() {}

    /** 全应用共用的设置文件。 */
    static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences("ysp_tv_prefs", Context.MODE_PRIVATE);
    }

    static void toast(Context ctx, String msg) {
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
    }

    static void toastLong(Context ctx, String msg) {
        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show();
    }

    static void copy(Context ctx, String text) {
        try {
            ((ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE))
                    .setPrimaryClip(ClipData.newPlainText("ysp", text));
        } catch (Throwable ignored) {
        }
    }

    /** 以 1080P 画布为准的缩放系数，屏显都按它算尺寸。 */
    static float scale(Context ctx) {
        return ctx.getResources().getDisplayMetrics().heightPixels / 1080f;
    }

    /** 盖在画面上的大字牌（台号、音量、亮度），默认隐藏。 */
    static TextView osd(Context ctx) {
        float k = scale(ctx);
        TextView t = new TextView(ctx);
        t.setTextColor(0xFFFFFFFF);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 72 * k);
        t.setTypeface(t.getTypeface(), Typeface.BOLD);
        t.setBackgroundColor(0xB3000000);
        t.setPadding((int) (24 * k), (int) (10 * k), (int) (24 * k), (int) (14 * k));
        t.setVisibility(View.GONE);
        return t;
    }
}
