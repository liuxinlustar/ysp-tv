package com.ysp.tv;

import android.app.Activity;
import android.content.Context;
import android.media.AudioManager;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * 盖在画面上的透明手势层（手机 / 平板）：单击开列表、双击收藏、上下快划换台、
 * 按住慢拖调亮度（左半边）/ 音量（右半边）。网页自身不需要触摸，全部收下。
 */
final class TouchLayer extends View {

    interface Host {
        void onTap();
        void onDoubleTap();
        /** 换台：+1 下一个台，-1 上一个台。 */
        void onSwipe(int delta);
        /** 频道列表开着时不换台、不调节。 */
        boolean blocked();
    }

    /** 亮度 / 音量的屏显，由外面放到画面中央。 */
    final TextView osd;
    private final Runnable hideOsd;
    private final Activity act;
    private final Host host;
    private final GestureDetector gestures;
    private float startY, startVal;
    private boolean adjusting, leftSide;

    TouchLayer(Activity act, Host host) {
        super(act);
        this.act = act;
        this.host = host;
        osd = Ui.osd(act);
        hideOsd = () -> osd.setVisibility(GONE);
        gestures = new GestureDetector(act, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                host.onTap();
                return true;
            }

            @Override public boolean onDoubleTap(MotionEvent e) {
                host.onDoubleTap();
                return true;
            }

            @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (e1 == null || host.blocked()) return false;   // 新系统上 e1 可能为空
                float dx = e2.getX() - e1.getX();
                float dy = e2.getY() - e1.getY();
                if (Math.abs(dy) <= getHeight() * 0.12f || Math.abs(dy) <= Math.abs(dx) * 1.3f) return false;
                host.onSwipe(dy < 0 ? +1 : -1);
                return true;
            }
        });
    }

    private AudioManager audio() {
        return (AudioManager) act.getSystemService(Context.AUDIO_SERVICE);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                startY = ev.getY();
                adjusting = false;
                leftSide = ev.getX() < getWidth() / 2f;
                if (leftSide) {
                    float b = act.getWindow().getAttributes().screenBrightness;
                    startVal = b < 0 ? 0.5f : b;
                } else {
                    startVal = audio().getStreamVolume(AudioManager.STREAM_MUSIC);
                }
                break;
            case MotionEvent.ACTION_MOVE: {
                float dy = startY - ev.getY();
                // 快速一划是换台，按住慢慢拖才是调亮度 / 音量；不按时长区分的话
                // 拖动总是先触发，换台手势永远轮不到
                if (!adjusting && Math.abs(dy) > getHeight() * 0.06f && !host.blocked()
                        && ev.getEventTime() - ev.getDownTime() > 300) {
                    adjusting = true;
                    startY = ev.getY();
                    dy = 0;
                    MotionEvent cancel = MotionEvent.obtain(ev);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    gestures.onTouchEvent(cancel);
                    cancel.recycle();
                }
                if (adjusting) {
                    adjust(dy / (getHeight() * 0.7f));
                    return true;
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (adjusting) {
                    adjusting = false;
                    return true;
                }
                break;
        }
        gestures.onTouchEvent(ev);
        return true;
    }

    private void adjust(float frac) {
        if (leftSide) {
            WindowManager.LayoutParams lp = act.getWindow().getAttributes();
            lp.screenBrightness = Math.max(0.02f, Math.min(1f, startVal + frac));
            act.getWindow().setAttributes(lp);
            show("亮度 " + Math.round(lp.screenBrightness * 100) + "%");
        } else {
            AudioManager am = audio();
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int vol = Math.max(0, Math.min(max, Math.round(startVal + frac * max)));
            am.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0);
            show("音量 " + Math.round(vol * 100f / max) + "%");
        }
    }

    private void show(String text) {
        osd.setText(text);
        osd.setVisibility(VISIBLE);
        osd.removeCallbacks(hideOsd);
        osd.postDelayed(hideOsd, 1200);
    }
}
