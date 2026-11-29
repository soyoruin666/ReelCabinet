package com.localreel.player

import kotlin.math.abs

/**
 * 把「要铺几张」拆成「几列 × 几行」。
 *
 * 判据是**每格自己的宽高比**：格宽 = 卡宽/列，格高 = 卡高/行，所以
 * 格比例 = (卡宽/卡高) × (行/列)。让它贴近封面本来的形状：漫画约 2:3（0.72），
 * 视频约 16:9（1.6）。多余的格子只是每行的上限，实际摆几张由张数决定
 * （[CoverCropMath.layoutRects] 会让末行平分宽度），不会留下空格。
 */
object CoverGrid {

    /**
     * @param slots 要铺几张，1..9
     * @param spanW 卡片占几列
     * @param spanH 卡片占几行
     * @param wantPortrait 图片（漫画）封面偏竖，视频偏横
     */
    fun bestGrid(
        slots: Int,
        spanW: Int,
        spanH: Int,
        wantPortrait: Boolean = true
    ): Pair<Int, Int> {
        if (slots <= 1) return 1 to 1
        val cardRatio = spanW.coerceAtLeast(1).toFloat() / spanH.coerceAtLeast(1)
        val target = if (wantPortrait) 0.72f else 1.6f
        var best = 1 to slots
        var bestScore = Float.MAX_VALUE
        for (cols in 1..3) {
            for (rows in 1..3) {
                val capacity = cols * rows
                // 装不下就跳过；多出来的格子越多越不划算（一个格子权重抵两份比例偏差）。
                if (capacity < slots) continue
                val waste = capacity - slots
                val cellRatio = cardRatio * rows / cols
                val score = waste * 2f + abs(cellRatio - target)
                if (score < bestScore) {
                    bestScore = score
                    best = cols to rows
                }
            }
        }
        return best
    }
}
