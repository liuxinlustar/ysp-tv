package com.ysp.tv;

import android.content.Context;
import android.view.View;
import android.widget.TextView;

/** 遥控器数字键选台：攒数字、显示在右上角，停顿一下就提交。 */
final class DigitInput {

    interface Host {
        /** 又输入了一位，目前凑成 no。 */
        void onTyping(int no);

        void onCommit(int no);
    }

    /** 停止输入多久后自动跳台。 */
    private static final long COMMIT_MS = 1200L;

    final TextView view;
    private final Host host;
    private final Runnable commit = this::commit;
    private int no = -1;

    DigitInput(Context ctx, Host host) {
        this.host = host;
        view = Ui.osd(ctx);
    }

    boolean active() { return no >= 0; }

    void push(int digit) {
        view.removeCallbacks(commit);
        no = no < 0 ? digit : no * 10 + digit;
        if (no > 9999) {   // 直播源有上千个台
            cancel();
            return;
        }
        host.onTyping(no);
        view.setText(String.valueOf(no));
        view.setVisibility(View.VISIBLE);
        view.postDelayed(commit, COMMIT_MS);
    }

    void cancel() {
        view.removeCallbacks(commit);
        no = -1;
        view.setVisibility(View.GONE);
    }

    void commit() {
        int n = no;
        cancel();
        if (n > 0) host.onCommit(n);
    }
}
