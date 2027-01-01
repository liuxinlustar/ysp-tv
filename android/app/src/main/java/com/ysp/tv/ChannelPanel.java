package com.ysp.tv;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 从屏幕左侧滑出的频道列表（v1.1：分组页签 + 收藏星标 + 触屏点选）。
 *
 * <p>完全用原生 View 实现（而不是注入到网页里），好处是：
 * 换台时网页即使整页重载，列表和遮罩也照常显示，不会被网页的 JS 冲掉。
 *
 * <p>交互两套并存：
 * <ul>
 *   <li>遥控器：▲▼ 在当前页签内选台，◀▶ 切页签，OK 确认，◀/返回 关闭；</li>
 *   <li>触屏：点页签切换分组，点频道行直接换台，点右侧暗区关闭。</li>
 * </ul>
 */
public final class ChannelPanel extends FrameLayout {

    public interface Callback {
        /** 用户确认了某个频道（页签内可见索引对应的全局频道下标）。 */
        void onConfirm(int index);

        /** 用户点了「直播源设置」。 */
        void onOpenSettings();
    }

    public interface ProgramProvider {
        /** 返回该频道「正在播」的节目名，没有就返回空串。 */
        String programOf(int index);

        /** 返回该频道「接下来」的节目名，没有就返回空串。 */
        String nextProgramOf(int index);
    }

    /** 级联分组：一级 收藏 / 央视频网页直播 / 内置源；二级随一级变化。 */
    public static final int MODE_FAV = 0;
    public static final int MODE_YSP = 1;
    public static final int MODE_EXT = 2;
    public static final int MODE_ALL = 3;
    private static final int MODE_COUNT = 4;
    private static final String[] MODE_LABELS = {"收藏", "央视频网页直播", "内置源", "全部"};
    private int subMode = 0;
    private final java.util.List<String> subLabels = new ArrayList<>();
    private LinearLayout subTabsBox;

    private final List<Channel> channels;
    /** 当前页签下可见频道的全局下标。 */
    private final List<Integer> visible = new ArrayList<>();
    private final TextView[] tabViews = new TextView[MODE_COUNT];
    private final View scrim;
    private final LinearLayout panel;
    /** 上千个频道必须复用行视图：逐行建 View 会在主线程卡好几秒，每按一次键还要全刷一遍。 */
    private final ListView list;
    private final RowAdapter adapter = new RowAdapter();
    private final int panelW;

    private Callback callback;
    private ProgramProvider provider;
    private int selected;      // 全局频道下标
    private int mode = MODE_YSP;
    private boolean opened;
    private TextView settingsView;
    private boolean settingsSelected;
    private Set<String> favPids;
    private String query = "";   // 搜索关键词（空 = 不筛选）

    private final float k;

    private static final class Row {
        int index;           // 当前绑定的全局频道下标
        View holder;
        View root;
        TextView no;
        TextView star;
        TextView name;
        TextView sub;
        TextView program;
        TextView next;
    }

    public ChannelPanel(Context ctx, List<Channel> channels) {
        super(ctx);
        this.channels = channels;
        this.k = ctx.getResources().getDisplayMetrics().heightPixels / 1080f;

        setVisibility(GONE);
        setBackgroundColor(Color.TRANSPARENT);

        // ---- 背景压暗（触屏点这里 = 关闭列表）----
        scrim = new View(ctx);
        scrim.setBackgroundColor(0xB4000000);
        scrim.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                close();
            }
        });
        addView(scrim, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // ---- 左侧面板 ----
        panelW = (int) (ctx.getResources().getDisplayMetrics().widthPixels * 0.40f);
        panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xFF10131A);
        LayoutParams plp = new LayoutParams(panelW, LayoutParams.MATCH_PARENT);
        plp.gravity = Gravity.START;
        addView(panel, plp);

        // 标题
        TextView title = new TextView(ctx);
        title.setText(R.string.panel_title);
        title.setTextColor(0xFFFFFFFF);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 42 * k);
        title.setPadding((int) (28 * k), (int) (26 * k), (int) (28 * k), (int) (12 * k));
        panel.addView(title, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // ---- 搜索框（按台名/节目名筛选）----
        final android.widget.EditText search = new android.widget.EditText(ctx);
        search.setHint("搜索台名 / 节目…");
        search.setSingleLine(true);
        search.setTextSize(TypedValue.COMPLEX_UNIT_PX, 28 * k);
        search.setTextColor(0xFFE8EDF5);
        search.setHintTextColor(0xFF5A6476);
        search.setPadding((int) (18 * k), (int) (6 * k), (int) (18 * k), (int) (6 * k));
        search.setBackgroundColor(0xFF1B202B);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.setMargins((int) (20 * k), (int) (4 * k), (int) (20 * k), (int) (8 * k));
        search.setLayoutParams(slp);
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                query = s.toString().trim();
                rebuildVisible();
                if (!visible.isEmpty()) selected = visible.get(0);
                applySelection();
                scrollToSelected();
            }
            @Override public void afterTextChanged(android.text.Editable e) {}
        });
        panel.addView(search);

        // ---- 一级分组行 ----
        LinearLayout tabs = new LinearLayout(ctx);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setPadding((int) (20 * k), 0, (int) (20 * k), (int) (8 * k));
        panel.addView(tabs, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        for (int i = 0; i < MODE_COUNT; i++) {
            final int m = i;
            TextView t = new TextView(ctx);
            t.setText(MODE_LABELS[i]);
            t.setGravity(Gravity.CENTER);
            t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 28 * k);
            t.setPadding((int) (22 * k), (int) (10 * k), (int) (22 * k), (int) (10 * k));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-2, -2);
            tlp.rightMargin = (int) (12 * k);
            t.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) { setMode(m, true); }
            });
            tabs.addView(t, tlp);
            tabViews[i] = t;
        }
        // ---- 二级分组行（横向滚动）----
        android.widget.HorizontalScrollView hsv = new android.widget.HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(false);
        subTabsBox = new LinearLayout(ctx);
        subTabsBox.setOrientation(LinearLayout.HORIZONTAL);
        subTabsBox.setPadding((int) (20 * k), 0, (int) (20 * k), (int) (12 * k));
        hsv.addView(subTabsBox);
        panel.addView(hsv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        rebuildSubTabs();

        // 分隔线
        View line = new View(ctx);
        line.setBackgroundColor(0xFF262B36);
        panel.addView(line, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, (int) (1 * k))));

        // 频道行
        list = new ListView(ctx);
        list.setVerticalScrollBarEnabled(false);
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        list.setCacheColorHint(Color.TRANSPARENT);
        // 遥控器按键由 MainActivity 统一分发，列表自己不参与焦点
        list.setFocusable(false);
        int padV = (int) (10 * k);
        list.setPadding(0, padV, 0, padV);
        list.setClipToPadding(false);
        list.setAdapter(adapter);
        panel.addView(list, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        rebuildVisible();

        // 底部：直播源设置入口（触屏点按 / 遥控器 OK）
        TextView settings = new TextView(ctx);
        settingsView = settings;
        settings.setText("⚙ 直播源设置（iptv 服务器地址）");
        settings.setTextColor(0xFF9DB2D6);
        settings.setTextSize(TypedValue.COMPLEX_UNIT_PX, 26 * k);
        settings.setPadding((int) (28 * k), (int) (12 * k), (int) (28 * k), (int) (20 * k));
        settings.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                if (callback != null) callback.onOpenSettings();
            }
        });
        panel.addView(settings, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    /** 频道清单变化后刷新（清单由 MainActivity 原地更新）；选中项按频道而不是按下标保持。 */
    public void reloadChannels(String selectedPid) {
        for (int i = 0; i < channels.size(); i++) {
            if (channels.get(i).pid.equals(selectedPid)) { selected = i; break; }
        }
        if (selected >= channels.size()) selected = Math.max(0, channels.size() - 1);
        String sub = subMode < subLabels.size() ? subLabels.get(subMode) : null;
        rebuildSubTabs();
        // 分批加载时分组会陆续插入，当前分组的位置可能变了
        int at = sub == null ? -1 : subLabels.indexOf(sub);
        if (at >= 0 && at != subMode) {
            subMode = at;
            rebuildSubTabs();
        }
        rebuildVisible();
        if (!visible.isEmpty() && !visible.contains(selected)) selected = nearestVisible(selected);
        if (opened) scrollToSelected();
    }

    /** 当前选中的频道 id，没有则为空串。 */
    public String selectedPid() {
        return selected >= 0 && selected < channels.size() ? channels.get(selected).pid : "";
    }

    private final class RowAdapter extends BaseAdapter {
        @Override public int getCount() { return visible.size(); }
        @Override public Object getItem(int pos) { return visible.get(pos); }
        @Override public long getItemId(int pos) { return pos; }

        @Override public View getView(int pos, View convert, ViewGroup parent) {
            Row row = convert == null ? buildRow(getContext()) : (Row) convert.getTag();
            bindRow(row, visible.get(pos));
            return row.holder;
        }
    }

    private void bindRow(Row r, int index) {
        Channel ch = channels.get(index);
        r.index = index;
        boolean fav = favPids != null && favPids.contains(ch.pid);
        String prog = provider == null ? "" : provider.programOf(index);
        String next = provider == null ? "" : provider.nextProgramOf(index);
        r.no.setText(String.valueOf(ch.no));
        r.no.setTextScaleX(ch.no > 999 ? 0.75f : 1f);      // 四位数压窄一点，不折行
        r.name.setText(ch.shortName());
        r.sub.setText(ch.subName());
        r.sub.setVisibility(ch.subName().isEmpty() ? GONE : VISIBLE);
        r.program.setText(prog == null ? "" : prog);
        r.next.setText(next == null || next.isEmpty() ? "" : "接下来 " + next);

        boolean on = index == selected && !settingsSelected;
        r.root.setBackground(on ? highlight() : null);
        r.star.setText(fav ? "★" : "☆");
        r.star.setTextColor(fav ? 0xFFFFC53D : 0xFF4A5468);
        r.no.setTextColor(on ? 0xFFFFFFFF : 0xFFAEB8C8);
        r.name.setTextColor(on ? 0xFFFFFFFF : 0xFFE8EDF5);
        r.sub.setTextColor(on ? 0xFFD3DBE8 : 0xFF7E8899);
        r.program.setTextColor(on ? 0xFFD3DBE8 : 0xFF8A94A6);
        r.next.setTextColor(on ? 0xFF8A94A6 : 0xFF5A6476);
    }

    private Row buildRow(Context ctx) {
        final Row r = new Row();

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        int p = (int) (16 * k);
        root.setPadding((int) (18 * k), p, (int) (18 * k), p);
        // ListView 的行不支持 margin，外面套一层用 padding 留白
        FrameLayout holder = new FrameLayout(ctx);
        holder.setPadding((int) (12 * k), (int) (3 * k), (int) (12 * k), (int) (3 * k));
        holder.addView(root, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        // 触屏：点频道行直接换台；同时给遥控器一个可点中的视觉反馈
        root.setOnClickListener(new OnClickListener() {
            @Override public void onClick(View v) {
                if (!opened) return;
                close();
                if (callback != null) callback.onConfirm(r.index);
            }
        });

        // 台号
        TextView no = new TextView(ctx);
        no.setGravity(Gravity.CENTER);
        no.setTextColor(0xFFAEB8C8);
        no.setTextSize(TypedValue.COMPLEX_UNIT_PX, 34 * k);
        no.setTypeface(no.getTypeface(), android.graphics.Typeface.BOLD);
        root.addView(no, new LinearLayout.LayoutParams((int) (76 * k), -2));

        // 收藏星标
        TextView star = new TextView(ctx);
        star.setGravity(Gravity.CENTER);
        star.setTextSize(TypedValue.COMPLEX_UNIT_PX, 28 * k);
        star.setPadding(0, 0, (int) (4 * k), 0);
        root.addView(star, new LinearLayout.LayoutParams((int) (34 * k), -2));

        // 台名 + 副名
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding((int) (8 * k), 0, 0, 0);

        TextView name = new TextView(ctx);
        name.setTextColor(0xFFE8EDF5);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX, 36 * k);
        name.setSingleLine(true);
        col.addView(name);

        TextView sub = new TextView(ctx);
        sub.setTextColor(0xFF7E8899);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * k);
        sub.setSingleLine(true);
        col.addView(sub);

        root.addView(col, new LinearLayout.LayoutParams(0, -2, 1f));

        // 正在播 + 接下来（右对齐，两行）
        LinearLayout progCol = new LinearLayout(ctx);
        progCol.setOrientation(LinearLayout.VERTICAL);
        progCol.setGravity(Gravity.END);

        TextView program = new TextView(ctx);
        program.setTextColor(0xFF8A94A6);
        program.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * k);
        program.setGravity(Gravity.END);
        program.setSingleLine(true);
        program.setMaxWidth((int) (panelW * 0.34f));
        program.setEllipsize(android.text.TextUtils.TruncateAt.END);
        progCol.addView(program, new LinearLayout.LayoutParams(-2, -2));

        TextView next = new TextView(ctx);
        next.setTextColor(0xFF5A6476);
        next.setTextSize(TypedValue.COMPLEX_UNIT_PX, 20 * k);
        next.setGravity(Gravity.END);
        next.setSingleLine(true);
        next.setMaxWidth((int) (panelW * 0.34f));
        next.setEllipsize(android.text.TextUtils.TruncateAt.END);
        progCol.addView(next, new LinearLayout.LayoutParams(-2, -2));

        root.addView(progCol, new LinearLayout.LayoutParams(-2, -2));

        r.holder = holder;
        holder.setTag(r);
        r.root = root;
        r.no = no;
        r.star = star;
        r.name = name;
        r.sub = sub;
        r.program = program;
        r.next = next;
        return r;
    }

    // ===================== 对外接口 =====================

    public void setCallback(Callback c) {
        this.callback = c;
    }

    public void setProgramProvider(ProgramProvider p) {
        this.provider = p;
    }

    public boolean isOpen() {
        return opened;
    }

    /** 收藏集合变化后调用，刷新星标和「收藏」页签内容。 */
    public void setFavorites(Set<String> pids) {
        favPids = pids;
        if (mode == MODE_FAV) rebuildVisible();
        else adapter.notifyDataSetChanged();
    }

    /** 节目单或「正在播」有更新：只重绘屏幕上可见的行。 */
    public void refreshPrograms() {
        if (opened) adapter.notifyDataSetChanged();
    }

    public void open(int focusIndex) {
        if (opened) return;
        opened = true;
        settingsSelected = false;

        // 默认页签：有收藏先展示收藏，否则展示全部
        if (favPids != null && !favPids.isEmpty() && mode == MODE_YSP && firstOpen) {
            setMode(MODE_FAV, false);
        } else {
            rebuildVisible();
        }
        firstOpen = false;

        selected = Math.max(0, Math.min(channels.size() - 1, focusIndex));
        // 分组跟着正在看的台走：上次停在「卫视」、现在看的是央视，还停在原分组就找不到当前台
        if (mode != MODE_FAV && query.isEmpty() && !visible.contains(selected)) showGroupOf(selected);
        if (!visible.isEmpty() && !visible.contains(selected)) {
            selected = nearestVisible(selected);
        }
        applyModeTabs();
        applySelection();

        setVisibility(VISIBLE);
        panel.setTranslationX(-panelW);
        scrim.setAlpha(0f);
        panel.animate().translationX(0f).setDuration(200).start();
        scrim.animate().alpha(1f).setDuration(200).start();
        scrollToSelected();
    }

    /** 光标跳到某个频道（数字选台用），不在当前分组就切过去。 */
    public void locate(int index) {
        if (!opened || index < 0 || index >= channels.size()) return;
        if (!visible.contains(index)) {
            if (!query.isEmpty()) return;      // 正在搜索，不动筛选结果
            showGroupOf(index);
            applyModeTabs();
        }
        if (!visible.contains(index)) return;
        settingsSelected = false;
        selected = index;
        applySelection();
        scrollToSelected();
    }

    /** 切到某个频道所在的分组。 */
    private void showGroupOf(int index) {
        if (index < 0 || index >= channels.size()) return;
        Channel c = channels.get(index);
        mode = c.isExternal() ? MODE_EXT : MODE_YSP;
        subMode = 0;
        rebuildSubTabs();
        subMode = c.isExternal() ? Math.max(0, subLabels.indexOf(c.group)) : (c.isCctv() ? 0 : 1);
        showSub(subMode);
    }

    private void showSub(int sub) {
        subMode = sub;
        rebuildSubTabs();
        rebuildVisible();
    }

    /** 央视、卫视的台号是连着的（17 → 18），上下键可以直接跨过去。 */
    private boolean linkedSubs() {
        return mode == MODE_YSP && query.isEmpty() && subLabels.size() > 1;
    }

    private boolean firstOpen = true;

    public void close() {
        if (!opened) return;
        opened = false;
        panel.animate().translationX(-panelW).setDuration(170)
                .withEndAction(new Runnable() {
                    @Override public void run() {
                        if (!opened) setVisibility(GONE);
                    }
                }).start();
        scrim.animate().alpha(0f).setDuration(170).start();
    }

    /** 切换分组页签。byUser = 是否来自用户操作（需要跳到该分组第一个台）。 */
    public void setMode(int m, boolean byUser) {
        settingsSelected = false;
        mode = m;
        subMode = 0;
        rebuildSubTabs();
        rebuildVisible();
        applyModeTabs();
        if (!visible.isEmpty()) {
            selected = byUser ? visible.get(0) : nearestVisible(selected);
        }
        applySelection();
        scrollToSelected();
    }

    /** 当前页签上下移动选中项（跳过不可见行）。 */
    public void move(int delta) {
        if (!opened) return;
        // 底部「直播源设置」也是遥控器可达项：列表末尾再按▼（或开头按▲）
        // 落到设置入口，再按▼回列表开头、按▲回列表末尾。
        // 以前 move 只在频道间循环，设置入口遥控器永远选不到，
        // 用户只能按遥控器「设置」键，而该键未被应用消费、被盒子系统接管打开系统设置。
        if (visible.isEmpty()) {
            settingsSelected = true;
            applySelection();
            return;
        }
        if (settingsSelected) {
            settingsSelected = false;
            if (linkedSubs()) showSub(delta > 0 ? 0 : subLabels.size() - 1);
            selected = delta > 0 ? visible.get(0) : visible.get(visible.size() - 1);
            applySelection();
            scrollToSelected();
            return;
        }
        int pos = visible.indexOf(selected);
        if (pos < 0) pos = 0;
        int next = pos + delta;
        if (next < 0 || next >= visible.size()) {
            int sub = subMode + delta;
            if (linkedSubs() && sub >= 0 && sub < subLabels.size()) {
                showSub(sub);
                if (!visible.isEmpty()) {
                    selected = delta > 0 ? visible.get(0) : visible.get(visible.size() - 1);
                    applySelection();
                    scrollToSelected();
                    return;
                }
            }
            settingsSelected = true;
            applySelection();
            return;
        }
        selected = visible.get(next);
        applySelection();
        scrollToSelected();
    }

    /** 页签内 ◀▶ 切换。返回是否切换了。 */
    public boolean cycleMode(int dir) {
        // ◀▶ 先在二级分组内移动；到头后再切一级分组，
        // 否则遥控器在「央视频/内置源」下永远切不到「收藏/全部」。
        int nextSub = subMode + dir;
        if (subLabels.size() > 1 && nextSub >= 0 && nextSub < subLabels.size()) {
            subMode = nextSub;
            rebuildSubTabs(); rebuildVisible();
            if (!visible.isEmpty()) selected = visible.get(0);
            applySelection(); scrollToSelected();
        } else {
            int nextMode = ((mode + dir) % MODE_COUNT + MODE_COUNT) % MODE_COUNT;
            setMode(nextMode, true);
            // 向左切入带二级分组的一级时，落到最后一个二级分组，符合左右连续移动直觉
            if (dir < 0 && subLabels.size() > 1) {
                subMode = subLabels.size() - 1;
                rebuildSubTabs(); rebuildVisible();
                if (!visible.isEmpty()) selected = visible.get(0);
                applySelection(); scrollToSelected();
            }
        }
        return true;
    }

    private void rebuildSubTabs() {
        subLabels.clear();
        if (mode == MODE_YSP) { subLabels.add("央视"); subLabels.add("卫视"); }
        else if (mode == MODE_EXT) {
            for (Channel c : channels) {
                if (c.isExternal() && !c.group.isEmpty() && !subLabels.contains(c.group))
                    subLabels.add(c.group);
            }
        }
        if (subMode >= subLabels.size()) subMode = 0;
        if (subTabsBox == null) return;
        subTabsBox.removeAllViews();
        Context ctx = getContext();
        for (int i = 0; i < subLabels.size(); i++) {
            final int m = i;
            TextView t = new TextView(ctx);
            t.setText(subLabels.get(i));
            t.setGravity(Gravity.CENTER);
            t.setTextSize(TypedValue.COMPLEX_UNIT_PX, 24 * k);
            t.setPadding((int) (18 * k), (int) (8 * k), (int) (18 * k), (int) (8 * k));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(-2, -2);
            tlp.rightMargin = (int) (10 * k);
            boolean on = (i == subMode);
            t.setTextColor(on ? 0xFFFFFFFF : 0xFF8A94A6);
            GradientDrawable g = new GradientDrawable();
            g.setColor(on ? 0xFF2E7D5B : 0x22FFFFFF);
            g.setCornerRadius(999);
            t.setBackground(g);
            t.setOnClickListener(new OnClickListener() {
                @Override public void onClick(View v) {
                    subMode = m; rebuildSubTabs(); rebuildVisible();
                    if (!visible.isEmpty()) selected = visible.get(0);
                    applySelection(); scrollToSelected();
                }
            });
            subTabsBox.addView(t, tlp);
        }
        subTabsBox.setVisibility(subLabels.isEmpty() ? GONE : VISIBLE);
    }

    private int nearestVisible(int idx) {
        int best = idx;
        int bestDist = Integer.MAX_VALUE;
        for (int v : visible) {
            int d = Math.abs(v - idx);
            if (d < bestDist) {
                bestDist = d;
                best = v;
            }
        }
        return best;
    }

    private void rebuildVisible() {
        visible.clear();
        for (int i = 0; i < channels.size(); i++) {
            Channel c = channels.get(i);
            boolean show;
            switch (mode) {
                case MODE_FAV:
                    show = favPids != null && favPids.contains(c.pid);
                    break;
                case MODE_YSP:
                    show = !c.isExternal() && (subMode == 0 ? c.isCctv() : !c.isCctv());
                    break;
                case MODE_EXT:
                    show = c.isExternal() && (subLabels.isEmpty()
                            || c.group.equals(subLabels.get(Math.min(subMode, subLabels.size()-1))));
                    break;
                default:
                    show = true;
            }
            // 搜索过滤：台名/节目名包含关键词
            if (show && !query.isEmpty()) {
                String prog = provider == null ? "" : provider.programOf(i);
                show = c.name.toLowerCase(java.util.Locale.ROOT).contains(query.toLowerCase())
                        || (prog != null && prog.toLowerCase().contains(query.toLowerCase()));
            }
            if (show) visible.add(i);
        }
        adapter.notifyDataSetChanged();
    }

    private void applyModeTabs() {
        for (int i = 0; i < MODE_COUNT; i++) {
            boolean on = (i == mode);
            TextView t = tabViews[i];
            t.setTextColor(on ? 0xFFFFFFFF : 0xFF8A94A6);
            GradientDrawable g = new GradientDrawable();
            g.setColor(on ? 0xFF1A6FE8 : 0x22FFFFFF);
            g.setCornerRadius(999);
            t.setBackground(g);
        }
    }

    /** 把选中行滚到列表中部。 */
    private void scrollToSelected() {
        final int pos = visible.indexOf(selected);
        if (pos < 0) return;
        list.post(new Runnable() {
            @Override public void run() {
                list.setSelectionFromTop(pos, Math.max(0, list.getHeight() / 2 - (int) (50 * k)));
            }
        });
    }

    private void applySelection() {
        if (settingsView != null) {
            settingsView.setBackground(settingsSelected ? highlight() : null);
            settingsView.setTextColor(settingsSelected ? 0xFFFFFFFF : 0xFF9DB2D6);
        }
        adapter.notifyDataSetChanged();
    }

    private GradientDrawable highlight() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF1A6FE8);
        g.setCornerRadius(10 * k);
        return g;
    }

    /** 确认当前选中项。 */
    public void confirm() {
        if (!opened) return;
        if (settingsSelected) {
            settingsSelected = false;
            close();
            if (callback != null) callback.onOpenSettings();
            return;
        }
        final int idx = selected;
        if (!visible.contains(idx)) return; // 空分组 / 搜索无结果
        close();
        if (callback != null) callback.onConfirm(idx);
    }
}
