package kr.hylink.temirobot

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * Temi 얼굴: 검은 바탕에 민트색 눈·입. 표정은 Temi가 하는 말 속 낱말, 화면, 터치로 바뀐다.
 * 모양은 800x450 좌표로 그리고, 얼굴이 있는 가운데 틀(FRAME_W x FRAME_H)을 뷰에 맞춰 키운다
 * (팀 표정 기획의 16가지 + 두리번·말하기). 색종이처럼 틀 밖으로 나가는 것은 뷰 가장자리에서 잘린다.
 */
class FaceView(context: Context) : View(context) {

    enum class Mood(
        val eyes: Eyes,
        val mouth: Mouth,
        val brows: Brows? = null,
        val extra: Extra? = null,
        val motion: Motion? = null,
        val blink: Boolean = false,
        val lookX: Float = 0f,
        val lookY: Float = 0f,
        val tilt: Float = 0f,
    ) {
        IDLE(Eyes.OPEN, Mouth.SMILE, blink = true),
        LOOKAROUND(Eyes.OPEN, Mouth.SMILE, blink = true, lookX = 26f, lookY = -6f),
        SLEEPY(Eyes.HALF, Mouth.SMALL, extra = Extra.ZZZ),
        TICKLE(Eyes.CLOSED, Mouth.BIG, extra = Extra.BLUSH, motion = Motion.SHAKE),
        DIZZY(Eyes.SPIRAL, Mouth.WAVY, motion = Motion.SHAKE),
        SURPRISED(Eyes.BIG, Mouth.O, brows = Brows.UP, motion = Motion.BOUNCE),
        HAPPY(Eyes.SMILE, Mouth.BIG, extra = Extra.BLUSH, motion = Motion.BOUNCE),
        LISTENING(Eyes.OPEN, Mouth.SMALL, extra = Extra.WAVE, blink = true, lookX = 22f),
        THINKING(Eyes.UP, Mouth.SIDE, extra = Extra.DOTS, lookX = -10f),
        CHEER(Eyes.WINK, Mouth.GRIN, extra = Extra.SPARKLE, motion = Motion.BOUNCE),
        RETRY(Eyes.OPEN, Mouth.SMILE, brows = Brows.TILT, blink = true, tilt = -7f),
        WORRIED(Eyes.OPEN, Mouth.FROWN, brows = Brows.WORRIED, extra = Extra.SWEAT, blink = true),
        SORRY(Eyes.HALF, Mouth.FROWN, brows = Brows.SORRY, lookY = 10f),
        FOCUS(Eyes.FOCUS, Mouth.FLAT, brows = Brows.FOCUS),
        CELEBRATE(Eyes.STAR, Mouth.BIG, extra = Extra.CONFETTI, motion = Motion.BOUNCE),
        PROUD(Eyes.SMILE, Mouth.GRIN, extra = Extra.SPARKLE, motion = Motion.BOUNCE),
        CALL(Eyes.HEART, Mouth.BIG, extra = Extra.RING, motion = Motion.BOUNCE),
    }

    enum class Eyes { OPEN, BIG, UP, HALF, CLOSED, SMILE, WINK, SPIRAL, FOCUS, STAR, HEART }
    enum class Mouth { SMILE, BIG, SMALL, FLAT, O, FROWN, WAVY, SIDE, GRIN }
    enum class Brows { WORRIED, SORRY, UP, FOCUS, TILT }
    enum class Extra { ZZZ, DOTS, WAVE, SWEAT, SPARKLE, CONFETTI, BLUSH, RING }
    enum class Motion { SHAKE, BOUNCE }

    /** 눈·입 색(다크 모드는 민트, 라이트 모드는 검정). */
    var ink: Int = MINT
        set(value) {
            field = value
            fill.color = value
            stroke.color = value
            letters.color = value
            invalidate()
        }

    private var base = Mood.IDLE
    private var mood = Mood.IDLE
    private var talking = false
    private var spokenMood: Mood? = null
    private var listenAfter = false
    private var changedAt = 0L
    private var lastActive = SystemClock.uptimeMillis()
    private var lookSide = 1f
    private val taps = ArrayDeque<Long>()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = MINT }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MINT
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val tint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val letters = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MINT
        textSize = 34f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val oval = RectF()
    private val path = Path()

    private val revert = Runnable { show(base) }
    private val greet = Runnable { if (talking) show(Mood.HAPPY) }
    private val frame = object : Runnable {
        override fun run() {
            invalidate()
            postDelayed(this, FRAME_MS)
        }
    }
    private val ambient = object : Runnable {
        override fun run() {
            if (!talking && base == Mood.IDLE && mood == Mood.IDLE) {
                if (SystemClock.uptimeMillis() - lastActive > SLEEP_MS) show(Mood.SLEEPY)
                else if (Random.nextFloat() < 0.35f) {
                    lookSide = if (Random.nextBoolean()) 1f else -1f
                    flash(Mood.LOOKAROUND, 1_400L)
                }
            }
            postDelayed(this, AMBIENT_MS)
        }
    }

    /** 화면이 바뀔 때 그 화면의 기본 표정(대기·걷기는 IDLE, 두더지 안내는 FOCUS, 영상통화는 CALL). */
    fun screen(next: Mood) {
        lastActive = SystemClock.uptimeMillis()
        base = next
        if (talking) return
        removeCallbacks(revert)
        show(next)
    }

    /** Temi가 문장을 말하기 시작하면 그 문장, 끝나면 null. ask면 말이 끝난 뒤 듣는 표정으로 기다린다. */
    fun saying(text: String?, ask: Boolean) {
        lastActive = SystemClock.uptimeMillis()
        removeCallbacks(revert)
        removeCallbacks(greet)
        if (text == null) {
            if (!talking) return
            talking = false
            val next = if (listenAfter) Mood.LISTENING else spokenMood
            if (next == null) show(base)
            else flash(next, if (next == Mood.LISTENING) LISTEN_MS else HOLD_MS)
            return
        }
        talking = true
        spokenMood = moodOf(text)
        listenAfter = ask || LISTEN_WORDS.containsMatchIn(text)
        if (spokenMood == Mood.HAPPY && (base == Mood.IDLE || mood == Mood.SLEEPY)) {
            show(Mood.SURPRISED)
            postDelayed(greet, 700L)
        } else {
            show(spokenMood ?: base)
        }
    }

    /** 어르신 말을 받아 적었을 때(Temi 내장 인식). */
    fun heard() {
        if (!talking) flash(Mood.THINKING, 2_500L)
    }

    /** 시험·시연용: 표정 하나를 잠깐 보여 준다. */
    fun pose(next: Mood) = flash(next, HOLD_MS)

    private fun flash(next: Mood, ms: Long) {
        removeCallbacks(revert)
        show(next)
        postDelayed(revert, ms)
    }

    private fun show(next: Mood) {
        if (mood != next) {
            mood = next
            changedAt = SystemClock.uptimeMillis()
        }
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_DOWN) return true
        performClick()
        if (talking || base != Mood.IDLE || mood == Mood.LISTENING) return true
        val now = SystemClock.uptimeMillis()
        lastActive = now
        while (taps.isNotEmpty() && now - taps.first() > 2_000L) taps.removeFirst()
        taps.addLast(now)
        if (taps.size >= 5) {
            taps.clear()
            flash(Mood.DIZZY, 2_200L)
        } else if (mood != Mood.DIZZY) {
            flash(Mood.TICKLE, 1_400L)
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post(frame)
        postDelayed(ambient, AMBIENT_MS)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frame)
        removeCallbacks(ambient)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val t = SystemClock.uptimeMillis()
        val w = (width - paddingLeft - paddingRight).toFloat()
        val h = (height - paddingTop - paddingBottom).toFloat()
        val s = min(w / FRAME_W, h / FRAME_H)
        canvas.save()
        canvas.translate(paddingLeft + w / 2f - 400f * s, paddingTop + h / 2f - FRAME_CY * s)
        canvas.scale(s, s)

        canvas.save()
        canvas.rotate(mood.tilt, 400f, 225f)
        when (mood.motion) {
            Motion.SHAKE -> canvas.rotate(-4f * sin(2f * PI.toFloat() * phase(t, 0L, 500L)), 400f, 250f)
            Motion.BOUNCE -> {
                val p = (t - changedAt) / 600f
                if (p < 1f) {
                    val k = if (p < 0.4f) p / 0.4f else 1f - (p - 0.4f) / 0.6f
                    canvas.translate(0f, -14f * k)
                    canvas.scale(1f + 0.04f * k, 1f + 0.04f * k, 400f, 340f)
                }
            }
            null -> Unit
        }
        val dx = mood.lookX * (if (mood == Mood.LOOKAROUND) lookSide else 1f)
        drawEyes(canvas, mood.eyes, dx, mood.lookY, t)
        mood.brows?.let { drawBrows(canvas, it) }
        if (talking) drawTalk(canvas, t) else drawMouth(canvas, mood.mouth)
        canvas.restore()

        mood.extra?.let { drawExtra(canvas, it, t) }
        canvas.restore()
    }

    private fun drawEyes(c: Canvas, eyes: Eyes, dx: Float, dy: Float, t: Long) {
        val open = if (mood.blink) blinkScale(t) else 1f
        for (x0 in listOf(EYE_LEFT, EYE_RIGHT)) {
            val x = x0 + dx
            val y = EYE_Y + dy
            when (eyes) {
                Eyes.OPEN -> ellipse(c, x, y, 46f, 60f * open)
                Eyes.BIG -> ellipse(c, x, y, 56f, 74f * open)
                Eyes.UP -> ellipse(c, x, y - 14f, 42f, 54f * open)
                Eyes.HALF -> {
                    path.reset()
                    path.moveTo(x - 48f, y + 5f)
                    path.quadTo(x, y + 40f, x + 48f, y + 5f)
                    path.close()
                    c.drawPath(path, fill)
                }
                Eyes.CLOSED -> quad(c, x - 44f, y + 10f, x, y + 26f, x + 44f, y + 10f, 12f)
                Eyes.SMILE -> quad(c, x - 46f, y + 14f, x, y - 40f, x + 46f, y + 14f, 14f)
                Eyes.WINK ->
                    if (x0 == EYE_LEFT) ellipse(c, x, y, 46f, 60f)
                    else quad(c, x - 46f, y + 14f, x, y - 40f, x + 46f, y + 14f, 14f)
                Eyes.SPIRAL -> spiral(c, x, y, t)
                Eyes.FOCUS -> {
                    oval.set(x - 46f, y - 26f, x + 46f, y + 26f)
                    c.drawRoundRect(oval, 26f, 26f, fill)
                }
                Eyes.STAR -> twinkle(c, x, y, t, 0L) { star(c, x, y, 58f, 24f, fill) }
                Eyes.HEART -> twinkle(c, x, y, t, 0L) { heart(c, x, y) }
            }
        }
    }

    private fun drawBrows(c: Canvas, brows: Brows) {
        when (brows) {
            Brows.WORRIED -> {
                line(c, 250f, 98f, 340f, 80f, 10f)
                line(c, 550f, 98f, 460f, 80f, 10f)
            }
            Brows.SORRY -> {
                line(c, 250f, 90f, 340f, 104f, 10f)
                line(c, 550f, 90f, 460f, 104f, 10f)
            }
            Brows.UP -> {
                quad(c, 256f, 78f, 300f, 58f, 344f, 78f, 10f)
                quad(c, 456f, 78f, 500f, 58f, 544f, 78f, 10f)
            }
            Brows.FOCUS -> {
                line(c, 250f, 128f, 344f, 142f, 10f)
                line(c, 550f, 128f, 456f, 142f, 10f)
            }
            Brows.TILT -> quad(c, 256f, 94f, 300f, 80f, 344f, 94f, 10f)
        }
    }

    private fun drawMouth(c: Canvas, mouth: Mouth) {
        when (mouth) {
            Mouth.SMILE -> quad(c, 345f, 312f, 400f, 342f, 455f, 312f, 12f)
            Mouth.BIG -> {
                path.reset()
                path.moveTo(330f, 300f)
                path.quadTo(400f, 390f, 470f, 300f)
                path.close()
                c.drawPath(path, fill)
            }
            Mouth.SMALL -> quad(c, 375f, 318f, 400f, 330f, 425f, 318f, 10f)
            Mouth.FLAT -> line(c, 370f, 322f, 430f, 322f, 10f)
            Mouth.O -> ellipse(c, 400f, 325f, 22f, 28f)
            Mouth.FROWN -> quad(c, 355f, 332f, 400f, 304f, 445f, 332f, 12f)
            Mouth.WAVY -> {
                path.reset()
                path.moveTo(350f, 322f)
                path.quadTo(365f, 308f, 380f, 322f)
                path.quadTo(395f, 336f, 410f, 322f)
                path.quadTo(425f, 308f, 440f, 322f)
                path.quadTo(455f, 336f, 455f, 318f)
                stroke.strokeWidth = 10f
                c.drawPath(path, stroke)
            }
            Mouth.SIDE -> quad(c, 380f, 320f, 420f, 334f, 450f, 312f, 10f)
            Mouth.GRIN -> {
                path.reset()
                path.moveTo(335f, 305f)
                path.quadTo(400f, 360f, 465f, 305f)
                path.quadTo(400f, 330f, 335f, 305f)
                path.close()
                c.drawPath(path, fill)
            }
        }
    }

    private fun drawTalk(c: Canvas, t: Long) {
        val p = phase(t, 0L, 440L)
        val open = if (p < 0.5f) p * 2f else 2f - p * 2f
        ellipse(c, 400f, 320f, 32f, 20f * (0.35f + 0.8f * open))
    }

    private fun drawExtra(c: Canvas, extra: Extra, t: Long) {
        when (extra) {
            Extra.ZZZ -> listOf(Triple("z", 560f, 110f), Triple("Z", 590f, 80f), Triple("Z", 620f, 50f))
                .forEachIndexed { i, (s, x, y) ->
                    val p = phase(t, i * 800L, 2_400L)
                    letters.alpha = floatAlpha(p)
                    c.drawText(s, x + 30f * p, y - 60f * p, letters)
                }
            Extra.DOTS -> listOf(Triple(560f, 80f, 10f), Triple(595f, 70f, 12f), Triple(635f, 56f, 14f))
                .forEachIndexed { i, (x, y, r) ->
                    fill.alpha = (255 * (0.2f + 0.8f * pulse(phase(t, i * 200L, 1_200L)))).toInt()
                    c.drawCircle(x, y, r, fill)
                    fill.alpha = 255
                }
            Extra.WAVE -> for (i in 0 until 5) {
                val half = 35f * (0.3f + 0.7f * pulse(phase(t, i * 120L, 800L)))
                val x = 610f + i * 18f
                oval.set(x, 195f - half, x + 10f, 195f + half)
                c.drawRoundRect(oval, 5f, 5f, fill)
            }
            Extra.SWEAT -> {
                val p = phase(t, 0L, 2_400L)
                tint.color = SWEAT
                tint.alpha = floatAlpha(p)
                c.save()
                c.translate(30f * p, -60f * p)
                path.reset()
                path.moveTo(560f, 102f)
                path.cubicTo(565f, 116f, 573f, 129f, 573f, 144f)
                path.cubicTo(573f, 152f, 567f, 158f, 560f, 158f)
                path.cubicTo(553f, 158f, 547f, 152f, 547f, 144f)
                path.cubicTo(547f, 129f, 555f, 116f, 560f, 102f)
                path.close()
                c.drawPath(path, tint)
                c.restore()
            }
            Extra.SPARKLE -> {
                twinkle(c, 160f, 90f, t, 0L) { star(c, 160f, 90f, 26f, 10f, fill) }
                twinkle(c, 650f, 340f, t, 300L) { star(c, 650f, 340f, 22f, 9f, fill) }
                twinkle(c, 660f, 80f, t, 600L) { star(c, 660f, 80f, 16f, 6f, fill) }
            }
            Extra.CONFETTI -> for (i in 0 until 22) {
                val p = phase(t, CONFETTI_DELAY[i], 1_800L)
                val x = 20f + i * 36f
                val y = -60f + 500f * p
                tint.color = CONFETTI[i % CONFETTI.size]
                c.save()
                c.rotate(540f * p, x + 6f, y + 9f)
                oval.set(x, y, x + 12f, y + 18f)
                c.drawRoundRect(oval, 3f, 3f, tint)
                c.restore()
            }
            Extra.BLUSH -> {
                tint.color = BLUSH
                tint.alpha = 140
                oval.set(191f, 254f, 259f, 286f)
                c.drawOval(oval, tint)
                oval.set(541f, 254f, 609f, 286f)
                c.drawOval(oval, tint)
            }
            Extra.RING -> {
                quad(c, 610f, 120f, 634f, 90f, 658f, 120f, 8f)
                quad(c, 600f, 100f, 634f, 50f, 668f, 100f, 8f)
            }
        }
    }

    private fun ellipse(c: Canvas, cx: Float, cy: Float, rx: Float, ry: Float) {
        oval.set(cx - rx, cy - ry, cx + rx, cy + ry)
        c.drawOval(oval, fill)
    }

    private fun line(c: Canvas, x0: Float, y0: Float, x1: Float, y1: Float, width: Float) {
        stroke.strokeWidth = width
        c.drawLine(x0, y0, x1, y1, stroke)
    }

    private fun quad(c: Canvas, x0: Float, y0: Float, cx: Float, cy: Float, x1: Float, y1: Float, width: Float) {
        path.reset()
        path.moveTo(x0, y0)
        path.quadTo(cx, cy, x1, y1)
        stroke.strokeWidth = width
        c.drawPath(path, stroke)
    }

    private fun spiral(c: Canvas, x: Float, y: Float, t: Long) {
        c.save()
        c.rotate(360f * phase(t, 0L, 1_000L), x, y)
        path.reset()
        val turns = 4f * PI.toFloat()
        var a = 0f
        while (a <= turns) {
            val r = 6f + 28f * a / turns
            val px = x + r * cos(a)
            val py = y + r * sin(a)
            if (a == 0f) path.moveTo(px, py) else path.lineTo(px, py)
            a += 0.2f
        }
        stroke.strokeWidth = 8f
        c.drawPath(path, stroke)
        c.restore()
    }

    private fun star(c: Canvas, x: Float, y: Float, outer: Float, inner: Float, paint: Paint) {
        path.reset()
        for (i in 0 until 10) {
            val r = if (i % 2 == 0) outer else inner
            val a = PI.toFloat() / 5f * i - PI.toFloat() / 2f
            if (i == 0) path.moveTo(x + r * cos(a), y + r * sin(a)) else path.lineTo(x + r * cos(a), y + r * sin(a))
        }
        path.close()
        c.drawPath(path, paint)
    }

    private fun heart(c: Canvas, x: Float, y: Float) {
        path.reset()
        path.moveTo(x, y + 40f)
        path.cubicTo(x - 70f, y - 10f, x - 30f, y - 60f, x, y - 24f)
        path.cubicTo(x + 30f, y - 60f, x + 70f, y - 10f, x, y + 40f)
        path.close()
        c.drawPath(path, fill)
    }

    private inline fun twinkle(c: Canvas, x: Float, y: Float, t: Long, delay: Long, draw: () -> Unit) {
        val k = pulse(phase(t, delay, 1_000L))
        val scale = 0.5f + 0.6f * k
        c.save()
        c.scale(scale, scale, x, y)
        fill.alpha = (255 * (0.4f + 0.6f * k)).toInt()
        draw()
        fill.alpha = 255
        c.restore()
    }

    private fun blinkScale(t: Long): Float {
        val p = phase(t, 0L, 4_500L)
        return when {
            p < 0.93f -> 1f
            p < 0.96f -> 1f - (p - 0.93f) / 0.03f * 0.92f
            else -> 0.08f + (p - 0.96f) / 0.04f * 0.92f
        }
    }

    private fun phase(t: Long, delay: Long, period: Long) = (t - delay).mod(period) / period.toFloat()

    private fun pulse(p: Float) = 0.5f - 0.5f * cos(2f * PI.toFloat() * p)

    private fun floatAlpha(p: Float) = (255 * (if (p < 0.3f) p / 0.3f else 1f - (p - 0.3f) / 0.7f)).toInt()

    companion object {
        val MINT = Color.rgb(0xA3, 0xE2, 0xCC)
        private val SWEAT = Color.rgb(0x7F, 0xC8, 0xF8)
        private val BLUSH = Color.rgb(0xF0, 0x8A, 0x7E)
        private val CONFETTI = intArrayOf(
            MINT, Color.rgb(0xF6, 0xC4, 0x53), BLUSH, Color.rgb(0x8A, 0xB4, 0xF8), Color.rgb(0xC7, 0xA3, 0xF5),
        )
        private val CONFETTI_DELAY = LongArray(22) { Random(it * 31 + 7).nextLong(1_800L) }
        private const val FRAME_W = 560f
        private const val FRAME_H = 360f
        private const val FRAME_CY = 210f
        private const val EYE_LEFT = 300f
        private const val EYE_RIGHT = 500f
        private const val EYE_Y = 190f
        private const val FRAME_MS = 33L
        private const val AMBIENT_MS = 5_000L
        private const val SLEEP_MS = 60_000L
        private const val HOLD_MS = 4_000L
        private const val LISTEN_MS = 60_000L

        /** 말 속 낱말 → 표정. 앞에 있는 것이 먼저다. 서버 문구가 바뀌면 여기만 고친다. */
        private val MOODS = listOf(
            Regex("아프|통증|괜찮으세요|어디가") to Mood.WORRIED,
            Regex("미안|죄송|못했|가지 못|실패|안 돼") to Mood.SORRY,
            Regex("확인하고 있어요|잠시만") to Mood.THINKING,
            Regex("다시|한 번 더|한번 더") to Mood.RETRY,
            Regex("수고|마쳤|끝났|고생") to Mood.PROUD,
            Regex("잘하|좋아요|훌륭|최고|대단") to Mood.CHEER,
            Regex("점수|기록|성공") to Mood.CELEBRATE,
            Regex("안녕|반가|오셨") to Mood.HAPPY,
        )
        private val LISTEN_WORDS = Regex("출발하세요|시작하세요")

        fun moodOf(text: String): Mood? = MOODS.firstOrNull { it.first.containsMatchIn(text) }?.second
    }
}
