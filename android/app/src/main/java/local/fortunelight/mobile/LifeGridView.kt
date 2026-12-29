package local.fortunelight.mobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.*

/** Fixed date coordinates. Only the viewport moves, and stationary cells need no frame timer. */
internal class LifeGridView(context: Context, val map: DayMap) : View(context) {
    private val ink = Paint()
    private val density = resources.displayMetrics.density
    private var pitch = 0f
    private val rows = max(1, (map.total + map.columns - 1) / map.columns)
    private var x = 0f
    private var y = 0f
    private var prevX = 0f
    private var prevY = 0f
    private val fit get() = min(width.toFloat()/map.columns, height.toFloat()/rows)
    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoom(detector.scaleFactor,detector.focusX,detector.focusY)
            return true
        }
    })
    init {
        contentDescription = "一格一天，今天起亮灯 ${map.lit} 天，其中独立资产 ${map.blue} 天"
        setBackgroundColor(0xfff6f1e7.toInt())
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { focus(map.past) }
    fun focus(day: Int) {
        pitch = max(fit,10f*density)
        x = width/2f - (day%map.columns + .5f)*pitch
        y = height/2f - (day/map.columns + .5f)*pitch
        constrain()
    }
    fun overview() { pitch = fit; constrain() }
    fun zoom(factor: Float, px: Float = width/2f, py: Float = height/2f) {
        if (pitch <= 0f) return
        val next = (pitch * factor).coerceIn(fit,max(fit,32f*density))
        x = px - (px-x)*next/pitch
        y = py - (py-y)*next/pitch
        pitch = next
        constrain()
    }
    private fun constrain() {
        fun bound(v: Float, room: Float) = if (room >= 0f) room/2 else v.coerceIn(room,0f)
        x = bound(x,width-map.columns*pitch)
        y = bound(y,height-rows*pitch)
        invalidate()
    }
    override fun performClick(): Boolean { super.performClick(); return true }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scale.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> parent?.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_MOVE -> if (event.pointerCount == 1 && !scale.isInProgress) {
                x += event.x-prevX; y += event.y-prevY; constrain()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val remaining = if (event.actionIndex == 0) 1 else 0
                prevX = event.getX(remaining); prevY = event.getY(remaining)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
        }
        prevX = event.x; prevY = event.y
        return true
    }
    override fun onDraw(canvas: Canvas) {
        if (pitch <= 0f) return
        ink.isAntiAlias = pitch < 6f
        val gap = if (pitch < 2f) 0f else min(pitch*.17f,2f*density)
        val first = max(0,(-x/pitch).toInt())
        val last = min(map.columns-1,((width-x)/pitch).toInt())
        for (r in max(0,(-y/pitch).toInt())..min(rows-1,((height-y)/pitch).toInt())) {
            for (c in first..last) {
                val index = r*map.columns+c
                if (index >= map.total) break
                ink.color = when {
                    index < map.past -> if (index in map.registered) 0xff685239.toInt() else 0xffe5ded0.toInt()
                    index < map.past + map.blue -> 0xff547fab.toInt()
                    index < map.past + map.lit -> 0xffc4851c.toInt()
                    else -> 0xff858c92.toInt()
                }
                val left=x+c*pitch; val top=y+r*pitch
                canvas.drawRect(left,top,left+pitch-gap,top+pitch-gap,ink)
                if (index==map.past || index==map.edge && map.lit>0) {
                    ink.style=Paint.Style.STROKE
                    ink.strokeWidth=max(1f,min(density*2,pitch*.18f))
                    ink.color=if (index==map.past) 0xffffbb21.toInt() else 0xff402909.toInt()
                    canvas.drawRect(left,top,left+pitch-gap,top+pitch-gap,ink)
                    ink.style=Paint.Style.FILL
                }
            }
        }
    }
}
