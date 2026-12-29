package local.fortunelight.mobile

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import java.lang.ref.WeakReference
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** A row-major window on the desktop's time grid. The unpaired illustration carries no day count. */
internal class LightPulseView(
    context: Context,
    val mode: LightMode,
    private val onFinished: () -> Unit
) : View(context) {
    private val density = resources.displayMetrics.density
    private val immersive = mode == LightMode.IMMERSIVE
    private val card = RectF()
    private val grid = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val caption = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val headline = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val gold = Color.rgb(255, 209, 102)
    private val blue = Color.rgb(156, 195, 255)
    private val ember = Color.rgb(255, 94, 58)
    private val ash = Color.rgb(108, 67, 50)
    private val dark = Color.rgb(42, 42, 58)
    private val goldGlow = glow(gold)
    private val emberGlow = glow(ember)
    private val raysX = FloatArray(16) { cos(it * PI / 8).toFloat() }
    private val raysY = FloatArray(16) { sin(it * PI / 8).toFloat() }
    private var rows = 0
    private var pitch = 0f
    private var scene: LightPulse? = null
    private var detail = ""
    private var started = 0L
    private var motion = true
    private val exit = Runnable { onFinished() }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        isClickable = false
        isFocusable = false
        isSaveEnabled = false
    }

    fun play(value: LightPulse): (LightEstimate) -> Unit {
        removeCallbacks(exit)
        motion = ValueAnimator.areAnimatorsEnabled()
        started = SystemClock.uptimeMillis()
        scene = value
        detail = value.detail
        postDelayed(exit, DURATION_MS)
        invalidate()
        val owner = WeakReference(this)
        return { estimate ->
            val view = owner.get()
            if (view != null && view.scene === value) {
                val updated = value.copy(estimate = estimate)
                if (value.recorded) view.started = SystemClock.uptimeMillis()
                view.scene = updated
                view.detail = updated.detail
                view.invalidate()
            }
        }
    }

    fun finish() {
        removeCallbacks(exit)
        scene = null
    }

    override fun onDetachedFromWindow() {
        finish()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val cw = minOf((w - 24 * density).coerceAtLeast(1f), 390 * density)
        val ch = minOf((h - 24 * density).coerceAtLeast(1f), 278 * density)
        card.set((w - cw) / 2, (h - ch) / 2, (w + cw) / 2, (h + ch) / 2)
        val available = (if (immersive) h - 178 * density else ch - 108 * density).coerceAtLeast(1f)
        val usableWidth = if (immersive) w - 32 * density else cw - 32 * density
        pitch = minOf(usableWidth / COLUMNS, available / (if (immersive) 6 else 8),
            (if (immersive) 29 else 20) * density).coerceAtLeast(1f)
        rows = (available / pitch).toInt().coerceIn(1, if (immersive) 24 else 8)
        val half = pitch * COLUMNS / 2
        val y = h / 2f + (if (immersive) 28 else 25) * density
        grid.set(w / 2f - half, y - rows * pitch / 2, w / 2f + half, y + rows * pitch / 2)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val value = scene ?: return
        if (rows == 0) return
        val elapsed = if (motion) (SystemClock.uptimeMillis() - started).toFloat() else 1510f
        val visibility = minOf((elapsed / 105).coerceIn(.12f, 1f), ((DURATION_MS - elapsed) / 260).coerceIn(0f, 1f))
        val up = value.lightsUp
        val accent = if (up) gold else ember
        val glow = if (up) goldGlow else emberGlow
        if (immersive) {
            tint(Color.rgb(8, 10, 18), .94f * visibility)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            halo(canvas, grid.centerX(), grid.centerY(), grid.width(), glow, .10f * visibility)
        } else {
            tint(Color.rgb(9, 10, 18), .98f * visibility)
            canvas.drawRoundRect(card, 20 * density, 20 * density, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = density
            tint(accent, .64f * visibility)
            canvas.drawRoundRect(card, 20 * density, 20 * density, paint)
            paint.style = Paint.Style.FILL
        }
        val estimate = value.estimate
        if (value.recorded && estimate == null) {
            text(canvas, if (up) "入账已记录" else "消费已记录", grid.centerY() - 6*density, 22, accent, visibility, true)
            text(canvas, detail, grid.centerY() + 23*density, 13, Color.LTGRAY, visibility, false)
            if (motion && elapsed < DURATION_MS) postInvalidateOnAnimation()
            return
        }
        // Only an explicit preview may illustrate a made-up day count.
        val tail = (rows / 2 * COLUMNS + 5).toLong()
        val before = estimate?.before ?: if (up) tail - 10 else tail
        val after = estimate?.after ?: if (up) tail else tail - 10
        val difference = abs(after - before)
        val closeup = difference == 0L
        // A fractional change sends a short wave along the edge, then restores the same whole days.
        val count = if (closeup) 6L else difference
        val edge = if (closeup) (before - 3).coerceAtLeast(0) else minOf(before, after)
        val step = minOf(if (count <= 3) 158f else if (up) 86f else 100f, 900f / maxOf(1L, count - 1))
        val time = elapsed - START_MS
        val progress = (time / step).toDouble().coerceIn(0.0, (count - 1).toDouble())
        val focus = edge + if (up) progress.toLong() else count - 1 - progress.toLong()
        val middle = if (count <= (rows - 2) * COLUMNS) edge + count / 2 else focus
        val origin = ((middle / COLUMNS - rows / 2).coerceAtLeast(0)) * COLUMNS
        val size = pitch * .76f
        val position = canvas.save()
        canvas.clipRect(grid.left - pitch * .42f, grid.top - pitch * .42f, grid.right + pitch * .42f, grid.bottom + pitch * .42f)
        if (elapsed < START_MS) {
            val scale = 1f - .32f * (1 - elapsed / START_MS) * (1 - elapsed / START_MS)
            canvas.scale(scale, scale, grid.centerX(), grid.centerY())
        }
        // Work stays proportional to the visible window, even for a very large reassessment.
        for (i in 0 until rows * COLUMNS) {
            val index = origin + i
            val x = grid.left + (i % COLUMNS + .5f) * pitch
            val y = grid.top + (i / COLUMNS + .5f) * pitch
            val offset = index - edge
            val affected = offset >= 0 && offset < count
            val order = if (up) offset else count - offset - 1
            val age = time - order * step
            val a = cell(index, before, estimate?.assetsBefore ?: 0)
            val b = cell(index, after, estimate?.assetsAfter ?: 0)
            val color = if ((if (affected) age else time) < 0f) a else b
            tint(color, visibility)
            canvas.drawRect(x - size/2, y - size/2, x + size/2, y + size/2, paint)
        }
        // Only recent transitions need individual bloom and ash. Older ones are in the base grid.
        val last = progress.toLong()
        for (order in maxOf(0L, last - 15)..last) {
            val age = time - order * step
            if (age < 0f || age >= FLASH_MS) continue
            val index = edge + if (up) order else count - order - 1
            val i = index - origin
            if (i < 0 || i >= rows * COLUMNS) continue
            val x = grid.left + (i % COLUMNS + .5f) * pitch
            val y = grid.top + (i / COLUMNS + .5f) * pitch
            val target = cell(index, after, estimate?.assetsAfter ?: 0)
            transition(canvas, x, y, target, up, age / FLASH_MS, visibility, order == last)
        }
        canvas.restoreToCount(position)
        val title = when {
            estimate == null -> value.title
            estimate.hours == 0.0 -> if (up) "入账已记录" else "消费已记录"
            up -> "自由时间增加"
            else -> "自由时间减少"
        }
        val titleY = grid.top - (if (immersive) 58 else 44) * density
        text(canvas, title, titleY, if (immersive) 30 else 23, if (up) gold else Color.rgb(255,177,140), visibility, true)
        text(canvas, detail, grid.top - (if (immersive) 28 else 19) * density,
            if (immersive) 16 else 13, Color.rgb(220, 218, 213), visibility, false)
        if (estimate != null) {
            val label = if (closeup) "时间特写 · 整灯不变" else "整日特写 · 一格一天"
            text(canvas, label, grid.bottom + 20 * density, 12, Color.LTGRAY, visibility, false)
        }
        if (motion && elapsed < DURATION_MS) postInvalidateOnAnimation()
    }

    private fun cell(index: Long, count: Long, assets: Long) = when {
        index >= count -> dark
        index < assets -> blue
        else -> gold
    }

    private fun transition(canvas: Canvas, x: Float, y: Float, target: Int, up: Boolean, t: Float, alpha: Float, newest: Boolean) {
        val decay = (1f - t) * (1f - t)
        val flash = if (up) Color.rgb(255, 250, 225) else ember
        val color = if (up) blend(flash, target, t)
            else if (t < .42f) blend(ember, ash, t / .42f) else blend(ash, target, (t - .42f) / .58f)
        halo(canvas, x, y, pitch * (1.3f + .7f * t), if (up) goldGlow else emberGlow, .66f * decay * alpha)
        val r = pitch * (.38f + .12f * decay)
        tint(color, alpha)
        canvas.drawRect(x - r, y - r, x + r, y + r, paint)
        if (newest) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = density * 1.6f
            tint(flash, decay * alpha)
            canvas.drawCircle(x, y, pitch * (.72f + 2.4f * t), paint)
            paint.style = Paint.Style.FILL
        }
        for (i in raysX.indices) {
            val distance = pitch * (.53f + t * (1.15f + .31f * (i % 5)))
            val px = x + raysX[i] * distance
            val py = y + raysY[i] * distance + pitch * t * t * if (up) -.62f else 1.38f
            tint(if (up || t < .25f) flash else Color.LTGRAY, (1f - t) * alpha)
            canvas.drawRect(px - density, py - density, px + density, py + density, paint)
        }
    }

    private fun blend(a: Int, b: Int, t: Float) = Color.rgb(
        (Color.red(a) * (1 - t) + Color.red(b) * t).toInt(),
        (Color.green(a) * (1 - t) + Color.green(b) * t).toInt(),
        (Color.blue(a) * (1 - t) + Color.blue(b) * t).toInt())

    private fun text(canvas: Canvas, value: String, y: Float, size: Int, color: Int, alpha: Float, bold: Boolean) {
        caption.typeface = if (bold) headline else Typeface.DEFAULT
        caption.textSize = size * density
        val limit = if (immersive) width - 20 * density else card.width() - 24 * density
        val measured = caption.measureText(value)
        if (measured > limit && limit > 0) caption.textSize *= limit / measured
        caption.color = color
        caption.alpha = (alpha * 255).toInt()
        canvas.drawText(value, width / 2f, y, caption)
    }

    private fun glow(color: Int) = RadialGradient(0f, 0f, 1f, intArrayOf(color, color and 0x00ffffff), null, Shader.TileMode.CLAMP)

    private fun halo(canvas: Canvas, x: Float, y: Float, radius: Float, shader: RadialGradient, alpha: Float) {
        val position = canvas.save()
        canvas.translate(x, y)
        canvas.scale(radius, radius)
        paint.shader = shader
        paint.alpha = (alpha.coerceIn(0f, 1f) * 255).toInt()
        canvas.drawCircle(0f, 0f, 1f, paint)
        paint.shader = null
        canvas.restoreToCount(position)
    }

    private fun tint(color: Int, alpha: Float) {
        paint.color = color
        paint.alpha = (alpha.coerceIn(0f, 1f) * 255).toInt()
    }

    private companion object {
        const val COLUMNS = 18
        const val START_MS = 200f
        const val FLASH_MS = 410f
        const val DURATION_MS = 1_800L
    }
}
