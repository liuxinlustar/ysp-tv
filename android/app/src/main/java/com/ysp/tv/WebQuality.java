package com.ysp.tv;

import android.content.Context;
import android.content.SharedPreferences;

/** 央视频网页频道的清晰度偏好。取值就是网页播放器自己的档位代号。 */
final class WebQuality {

    private static final String KEY = "web_defn";
    private static final String[] VALUES = {"auto", "fhd", "shd", "hd"};
    private static final String[] LABELS = {"自动（优先 1080P，卡顿时降档）", "1080P", "720P", "540P"};

    private WebQuality() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences("ysp_tv_prefs", Context.MODE_PRIVATE);
    }

    private static int index(Context ctx) {
        String v = sp(ctx).getString(KEY, VALUES[0]);
        for (int i = 0; i < VALUES.length; i++) if (VALUES[i].equals(v)) return i;
        return 0;
    }

    /**
     * 从哪一档起播。32 位老电视实测 1080P 直接起播平均 4 秒出画面（720P 约 3 秒），起播后不卡，
     * 所以直接用最高档；扛不住的台由网页脚本记着，下次从低一档起。
     */
    static String first() { return "fhd"; }

    static String get(Context ctx) { return VALUES[index(ctx)]; }

    static String label(Context ctx) { return LABELS[index(ctx)]; }

    static void next(Context ctx) {
        sp(ctx).edit().putString(KEY, VALUES[(index(ctx) + 1) % VALUES.length]).apply();
    }
}
