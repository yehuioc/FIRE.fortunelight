package local.fortunelight.mobile

import android.app.KeyguardManager
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.WindowManager
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

enum class LightMode(val title: String) {
    CENTER("B · 中央悬浮灯阵"),
    IMMERSIVE("C · 全屏沉浸灯阵"),
    OFF("关闭灯阵")
}

internal fun Kind.affectsLight() = this == Kind.EXPENSE || this == Kind.INCOME || this == Kind.REFUND

internal data class LightPulse(val lightsUp: Boolean, val estimate: LightEstimate? = null, val preview: Boolean = false, val recorded: Boolean = false) {

    val title: String get() = if (lightsUp) "自由时间点亮" else "自由时间熄灭"
    val detail: String get() {
        if (recorded && estimate == null) return "已保存 · 等待有效时间基准"
        if (preview) return "效果预览 · 逐格演示"
        val value = estimate?.hours?.let(::abs) ?: return "方向示意 · 格数不代表天数"
        if (value == 0.0) return "估算 · 约 0 分钟"
        val sign = if (lightsUp) "+" else "−"
        val minutes = value * 60
        return when {
            minutes < 1 -> "估算 · ${sign}不足 1 分钟"
            value < 1 -> "估算 · $sign${minutes.roundToInt()} 分钟"
            value < 24 -> "估算 · $sign${floor(value).toInt()} 小时 ${floor(minutes % 60).toInt()} 分钟"
            else -> "估算 · $sign${floor(value / 24).toLong()} 天 ${floor(value % 24).toInt()} 小时"
        }
    }
}

internal fun lightScreenAvailable(context: Context): Boolean {
    val lock = context.getSystemService(KeyguardManager::class.java)
    return !lock.isKeyguardLocked && !lock.isDeviceLocked && context.getSystemService(PowerManager::class.java).isInteractive
}

/** UI consumers are process-local and exist only while the Activity or service is attached. */
internal object PhoneLight {
    private val main = Handler(Looper.getMainLooper())
    private val estimator by lazy { Executors.newSingleThreadExecutor() }
    private var app: WeakReference<MainActivity>? = null
    private var overlay: WeakReference<AccessibilityLightWindow>? = null

    fun connect(host: MainActivity) { app = WeakReference(host) }
    fun disconnect(host: MainActivity) { if (app?.get() === host) app = null }
    fun connect(host: AccessibilityLightWindow) { overlay = WeakReference(host) }
    fun disconnect(host: AccessibilityLightWindow) {
        host.clear()
        if (overlay?.get() === host) overlay = null
    }
    fun hasOverlay() = overlay?.get() != null
    fun clear() {
        app?.get()?.clearLight()
        overlay?.get()?.clear()
    }

    fun saved(context: Context, entry: LedgerEntry, actual: LightEstimate? = null) {
        // Post after commit so the submitting dialog can dismiss before drawing the pulse.
        main.post {
            val settings = AppSettings(context)
            val mode = settings.lightMode
            val activity = app?.get()
            val serviceWindow = overlay?.get()
            val skip = when {
                mode == LightMode.OFF -> "已关闭"
                activity == null && serviceWindow == null -> "无可用显示窗口"
                !lightScreenAvailable(context) -> "锁屏或息屏"
                else -> null
            }
            if (skip != null) { CaptureTrace.event(context,"灯阵 · $skip"); return@post }
            val pulse = LightPulse(entry.kind != Kind.EXPENSE, actual, recorded = true)
            val estimate = activity?.showLight(mode, pulse) ?: serviceWindow?.show(mode, pulse)
                ?: run { CaptureTrace.event(context,"灯阵 · 窗口未就绪"); return@post }
            CaptureTrace.event(context,"灯阵 · 已请求播放")
            if (actual == null && settings.lightBasisEnabled) estimator.execute {
                val movement = runCatching { FreedomBasis.impact(context, entry) }.getOrNull() ?: return@execute
                main.post { estimate(movement) }
            }
        }
    }
}

internal class AccessibilityLightWindow(private val context: Context) {
    private val windows = context.getSystemService(WindowManager::class.java)
    private var view: LightPulseView? = null

    fun show(mode: LightMode, pulse: LightPulse): ((LightEstimate) -> Unit)? {
        if (!lightScreenAvailable(context)) return null
        val active = view
        if (active != null && active.mode == mode) {
            return active.play(pulse)
        }
        clear()
        val canvas = LightPulseView(context, mode) { clear() }
        val match = WindowManager.LayoutParams.MATCH_PARENT
        val bounds = if (mode == LightMode.CENTER) context.resources.displayMetrics.let { metrics ->
            val width = minOf(metrics.widthPixels, (420 * metrics.density).roundToInt())
            val height = minOf(metrics.heightPixels, (320 * metrics.density).roundToInt())
            width to height
        } else match to match
        val params = WindowManager.LayoutParams(
            bounds.first,
            bounds.second,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            title = "财富自由指南灯"
        }
        return try {
            windows.addView(canvas, params)
            view = canvas
            canvas.play(pulse)
        } catch (_: WindowManager.BadTokenException) {
            clear()
            null
        } catch (_: SecurityException) {
            clear()
            null
        } catch (_: WindowManager.InvalidDisplayException) {
            clear()
            null
        }
    }

    fun clear() {
        val previous = view ?: return
        view = null
        previous.finish()
        runCatching { windows.removeViewImmediate(previous) }
    }
}
