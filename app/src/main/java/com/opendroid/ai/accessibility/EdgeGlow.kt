package com.opendroid.ai.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.SweepGradient
import android.os.SystemClock
import kotlin.math.sin
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.View
import android.view.WindowManager
import com.opendroid.ai.core.agent.AgentState

/** Neon border while the agent works; red when it needs approval. */
class EdgeGlow(private val service: AccessibilityService) {
    private var view: View? = null

    fun update(state: AgentState) {
        val color = when (state) {
            is AgentState.Listening, is AgentState.Speaking -> Color.rgb(240, 240, 245)
            is AgentState.Thinking, is AgentState.ExecutingPlan -> Color.rgb(214, 184, 128)
            is AgentState.PlanProposed -> Color.rgb(255, 45, 70)
            else -> return hide()
        }
        val border = view as? Aurora ?: Aurora(service).also {
            val params = WindowManager.LayoutParams(
                -1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            service.getSystemService(WindowManager::class.java).addView(it, params)
            view = it
        }
        border.color = color
    }

    /** Light that travels around the screen edge, soft outside and bright at the rim. */
    private class Aurora(context: Context) : View(context) {
        var color = Color.WHITE
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val turn = Matrix()

        override fun onDraw(canvas: Canvas) {
            val dp = resources.displayMetrics.density
            val t = SystemClock.uptimeMillis()
            val sweep = SweepGradient(width / 2f, height / 2f,
                intArrayOf(color, Color.TRANSPARENT, Color.WHITE, color, Color.TRANSPARENT, color), null)
            turn.setRotate(t % 2600 * 360f / 2600, width / 2f, height / 2f)
            sweep.setLocalMatrix(turn)
            paint.shader = sweep
            val breathe = 1f + 0.25f * sin(t / 350.0).toFloat()
            for ((size, alpha) in listOf(26f to 35, 14f to 80, 5f to 255)) {
                paint.strokeWidth = size * dp * breathe
                paint.alpha = alpha
                canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 30 * dp, 30 * dp, paint)
            }
            postInvalidateOnAnimation()
        }
    }

    fun hide() {
        view?.let { service.getSystemService(WindowManager::class.java).removeView(it) }
        view = null
    }
}
