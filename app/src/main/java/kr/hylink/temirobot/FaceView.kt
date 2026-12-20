package kr.hylink.temirobot

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.min
import kotlin.random.Random

/** 대기 화면의 얼굴: 눈 두 개와 입 하나. 가끔 눈을 깜빡이고, Temi가 말하는 동안 입을 움직인다. */
class FaceView(context: Context) : View(context) {

    var talking = false
        set(value) {
            if (field == value) return
            field = value
            removeCallbacks(mouthTick)
            mouthOpen = 0f
            if (value && isAttachedToWindow) post(mouthTick)
            invalidate()
        }

    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0x1B, 0x2A, 0x2F) }
    private val smile = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink.color
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val oval = RectF()
    private var eyesClosed = false
    private var mouthOpen = 0f

    private val blink = object : Runnable {
        override fun run() {
            eyesClosed = !eyesClosed
            invalidate()
            postDelayed(this, if (eyesClosed) BLINK_MS else Random.nextLong(2_500L, 5_000L))
        }
    }
    private val mouthTick = object : Runnable {
        override fun run() {
            mouthOpen = if (mouthOpen > 0.6f) 0.3f else 1f
            invalidate()
            postDelayed(this, MOUTH_MS)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        postDelayed(blink, 3_000L)
        if (talking) post(mouthTick)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(blink)
        removeCallbacks(mouthTick)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val w = (width - paddingLeft - paddingRight).toFloat()
        val h = (height - paddingTop - paddingBottom).toFloat()
        val unit = min(w / 5f, h / 2.4f)
        val cx = paddingLeft + w / 2f
        val cy = paddingTop + h / 2f

        val eyeW = unit * 0.5f
        val eyeH = if (eyesClosed) unit * 0.08f else unit * 0.75f
        val eyeY = cy - unit * 0.4f
        for (side in listOf(-1f, 1f)) {
            val ex = cx + side * unit * 1.1f
            oval.set(ex - eyeW / 2f, eyeY - eyeH / 2f, ex + eyeW / 2f, eyeY + eyeH / 2f)
            canvas.drawOval(oval, ink)
        }

        val mouthY = cy + unit * 0.55f
        if (talking) {
            val mh = unit * 0.45f * mouthOpen
            oval.set(cx - unit * 0.4f, mouthY - mh / 2f, cx + unit * 0.4f, mouthY + mh / 2f)
            canvas.drawOval(oval, ink)
        } else {
            smile.strokeWidth = unit * 0.12f
            oval.set(cx - unit * 0.6f, mouthY - unit * 0.5f, cx + unit * 0.6f, mouthY + unit * 0.2f)
            canvas.drawArc(oval, 25f, 130f, false, smile)
        }
    }

    private companion object {
        const val BLINK_MS = 140L
        const val MOUTH_MS = 150L
    }
}
