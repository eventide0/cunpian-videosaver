package io.self.videosaver;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 顶部玻璃提示条：替代系统 Toast / 系统 AlertDialog。
 *
 * 系统控件（Toast 是黑方块、AlertDialog 是系统材质黑框）跟 App 的玻璃语言完全不搭，
 * 这里统一用自绘的圆角玻璃条，挂在窗口顶部（状态栏下方），日间夜间自动跟随主题。
 *
 * 两种用法：
 *  - toast()：短暂提示，2.6 秒后自动滑出；
 *  - banner()：带按钮的常驻条（更新提示），点按钮执行动作。
 */
public final class Notice {

    private static final int MARGIN = 14;          // 横向留白 dp
    private static final long ANIM_MS = 220;

    private Notice() {}

    /** 短暂提示（替代 Toast）。 */
    public static void toast(Activity act, CharSequence text) {
        show(act, text, null, null, 2600);
    }

    /**
     * 常驻条（带「更新」按钮那种）：12 秒后自动滑出。
     * 错过了可以在设置面板里手动「检查更新」再叫出来。
     */
    public static void banner(Activity act, CharSequence text, String actionText, Runnable onAction) {
        show(act, text, actionText, onAction, 12000);
    }

    private static void show(final Activity act, final CharSequence text,
                             final String actionText, final Runnable onAction, final long autoHideMs) {
        if (act == null || act.isFinishing()) return;
        act.runOnUiThread(new Runnable() { @Override public void run() {
            final FrameLayout root = rootOf(act);
            if (root == null) return;
            // 同一时间只留一条，新的顶掉旧的（提示类消息本来就该"只说最新的"）
            clear(root);
            final View bar = build(act, text, actionText, onAction, root);
            root.addView(bar);
            bar.setTranslationY(-dp(act, 150));
            bar.setAlpha(0f);
            bar.animate().translationY(0f).alpha(1f).setDuration(ANIM_MS).start();
            // 顶部就是 App 标题区，浮条会压住标题 → 显示时把内容整体顶下去，退出时还原
            bar.post(new Runnable() { @Override public void run() {
                pushContent(act, bar.getHeight(), true);
            }});
            if (autoHideMs > 0) {
                bar.postDelayed(new Runnable() { @Override public void run() {
                    hide(root, bar);
                }}, autoHideMs);
            }
        }});
    }

    /** 内容区顶部让位给提示条（只让位，不改布局结构）。 */
    private static void pushContent(Activity act, int barH, boolean down) {
        View cr = act.findViewById(R.id.content_root);
        if (cr == null || barH <= 0) return;
        int base = dp(act, 18) + statusBar(act);
        int top = down ? base + barH + dp(act, 8) : base;
        cr.setPadding(cr.getPaddingLeft(), top, cr.getPaddingRight(), cr.getPaddingBottom());
    }

    private static FrameLayout rootOf(Activity act) {
        View v = act.findViewById(android.R.id.content);
        return v instanceof FrameLayout ? (FrameLayout) v : null;
    }

    private static void clear(FrameLayout root) {
        for (int i = root.getChildCount() - 1; i >= 0; i--) {
            View c = root.getChildAt(i);
            if (c.getTag() == TAG) root.removeView(c);
        }
    }

    private static void hide(final FrameLayout root, final View bar) {
        if (bar.getParent() != root) return;
        // 内容先把位置还回去，条再滑走
        final Activity act = (root.getContext() instanceof Activity) ? (Activity) root.getContext() : null;
        if (act != null) pushContent(act, bar.getHeight(), false);
        bar.animate().translationY(-dp(root.getContext(), 150)).alpha(0f).setDuration(ANIM_MS)
                .withEndAction(new Runnable() { @Override public void run() {
                    if (bar.getParent() == root) root.removeView(bar);
                }}).start();
    }

    private static final Object TAG = new Object();

    private static View build(Activity act, CharSequence text, String actionText,
                               final Runnable onAction, FrameLayout root) {
        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundResource(R.drawable.notice_bar);
        bar.setTag(TAG);
        int p = dp(act, 14);
        bar.setPadding(p, dp(act, 11), dp(act, 10), dp(act, 11));

        TextView tv = new TextView(act);
        tv.setText(text == null ? "" : text);
        tv.setTextSize(13);
        tv.setTextColor(act.getColor(R.color.text_primary));
        tv.setMaxLines(2);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        bar.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        if (actionText != null && onAction != null) {
            TextView btn = new TextView(act);
            btn.setText(actionText);
            btn.setTextSize(12.5f);
            btn.setTextColor(act.getColor(R.color.blue));
            btn.setGravity(Gravity.CENTER);
            btn.setPadding(dp(act, 12), dp(act, 6), dp(act, 4), dp(act, 6));
            btn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    onAction.run();
                }
            });
            bar.addView(btn, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        } else if (onAction != null) {
            bar.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    onAction.run();
                }
            });
        }

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(act, MARGIN), statusBar(act) + dp(act, 8), dp(act, MARGIN), 0);
        bar.setLayoutParams(lp);
        return bar;
    }

    /** 状态栏高度（提示条要挂在状态栏下面）。 */
    private static int statusBar(Activity act) {
        int id = act.getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? act.getResources().getDimensionPixelSize(id) : 0;
    }

    private static int dp(Context ctx, int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics());
    }
}
