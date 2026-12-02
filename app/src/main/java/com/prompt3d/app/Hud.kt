package com.prompt3d.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Cores e medidas do tema (roxo e azul neon, como a arte do Gênesis). */
object Theme {
    val BG = Color.rgb(7, 6, 15)
    val PANEL_TOP = Color.argb(225, 26, 20, 64)
    val PANEL_BOTTOM = Color.argb(225, 12, 9, 32)
    val TILE_TOP = Color.argb(235, 30, 26, 74)
    val TILE_BOTTOM = Color.argb(235, 14, 12, 38)
    val VIOLET = Color.rgb(132, 84, 255)
    val VIOLET_SOFT = Color.rgb(96, 62, 200)
    val CYAN = Color.rgb(64, 196, 255)
    val HOLO = Color.rgb(52, 180, 255)
    val TEXT = Color.rgb(234, 232, 255)
    val TEXT_DIM = Color.rgb(156, 151, 201)
    val SELECTED_TOP = Color.argb(240, 92, 52, 220)
    val SELECTED_BOTTOM = Color.argb(240, 52, 30, 150)

    val HEAD: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val BODY: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)

    fun dp(ctx: Context, v: Float) = v * ctx.resources.displayMetrics.density
    fun px(ctx: Context, v: Int) = (v * ctx.resources.displayMetrics.density).toInt()
}

/**
 * Moldura neon: cantos chanfrados, gradiente de fundo e borda com brilho (várias passadas,
 * funciona com aceleração por hardware). Reage ao toque (pressionado = mais claro).
 */
class NeonDrawable(
    private val ctx: Context,
    var stroke: Int = Theme.VIOLET,
    var top: Int = Theme.PANEL_TOP,
    var bottom: Int = Theme.PANEL_BOTTOM,
    private val chamferDp: Float = 14f,
    private val radiusDp: Float = 6f,
    private val glow: Boolean = true,
) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()
    private var pressed = false
    var selected = false
        set(v) { field = v; invalidateSelf() }
    private var alphaV = 255

    override fun onBoundsChange(b: Rect) {
        super.onBoundsChange(b)
        rebuild(b)
    }

    private fun rebuild(b: Rect) {
        val inset = Theme.dp(ctx, if (glow) 4f else 1.5f)
        val r = RectF(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
        val c = min(Theme.dp(ctx, chamferDp), min(r.width(), r.height()) / 3f)
        val k = min(Theme.dp(ctx, radiusDp), min(r.width(), r.height()) / 4f)
        path.reset()
        // canto de cima à esquerda e de baixo à direita chanfrados, os outros arredondados
        path.moveTo(r.left, r.top + c)
        path.lineTo(r.left + c, r.top)
        path.lineTo(r.right - k, r.top)
        path.quadTo(r.right, r.top, r.right, r.top + k)
        path.lineTo(r.right, r.bottom - c)
        path.lineTo(r.right - c, r.bottom)
        path.lineTo(r.left + k, r.bottom)
        path.quadTo(r.left, r.bottom, r.left, r.bottom - k)
        path.close()
        val t = if (selected) Theme.SELECTED_TOP else top
        val bo = if (selected) Theme.SELECTED_BOTTOM else bottom
        fill.shader = LinearGradient(0f, r.top, 0f, r.bottom, t, bo, Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: Canvas) {
        rebuild(bounds)
        fill.alpha = alphaV
        canvas.drawPath(path, fill)
        if (pressed) {
            fill.shader = null
            fill.color = Color.argb(60, 140, 120, 255)
            canvas.drawPath(path, fill)
        }
        val base = if (pressed || selected) Theme.CYAN else stroke
        if (Color.alpha(base) == 0) return
        if (glow) {
            for ((w, a) in listOf(7f to 26, 4f to 60)) {
                line.strokeWidth = Theme.dp(ctx, w)
                line.color = withAlpha(base, a * alphaV / 255)
                canvas.drawPath(path, line)
            }
        }
        line.strokeWidth = Theme.dp(ctx, 1.4f)
        line.color = withAlpha(base, 235 * alphaV / 255)
        canvas.drawPath(path, line)
    }

    private fun withAlpha(c: Int, a: Int) = Color.argb(a.coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))

    override fun isStateful() = true

    override fun onStateChange(state: IntArray): Boolean {
        val p = state.contains(android.R.attr.state_pressed)
        if (p == pressed) return false
        pressed = p
        invalidateSelf()
        return true
    }

    override fun setAlpha(alpha: Int) {
        alphaV = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Ícones de linha desenhados em código (24 x 24 unidades), no estilo da arte. */
class IconDrawable(private val kind: Int, var color: Int = Theme.CYAN, private val weight: Float = 1.6f) : Drawable() {
    companion object {
        const val HOME = 0
        const val CUBE = 1
        const val EDIT = 2
        const val FOLDER = 3
        const val CLOUD = 4
        const val GEAR = 5
        const val INFO = 6
        const val IMAGE = 7
        const val SCAN = 8
        const val WAND = 9
        const val HOLO = 10
        const val EXPLODE = 11
        const val PYRAMID = 12
        const val VIDEO = 13
        const val SPARK = 14
        const val REFINE = 15
        const val EXPORT = 16
        const val AR = 17
        const val MENU = 18
        const val CLOSE = 19
        const val LOG = 20
        const val STOP = 21
        const val FLASH = 22
        const val BACK = 23
        const val SOLID = 24
        // v8
        const val UNDO = 25
        const val REDO = 26
        const val COMPARE = 27
        const val SHARE = 28
        const val PAUSE = 29
        const val PLAY = 30
    }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    override fun draw(canvas: Canvas) {
        val b = bounds
        val s = min(b.width(), b.height()) / 24f
        canvas.save()
        canvas.translate(b.left + (b.width() - 24f * s) / 2f, b.top + (b.height() - 24f * s) / 2f)
        canvas.scale(s, s)
        p.color = color
        p.strokeWidth = weight
        p.style = Paint.Style.STROKE
        path.reset()
        when (kind) {
            HOME -> {
                poly(3f, 11f, 12f, 3f, 21f, 11f)
                poly(5.5f, 9.5f, 5.5f, 20.5f, 18.5f, 20.5f, 18.5f, 9.5f)
                poly(10f, 20.5f, 10f, 15f, 14f, 15f, 14f, 20.5f)
            }
            CUBE -> cube(canvas, 12f, 12f, 1f)
            EDIT -> {
                line(4f, 20f, 15f, 9f)
                star(canvas, 17.5f, 6.5f, 3f)
                star(canvas, 7.5f, 5f, 1.6f)
                star(canvas, 20f, 14f, 1.6f)
            }
            FOLDER -> poly(3f, 6f, 10f, 6f, 12f, 8.5f, 21f, 8.5f, 21f, 19f, 3f, 19f, close = true)
            CLOUD -> {
                cloud()
                canvas.drawPath(path, p)
                path.reset()
                poly(12f, 16.5f, 12f, 10.5f)
                poly(9.5f, 13f, 12f, 10.5f, 14.5f, 13f)
            }
            GEAR -> {
                canvas.drawCircle(12f, 12f, 3f, p)
                canvas.drawCircle(12f, 12f, 6.6f, p)
                canvas.drawPath(path, p)
                path.reset()
                p.strokeWidth = weight * 1.7f
                for (i in 0 until 8) {
                    val a = i * PI / 4
                    line(12f + 6.8f * cos(a).toFloat(), 12f + 6.8f * sin(a).toFloat(),
                        12f + 9.3f * cos(a).toFloat(), 12f + 9.3f * sin(a).toFloat())
                }
                canvas.drawPath(path, p)
                path.reset()
                p.strokeWidth = weight
            }
            INFO -> {
                canvas.drawCircle(12f, 12f, 9f, p)
                line(12f, 11f, 12f, 17f)
                dot(canvas, 12f, 7.5f, 1.1f)
            }
            IMAGE -> {
                canvas.drawRoundRect(RectF(3f, 5f, 21f, 19f), 2f, 2f, p)
                poly(5f, 17f, 10f, 11f, 13.5f, 14.5f, 15.5f, 12.5f, 19f, 17f)
                canvas.drawCircle(16f, 8.8f, 1.6f, p)
            }
            SCAN -> {
                brackets()
                cube(canvas, 12f, 12f, 0.45f)
            }
            WAND -> {
                line(4f, 20f, 14f, 10f)
                star(canvas, 17f, 6.5f, 3.2f)
                star(canvas, 20.5f, 12f, 1.5f)
                star(canvas, 10.5f, 4f, 1.5f)
            }
            HOLO -> {
                canvas.drawOval(RectF(5f, 17.5f, 19f, 21f), p)
                line(7.5f, 18.5f, 9.5f, 6f)
                line(16.5f, 18.5f, 14.5f, 6f)
                cube(canvas, 12f, 9.5f, 0.38f)
            }
            EXPLODE -> {
                canvas.drawRect(3.5f, 3.5f, 8.5f, 8.5f, p)
                canvas.drawRect(15.5f, 3.5f, 20.5f, 8.5f, p)
                canvas.drawRect(3.5f, 15.5f, 8.5f, 20.5f, p)
                canvas.drawRect(15.5f, 15.5f, 20.5f, 20.5f, p)
                canvas.drawRect(10f, 10f, 14f, 14f, p)
            }
            PYRAMID -> {
                poly(12f, 3f, 21f, 19.5f, 3f, 19.5f, close = true)
                line(12f, 3f, 12f, 19.5f)
            }
            VIDEO -> {
                canvas.drawRoundRect(RectF(3f, 7f, 15.5f, 17f), 2f, 2f, p)
                poly(15.5f, 11f, 21f, 7.5f, 21f, 16.5f, 15.5f, 13f)
            }
            SPARK -> {
                star(canvas, 10.5f, 13f, 6.5f)
                star(canvas, 18.5f, 5.5f, 2.6f)
            }
            REFINE -> {
                canvas.drawRect(4f, 4f, 20f, 20f, p)
                for (t in listOf(9.33f, 14.66f)) {
                    line(t, 4f, t, 20f)
                    line(4f, t, 20f, t)
                }
                line(4f, 20f, 20f, 4f)
            }
            EXPORT -> {
                poly(12f, 3.5f, 12f, 15f)
                poly(8f, 11f, 12f, 15f, 16f, 11f)
                poly(4f, 15f, 4f, 20f, 20f, 20f, 20f, 15f)
            }
            AR -> {
                cube(canvas, 12f, 10.5f, 0.55f)
                canvas.drawOval(RectF(5f, 17f, 19f, 21f), p)
            }
            MENU -> {
                line(4f, 6.5f, 20f, 6.5f)
                line(4f, 12f, 20f, 12f)
                line(4f, 17.5f, 20f, 17.5f)
            }
            CLOSE -> {
                line(6f, 6f, 18f, 18f)
                line(18f, 6f, 6f, 18f)
            }
            LOG -> for (y in listOf(6f, 12f, 18f)) {
                dot(canvas, 4.5f, y, 1.1f)
                line(8.5f, y, 20f, y)
            }
            STOP -> canvas.drawRoundRect(RectF(6.5f, 6.5f, 17.5f, 17.5f), 2f, 2f, p)
            FLASH -> poly(13f, 2.5f, 5.5f, 13.5f, 11f, 13.5f, 10f, 21.5f, 18.5f, 10f, 13f, 10f, close = true)
            BACK -> {
                line(20f, 12f, 4.5f, 12f)
                poly(10.5f, 6f, 4.5f, 12f, 10.5f, 18f)
            }
            SOLID -> {
                canvas.drawCircle(12f, 12f, 8.5f, p)
                path.reset()
                path.addArc(RectF(6.5f, 6.5f, 17.5f, 17.5f), 200f, 70f)
            }
            UNDO -> {
                poly(9f, 5f, 5f, 9f, 9f, 13f)
                path.moveTo(5f, 9f)
                path.lineTo(14f, 9f)
                path.cubicTo(21f, 9f, 21f, 19f, 14f, 19f)
                path.lineTo(8f, 19f)
            }
            REDO -> {
                poly(15f, 5f, 19f, 9f, 15f, 13f)
                path.moveTo(19f, 9f)
                path.lineTo(10f, 9f)
                path.cubicTo(3f, 9f, 3f, 19f, 10f, 19f)
                path.lineTo(16f, 19f)
            }
            COMPARE -> {
                canvas.drawRoundRect(RectF(3f, 5f, 21f, 19f), 2f, 2f, p)
                line(12f, 2.5f, 12f, 21.5f)
                poly(8.5f, 10f, 6.5f, 12f, 8.5f, 14f)
                poly(15.5f, 10f, 17.5f, 12f, 15.5f, 14f)
            }
            SHARE -> {
                canvas.drawCircle(18f, 5.5f, 2.4f, p)
                canvas.drawCircle(6f, 12f, 2.4f, p)
                canvas.drawCircle(18f, 18.5f, 2.4f, p)
                line(8.1f, 10.9f, 15.9f, 6.6f)
                line(8.1f, 13.1f, 15.9f, 17.4f)
            }
            PAUSE -> {
                line(9f, 6f, 9f, 18f)
                line(15f, 6f, 15f, 18f)
            }
            PLAY -> poly(8f, 5f, 19f, 12f, 8f, 19f, close = true)
        }
        canvas.drawPath(path, p)
        canvas.restore()
    }

    private fun line(x0: Float, y0: Float, x1: Float, y1: Float) {
        path.moveTo(x0, y0)
        path.lineTo(x1, y1)
    }

    private fun poly(vararg v: Float, close: Boolean = false) {
        path.moveTo(v[0], v[1])
        var i = 2
        while (i + 1 < v.size) {
            path.lineTo(v[i], v[i + 1])
            i += 2
        }
        if (close) path.close()
    }

    private fun dot(c: Canvas, x: Float, y: Float, r: Float) {
        p.style = Paint.Style.FILL
        c.drawCircle(x, y, r, p)
        p.style = Paint.Style.STROKE
    }

    private fun star(c: Canvas, x: Float, y: Float, r: Float) {
        val q = r * 0.28f
        path.moveTo(x, y - r)
        path.quadTo(x + q, y - q, x + r, y)
        path.quadTo(x + q, y + q, x, y + r)
        path.quadTo(x - q, y + q, x - r, y)
        path.quadTo(x - q, y - q, x, y - r)
        path.close()
    }

    private fun cube(c: Canvas, x: Float, y: Float, k: Float) {
        val pts = floatArrayOf(0f, -9.5f, 8.5f, -4.8f, 8.5f, 4.8f, 0f, 9.5f, -8.5f, 4.8f, -8.5f, -4.8f)
        path.moveTo(x + pts[0] * k, y + pts[1] * k)
        var i = 2
        while (i < pts.size) {
            path.lineTo(x + pts[i] * k, y + pts[i + 1] * k)
            i += 2
        }
        path.close()
        path.moveTo(x - 8.5f * k, y - 4.8f * k)
        path.lineTo(x, y)
        path.lineTo(x + 8.5f * k, y - 4.8f * k)
        path.moveTo(x, y)
        path.lineTo(x, y + 9.5f * k)
    }

    private fun brackets() {
        poly(3f, 8f, 3f, 3f, 8f, 3f)
        poly(16f, 3f, 21f, 3f, 21f, 8f)
        poly(21f, 16f, 21f, 21f, 16f, 21f)
        poly(8f, 21f, 3f, 21f, 3f, 16f)
    }

    private fun cloud() {
        path.moveTo(7f, 18f)
        path.lineTo(17f, 18f)
        path.cubicTo(20f, 18f, 21.5f, 15.5f, 20.5f, 13.3f)
        path.cubicTo(19.8f, 11.6f, 18.5f, 10.7f, 17.2f, 10.6f)
        path.cubicTo(16.5f, 7.5f, 14f, 5.8f, 11.5f, 5.8f)
        path.cubicTo(8.8f, 5.8f, 6.8f, 7.8f, 6.5f, 10.4f)
        path.cubicTo(4.3f, 10.8f, 3f, 12.6f, 3f, 14.3f)
        path.cubicTo(3f, 16.4f, 4.8f, 18f, 7f, 18f)
        path.close()
    }

    override fun setAlpha(alpha: Int) {
        p.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Fábrica dos elementos do HUD. */
object Hud {
    fun text(ctx: Context, t: String, size: Float, color: Int = Theme.TEXT, bold: Boolean = false) = TextView(ctx).apply {
        text = t
        textSize = size
        setTextColor(color)
        typeface = if (bold) Theme.HEAD else Theme.BODY
    }

    /** Botão neon com ícone opcional à esquerda (ou acima, em "tile"). */
    fun button(ctx: Context, label: String, icon: Int = -1, tile: Boolean = false, iconColor: Int = Theme.CYAN): LinearLayout {
        val pad = Theme.px(ctx, if (tile) 4 else 12)
        return LinearLayout(ctx).apply {
            orientation = if (tile) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = NeonDrawable(ctx, chamferDp = if (tile) 12f else 9f, top = Theme.TILE_TOP, bottom = Theme.TILE_BOTTOM)
            setPadding(pad, Theme.px(ctx, if (tile) 10 else 8), pad, Theme.px(ctx, if (tile) 10 else 8))
            isClickable = true
            isFocusable = true
            if (icon >= 0) {
                val iv = View(ctx)
                iv.background = IconDrawable(icon, iconColor)
                val s = Theme.px(ctx, if (tile) 30 else 20)
                addView(iv, LinearLayout.LayoutParams(s, s).apply {
                    if (tile) bottomMargin = Theme.px(ctx, 6) else rightMargin = Theme.px(ctx, 7)
                })
            }
            val tv = text(ctx, label, if (tile) 11.5f else 13f, Theme.TEXT, bold = true)
            tv.gravity = Gravity.CENTER
            tv.maxLines = 2
            tag = tv
            addView(tv)
        }
    }

    fun setLabel(button: View, label: String) {
        (button.tag as? TextView)?.text = label
    }

    fun setSelected(button: View, sel: Boolean) {
        (button.background as? NeonDrawable)?.selected = sel
    }

    fun enable(v: View, on: Boolean) {
        v.isEnabled = on
        v.alpha = if (on) 1f else 0.38f
    }

    fun panel(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        background = NeonDrawable(ctx)
        isClickable = true // toques no painel não giram o modelo atrás dele
        val p = Theme.px(ctx, 14)
        setPadding(p, p, p, p)
    }
}

/** Anel de progresso com a etapa atual, as etapas da tarefa e o tempo. */
class ProgressHud(ctx: Context) : View(ctx) {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.TEXT; typeface = Theme.HEAD }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.TEXT_DIM; typeface = Theme.BODY }
    private val dotP = Paint(Paint.ANTI_ALIAS_FLAG)
    private val frame = NeonDrawable(ctx, chamferDp = 12f)
    private val start = System.nanoTime()
    private val oval = RectF()

    init {
        background = frame
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d = resources.displayMetrics.density
        val h = height.toFloat()
        val t = (System.nanoTime() - start) / 1e9f
        val p = Engine.progress
        val r = h * 0.32f
        val cx = h * 0.5f + 6 * d
        val cy = h / 2f
        oval.set(cx - r, cy - r, cx + r, cy + r)
        track.strokeWidth = 5 * d
        track.color = Color.argb(90, 132, 84, 255)
        canvas.drawArc(oval, 0f, 360f, false, track)
        // marcas girando em volta
        track.strokeWidth = 1.5f * d
        track.color = Color.argb(150, 64, 196, 255)
        val o2 = RectF(cx - r - 7 * d, cy - r - 7 * d, cx + r + 7 * d, cy + r + 7 * d)
        for (i in 0 until 6) canvas.drawArc(o2, t * 60f + i * 60f, 22f, false, track)
        for ((w, a) in listOf(11f to 35, 7f to 80, 4.5f to 255)) {
            arc.strokeWidth = w * d
            arc.color = Color.argb(a, 64, 196, 255)
            canvas.drawArc(oval, -90f, 360f * p.coerceIn(0.002f, 1f), false, arc)
        }
        txt.textSize = 15 * d
        txt.textAlign = Paint.Align.CENTER
        canvas.drawText(String.format(Locale.US, "%d%%", (p * 100).toInt()), cx, cy + 5 * d, txt)

        val x0 = cx + r + 22 * d
        txt.textAlign = Paint.Align.LEFT
        txt.textSize = 14 * d
        val secs = ((System.currentTimeMillis() - Engine.jobStart) / 1000).coerceAtLeast(0)
        val stage = Engine.STAGE_NAMES.getOrElse(Engine.stage) { "" }
        canvas.drawText(Engine.title, x0, 24 * d, txt)
        small.textSize = 11.5f * d
        canvas.drawText(String.format(Locale.US, "%s  ·  %02d:%02d", stage, secs / 60, secs % 60), x0, 41 * d, small)
        // etapas
        val stages = Engine.stages
        if (stages.isNotEmpty()) {
            val avail = width - x0 - 14 * d
            val step = min(avail / stages.size, 64 * d)
            val cur = stages.indexOf(Engine.stage)
            small.textSize = 9.5f * d
            small.textAlign = Paint.Align.CENTER
            for ((i, sIdx) in stages.withIndex()) {
                val x = x0 + step * i + step / 2f - 4 * d
                val y = h - 26 * d
                if (i > 0) {
                    dotP.color = if (i <= cur) Theme.CYAN else Color.argb(90, 132, 84, 255)
                    dotP.strokeWidth = 2 * d
                    canvas.drawLine(x - step + 6 * d, y, x - 6 * d, y, dotP)
                }
                when {
                    i < cur -> {
                        dotP.style = Paint.Style.FILL
                        dotP.color = Theme.CYAN
                        canvas.drawCircle(x, y, 4.5f * d, dotP)
                    }
                    i == cur -> {
                        dotP.style = Paint.Style.FILL
                        dotP.color = Color.argb((140 + 115 * sin(t * 5f)).toInt().coerceIn(0, 255), 64, 196, 255)
                        canvas.drawCircle(x, y, 6f * d, dotP)
                    }
                    else -> {
                        dotP.style = Paint.Style.STROKE
                        dotP.strokeWidth = 1.5f * d
                        dotP.color = Color.argb(160, 132, 84, 255)
                        canvas.drawCircle(x, y, 4.5f * d, dotP)
                    }
                }
                dotP.style = Paint.Style.FILL
                small.color = if (i <= cur) Theme.TEXT else Theme.TEXT_DIM
                canvas.drawText(Engine.STAGE_SHORT.getOrElse(sIdx) { "" }, x, y + 16 * d, small)
            }
            small.color = Theme.TEXT_DIM
            small.textAlign = Paint.Align.LEFT
        }
        if (visibility == VISIBLE) postInvalidateDelayed(80)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val d = resources.displayMetrics.density
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val want = (340 * d).toInt()
        setMeasuredDimension(if (w > 0) min(w, want) else want, (96 * d).toInt())
    }
}
