package com.dshpocket.agent

import android.content.Context
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import kotlin.math.sin

/**
 * 加载动画：多段渐变圆环（蓝→青→绿→黄→紫）+ 外发光 + 星点粒子 + 多层同心圆 + 淡灰几何背景。
 * 中心文字固定，整体彩环匀速旋转；纯 Canvas 绘制，不依赖任何图片资源。
 * 用于网关尚未就绪时替代浏览器错误页。
 */
internal class LoadingRingView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    // BlurMaskFilter 外发光在硬件加速下会被忽略，此 View 关掉硬件加速以显示发光
    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    // —— 背景：淡灰渐变 + 斜切几何面 ——
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val facetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x0A8899AA // 极淡冷灰切面
    }

    // —— 同心圆：几圈淡灰细线 ——
    private val orbitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x2A9AA6B5
        strokeWidth = 1f * density
    }

    // —— 彩环：主环 + 外发光 ——
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        maskFilter = BlurMaskFilter(10 * density, BlurMaskFilter.Blur.NORMAL)
    }
    private val diameterPx = 160 * density
    private val strokePx = 14 * density
    private val segmentColors = intArrayOf(
        0xFF2196F3.toInt(), // 蓝
        0xFF26C6DA.toInt(), // 青
        0xFF66BB6A.toInt(), // 绿
        0xFFFFCA28.toInt(), // 黄
        0xFFAB47BC.toInt()  // 紫
    )
    private val bounds = RectF()

    // —— 星点粒子：固定种子生成，位置稳定，透明度随时间闪烁 ——
    private data class Star(val rx: Float, val ry: Float, val radius: Float, val phase: Float)
    private val stars = mutableListOf<Star>()
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private var starsReady = false

    // —— 中心文字 ——
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF1A1A1A.toInt()
        textAlign = Paint.Align.CENTER
        textSize = 16 * density
    }
    private val text = "加载中…"

    private var sweep = 0f
    private var startTime = 0L
    private var lastFrame = 0L
    private val spin = object : Runnable {
        override fun run() {
            val now = android.os.SystemClock.uptimeMillis()
            val delta = if (lastFrame == 0L) 0L else now - lastFrame
            lastFrame = now
            sweep = (sweep + delta * 0.12f) % 360f
            invalidate()
            handler.postDelayed(this, 16L)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val radius = diameterPx / 2f
        bounds.set(w / 2f - radius, h / 2f - radius, w / 2f + radius, h / 2f + radius)
        ringPaint.strokeWidth = strokePx
        glowPaint.strokeWidth = strokePx
        // 淡灰背景渐变（上浅下略深）
        bgPaint.shader = LinearGradient(0f, 0f, 0f, h.toFloat(),
            intArrayOf(0xFFF7F9FC.toInt(), 0xFFE8EDF4.toInt()), null, Shader.TileMode.CLAMP)
        // 固定种子生成星点：分布在彩环附近的圆形区域
        if (!starsReady && w > 0 && h > 0) {
            val rnd = java.util.Random(20261124L)
            val span = diameterPx * 1.15f
            repeat(46) {
                val ang = (rnd.nextFloat() * 2f - 1f) * Math.PI.toFloat()
                val dist = (0.35f + rnd.nextFloat() * 0.65f) * span / 2f
                stars.add(Star(
                    (kotlin.math.cos(ang) * dist) / w,
                    (kotlin.math.sin(ang) * dist) / h,
                    (0.8f + rnd.nextFloat() * 1.8f) * density,
                    rnd.nextFloat() * 6.28f,
                ))
            }
            starsReady = true
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = android.os.SystemClock.uptimeMillis()
        if (startTime == 0L) startTime = now
        val t = (now - startTime) / 1000f
        val cx = width / 2f
        val cy = height / 2f

        // 1) 淡灰渐变背景 + 斜切几何面（覆盖外部设置的纯白底）
        canvas.drawPaint(bgPaint)
        drawFacets(canvas)

        // 2) 多层同心圆
        val baseR = diameterPx / 2f
        canvas.drawCircle(cx, cy, baseR * 1.55f, orbitPaint)
        canvas.drawCircle(cx, cy, baseR * 1.30f, orbitPaint)
        canvas.drawCircle(cx, cy, baseR * 0.46f, orbitPaint)

        // 3) 星点粒子（呼吸闪烁）
        for (s in stars) {
            val a = (0.35f + 0.45f * (1f + sin(t * 2.2f + s.phase)) / 2f) * 255f
            starPaint.color = (a.toInt() shl 24) or 0xFFFFFF
            canvas.drawCircle(cx + s.rx * width, cy + s.ry * height, s.radius, starPaint)
        }

        // 4) 彩环 + 动态外发光：发光强度随时间呼吸（约2.5秒一周期）
        val glowAlpha = (0.35f + 0.45f * (1f + sin(t * 2.5f)) / 2f) * 255f
        val per = 360f / segmentColors.size
        for (i in segmentColors.indices) {
            val start = sweep + i * per + 2f
            ringPaint.color = segmentColors[i]
            glowPaint.color = segmentColors[i]
            glowPaint.alpha = glowAlpha.toInt()
            canvas.drawArc(bounds, start, per - 4f, false, glowPaint)
            canvas.drawArc(bounds, start, per - 4f, false, ringPaint)
        }

        // 5) 中心文字
        val fm = textPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, cx, baseline, textPaint)
    }

    /** 淡灰斜切几何面，模拟目标图的切面质感。 */
    private fun drawFacets(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        // 左上大三角
        var p = Path()
        p.moveTo(0f, 0f); p.lineTo(w * 0.42f, 0f); p.lineTo(0f, h * 0.5f); p.close()
        canvas.drawPath(p, facetPaint)
        // 右下大三角
        p = Path()
        p.moveTo(w, h); p.lineTo(w * 0.58f, h); p.lineTo(w, h * 0.46f); p.close()
        canvas.drawPath(p, facetPaint)
        // 右侧竖切带
        p = Path()
        p.moveTo(w, h * 0.18f); p.lineTo(w, h * 0.72f); p.lineTo(w * 0.86f, h * 0.45f); p.close()
        canvas.drawPath(p, facetPaint)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lastFrame = 0L
        startTime = 0L
        starsReady = false
        stars.clear()
        handler.post(spin)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(spin)
        super.onDetachedFromWindow()
    }
}
