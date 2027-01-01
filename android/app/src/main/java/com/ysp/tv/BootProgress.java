package com.ysp.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/** 在设置里手动开启内置服务时的进度框；开机自动启动的不弹。 */
final class BootProgress {

    private final Activity act;
    private boolean wanted;
    private AlertDialog dialog;
    private ProgressBar bar;
    private TextView text;

    BootProgress(Activity act) { this.act = act; }

    /** 从现在起到完成或失败，进度都要显示。 */
    void begin(String stage) {
        wanted = true;
        update(5, stage);
    }

    void update(int pct, String stage) {
        if (!wanted) return;
        if (dialog == null) {
            LinearLayout box = new LinearLayout(act);
            box.setOrientation(LinearLayout.VERTICAL);
            int pad = (int) (24 * act.getResources().getDisplayMetrics().density);
            box.setPadding(pad, pad, pad, pad);
            text = new TextView(act);
            bar = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
            bar.setMax(100);
            box.addView(text);
            box.addView(bar);
            dialog = new AlertDialog.Builder(act)
                    .setTitle("内置源服务启动中")
                    .setView(box)
                    .setNegativeButton("后台继续", null)
                    .show();
        }
        bar.setProgress(pct);
        text.setText(stage + "  " + pct + "%");
        if (pct >= 100) {
            wanted = false;
            bar.postDelayed(this::hide, 800);
        }
    }

    void hide() {
        wanted = false;
        if (dialog == null) return;
        try { dialog.dismiss(); } catch (Throwable ignored) {}
        dialog = null;
    }
}
