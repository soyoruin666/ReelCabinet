package com.localreel.player

import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import com.localreel.player.databinding.ViewTourCardBinding

/**
 * 分页面教程。
 *
 * 不在启动时一口气把用法讲完 —— 那样没人记得住。改成：进到哪个页面，就只讲这一页
 * 的手势（书架 / 收纳夹 / 文件夹 / 播放 / 看漫画 各一张），卡片浮在底部，不遮内容、
 * 不拦点击。看过一次就写进 SharedPreferences，下次不再出现；
 * 「＋ → 使用教程」可以把记录清空，从头再看一遍。
 */
object Tour {

    private const val PREFS = "local_reel_tour"
    private const val TAG = "tour_card"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun seen(context: Context, key: String): Boolean = prefs(context).getBoolean(key, false)

    private fun mark(context: Context, key: String) {
        prefs(context).edit().putBoolean(key, true).apply()
    }

    /** 清空所有「已看过」记录，回到第一次的样子。 */
    fun reset(context: Context) {
        prefs(context).edit().clear().apply()
    }

    /** 文案直接给字符串资源：里面的「 —— 」会被拆成「手势 / 说明」两段。 */
    fun showSteps(
        host: FrameLayout,
        key: String,
        title: String,
        stepRes: List<Int>,
        bottomDp: Int = 108,
        delayMs: Long = 420L,
        guard: (() -> Boolean)? = null
    ) {
        val steps = stepRes.map { split(host.context.getString(it)) }
        show(host, key, title, steps, bottomDp, delayMs, guard)
    }

    private fun split(raw: String): Pair<String, String> {
        val at = raw.indexOf(" —— ")
        if (at < 0) return raw to ""
        return raw.substring(0, at) to raw.substring(at + 4)
    }

    /**
     * 在 [host] 上浮一张教程卡。
     *
     * @param steps 每项是「手势 to 说明」，手势会加粗标成琥珀色，说明跟在破折号后面。
     * @param bottomDp 卡片离底部的距离，按各页底栏高度调，别压住控件。
     */
    fun show(
        host: FrameLayout,
        key: String,
        title: String,
        steps: List<Pair<String, String>>,
        bottomDp: Int = 108,
        delayMs: Long = 420L,
        guard: (() -> Boolean)? = null
    ) {
        if (steps.isEmpty() || seen(host.context, key)) return
        host.postDelayed({
            if (!host.isAttachedToWindow) return@postDelayed
            // 延时期间页面可能已经翻了：状态不符就别再弹出来。
            if (guard != null && !guard()) return@postDelayed
            if (seen(host.context, key)) return@postDelayed
            // 同一时刻只留一张：连续切页时不要把卡片叠成一摞。
            if (host.findViewWithTag<View>(TAG) != null) return@postDelayed
            host.addView(build(host, key, title, steps, bottomDp))
        }, delayMs)
    }

    /** 立刻收起当前页面上的教程卡（用户开始拖动、切页时可调用）。 */
    fun dismiss(host: FrameLayout) {
        (host.findViewWithTag<View>(TAG))?.let { host.removeView(it) }
    }

    private fun build(
        host: FrameLayout,
        key: String,
        title: String,
        steps: List<Pair<String, String>>,
        bottomDp: Int
    ): View {
        val b = ViewTourCardBinding.inflate(LayoutInflater.from(host.context), host, false)
        b.tourCardRoot.tag = TAG
        b.tvTourTitle.text = title
        b.tvTourBody.text = render(host.context, steps)

        b.tourCardRoot.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            val density = host.resources.displayMetrics.density
            val side = (14 * density).toInt()
            // 重新赋 LayoutParams 会把 XML 里的 margin 丢掉，这里补回来。
            marginStart = side
            marginEnd = side
            bottomMargin = (bottomDp * density).toInt()
        }

        val close = View.OnClickListener {
            mark(host.context, key)
            b.tourCardRoot.animate()
                .alpha(0f)
                .translationY(b.tourCardRoot.height * 0.4f)
                .setDuration(160)
                .withEndAction { host.removeView(b.tourCardRoot) }
                .start()
        }
        b.btnTourOk.setOnClickListener(close)
        b.tvTourClose.setOnClickListener(close)

        b.tourCardRoot.alpha = 0f
        b.tourCardRoot.translationY = (18 * host.resources.displayMetrics.density)
        b.tourCardRoot.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(220)
            .start()
        return b.tourCardRoot
    }

    /** 把手势那条加粗上色，读起来一眼能分清「怎么操作」和「会怎样」。 */
    private fun render(context: Context, steps: List<Pair<String, String>>): CharSequence {
        val amber = ContextCompat.getColor(context, R.color.accent_amber)
        val text = SpannableStringBuilder()
        steps.forEachIndexed { index, (action, detail) ->
            if (index > 0) text.append('\n')
            val start = text.length
            text.append(action)
            text.setSpan(
                StyleSpan(Typeface.BOLD), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            text.setSpan(
                ForegroundColorSpan(amber), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (detail.isNotBlank()) text.append(" —— ").append(detail)
        }
        return text
    }
}
