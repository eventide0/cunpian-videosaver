package io.self.videosaver;

import android.app.Activity;
import android.content.Context;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

/**
 * 底部悬浮胶囊提示。
 *
 * 为什么是底部而不是顶部：App 顶部就是标题区，浮条放在上面必然遮挡标题；而**推动内容**更糟
 * （内容下去再回来，视觉上像页面在跳）。所以：胶囊浮在底部最不常用的区域，**不改变任何布局**。
 *
 * 定位方式：外面套一个全屏容器，胶囊在容器里靠 gravity 贴底居中。
 * （直接给根容器里的子 View 设 gravity 实测没被采纳，且布局时序也踩过坑，容器方案最稳。）
 *
 * 材质按 `E:\UI设计库\recipes\00-材质底座.md` 与 `08-液态玻璃-安卓落地.md`：
 * 半透明填充（浅色约 50%、深色约 8%）、1dp 半透明描边、顶部内侧高光 + 底部内侧暗缘、
 * 叠一层噪点当材质底座。View 层做不了 backdrop 模糊，所以是"拟态玻璃"而非真液态玻璃。
 *
 * 用法：
 *  - toast()：短暂提示（2.6 秒自动滑出），用于错误等必须让人知道的；
 *  - capsule()：常驻一点的胶囊（可点击），如"有新版本"。
 */
public final class Notice {

    private static final long ANIM_MS = 240;
    private static final String TAG = "CunPian";
    private static final Object TAG_WRAP = new Object();

    private Notice() {}

    /** 短暂提示（错误等）。 */
    public static void toast(Activity act, CharSequence text) {
        show(act, text, null, null, 2600);
    }

    /**
     * 可点的胶囊。
     * @param actionText 右侧动作文字（可为 null）
     * @param onAction   点击胶囊或动作时执行；为 null 则胶囊不可点
     * @param autoHideMs 自动收起时间；0 = 不自动收起
     */
    public static void capsule(Activity act, CharSequence text, String actionText,
                               Runnable onAction, long autoHideMs) {
        show(act, text, actionText, onAction, autoHideMs);
    }

    private static void show(final Activity act, final CharSequence text,
                             final String actionText, final Runnable onAction, final long autoHideMs) {
        if (act == null || act.isFinishing()) return;
        act.runOnUiThread(new Runnable() { @Override public void run() {
            final FrameLayout root = rootOf(act);
            if (root == null) return;
            clear(root);   // 同一时间只留一条

            final View bar = build(act, text, actionText, onAction);
            root.addView(bar);

            // 位置用 layout margin 定（不能用 setX/setY：那是 translation，会被入场动画冲掉；
            //  也不能靠 gravity：实测父容器不采纳 gravity）。布局后按根容器实际尺寸算死。
            bar.post(new Runnable() { @Override public void run() {
                int gap = Math.max(dp(act, 28), dp(act, 22) + navBar(act));
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) bar.getLayoutParams();
                lp.leftMargin = (root.getWidth() - bar.getWidth()) / 2;
                lp.topMargin = root.getHeight() - bar.getHeight() - gap;
                bar.setLayoutParams(lp);
                Log.i(TAG, "NOTICE at " + bar.getWidth() + "x" + bar.getHeight()
                        + " lp.left=" + lp.leftMargin + " lp.top=" + lp.topMargin
                        + " root=" + root.getWidth() + "x" + root.getHeight());
            }});

            // 从下方"被托起"上来：位移 + 轻微放大 + 淡入
            bar.setTranslationY(dp(act, 90));
            bar.setScaleX(0.92f);
            bar.setScaleY(0.92f);
            bar.setAlpha(0f);
            bar.animate().translationY(0f).scaleX(1f).scaleY(1f).alpha(1f).setDuration(ANIM_MS).start();
            if (autoHideMs > 0) {
                bar.postDelayed(new Runnable() { @Override public void run() {
                    hide(root, bar);
                }}, autoHideMs);
            }
        }});
    }

    private static FrameLayout rootOf(Activity act) {
        View v = act.findViewById(android.R.id.content);
        return v instanceof FrameLayout ? (FrameLayout) v : null;
    }

    private static void clear(FrameLayout root) {
        for (int i = root.getChildCount() - 1; i >= 0; i--) {
            View c = root.getChildAt(i);
            if (c.getTag() == TAG_WRAP) root.removeView(c);
        }
    }

    private static void hide(final FrameLayout root, final View bar) {
        if (bar.getParent() != root) return;
        bar.animate().translationY(dp(root.getContext(), 90)).scaleX(0.92f).scaleY(0.92f)
                .alpha(0f).setDuration(ANIM_MS)
                .withEndAction(new Runnable() { @Override public void run() {
                    if (bar.getParent() == root) root.removeView(bar);
                }}).start();
    }

    private static View build(Activity act, CharSequence text, String actionText, final Runnable onAction) {
        Capsule bar = new Capsule(act);
        bar.setTag(TAG_WRAP);
        bar.setBackgroundResource(R.drawable.notice_capsule);
        bar.setClipToOutline(true);
        int p = dp(act, 16);
        bar.setPadding(p, dp(act, 10), p, dp(act, 10));

        android.widget.LinearLayout row = new android.widget.LinearLayout(act);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView tv = new TextView(act);
        tv.setText(text == null ? "" : text);
        tv.setTextSize(13);
        tv.setTextColor(act.getColor(R.color.text_primary));
        tv.setMaxLines(3);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        // 胶囊按内容宽度自适应；超长则截断（整行 width=0+weight 在 wrap_content 容器里会算成 0 宽）
        int maxW = (int) (act.getResources().getDisplayMetrics().widthPixels - dp(act, 32) * 2);
        tv.setMaxWidth(maxW);
        row.addView(tv, new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (actionText != null && onAction != null) {
            TextView btn = new TextView(act);
            btn.setText(actionText);
            btn.setTextSize(12.5f);
            btn.setTextColor(act.getColor(R.color.blue));
            btn.setGravity(Gravity.CENTER);
            btn.setPadding(dp(act, 12), dp(act, 4), dp(act, 2), dp(act, 4));
            btn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    onAction.run();
                }
            });
            row.addView(btn, new android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        bar.addView(row, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (onAction != null) {
            bar.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    onAction.run();
                }
            });
        }
        // 必须显式给 WRAP_CONTENT：不给的话 addView 会用默认的 MATCH_PARENT，胶囊会撑满全屏
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;   // 绝对定位（setX/setY）以此为基准
        bar.setLayoutParams(lp);
        return bar;
    }

    /**
     * 胶囊容器：尺寸只按内容走；噪点材质自己画（裁剪到圆角内、画在文字下层）。
     * 之前把噪点做成 MATCH_PARENT 的子 View，会把整个胶囊撑成全屏 —— 噪点必须是"贴图"而不是"子 View"。
     */
    private static final class Capsule extends FrameLayout {
        private final android.graphics.drawable.Drawable noise;
        private final android.graphics.Paint paint = new android.graphics.Paint();

        Capsule(Activity act) {
            super(act);
            setWillNotDraw(false);
            android.graphics.drawable.Drawable d = null;
            try {
                d = act.getDrawable(R.drawable.noise_tile);
            } catch (Throwable ignored) {
            }
            noise = d;
            paint.setAlpha(26);
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            super.onDraw(canvas);           // 背景：圆角玻璃底 + 描边 + 边缘高光
            if (noise == null) return;
            int r = getHeight() / 2;
            android.graphics.Path path = new android.graphics.Path();
            path.addRoundRect(new android.graphics.RectF(0, 0, getWidth(), getHeight()), r, r,
                    android.graphics.Path.Direction.CW);
            int save = canvas.save();
            canvas.clipPath(path);
            noise.setBounds(0, 0, getWidth(), getHeight());
            noise.setAlpha(26);
            noise.draw(canvas);
            canvas.restoreToCount(save);
        }
    }

    /** 导航条高度（胶囊要浮在它上面）。 */
    private static int navBar(Activity act) {
        int id = act.getResources().getIdentifier("navigation_bar_height", "dimen", "android");
        return id > 0 ? act.getResources().getDimensionPixelSize(id) : 0;
    }

    private static int dp(Context ctx, int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics());
    }
}
