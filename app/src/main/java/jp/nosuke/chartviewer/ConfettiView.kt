package jp.nosuke.chartviewer

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/**
 * 記録したときの演出（紙吹雪＋スタンプ＋ひとこと）。音は出さない。
 * 画面全体に重ねる透明なビューで、タッチは素通しする。
 */
class ConfettiView(context: Context) : View(context) {

    private class P(
        var x: Float, var y: Float, var vx: Float, var vy: Float,
        var rot: Float, val vr: Float, val color: Int, val w: Float, val h: Float, val shape: Int,
    )

    private val density = resources.displayMetrics.density
    private val parts = ArrayList<P>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stampPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
        color = Color.WHITE
        setShadowLayer(6 * density, 0f, 2 * density, 0xAA000000.toInt())
    }
    private val subPaint = Paint(captionPaint).apply { textSize = 18 * density }

    private var stamp = ""
    private var caption = ""
    private var sub = ""
    private var stampX = 0f
    private var stampY = 0f
    private var t = 0f
    private var lastFrame = 0L
    private var shake = false
    private var anim: ValueAnimator? = null

    private val bright = intArrayOf(
        0xFFFF3B5C.toInt(), 0xFFFFC21A.toInt(), 0xFF2ED47A.toInt(), 0xFF2F80FF.toInt(),
        0xFFB15CFF.toInt(), 0xFFFF7A1A.toInt(), 0xFF19D3F0.toInt(), 0xFFFF5CC8.toInt(),
    )

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * @param mark ⭕ / 🔺 / ❌
     * @param ox, oy 紙吹雪の出どころ（この View 内の座標）。負なら画面中央下
     * @param todayOk 今日の ⭕ の数（⭕ のときの表示用）
     */
    fun play(mark: String, ox: Float, oy: Float, todayOk: Int) {
        if (width == 0 || height == 0) return
        // 先に前の演出を止める。止めたときの終了処理が新しい演出を消さないよう、anim を外してから cancel する
        val old = anim
        anim = null
        old?.cancel()
        val x0 = if (ox < 0) width / 2f else ox
        val y0 = if (oy < 0) height * 0.75f else oy
        parts.clear()
        val (count, power) = when (mark) {
            "⭕" -> 160 to 1.0f
            "🔺" -> 70 to 0.75f
            else -> 0 to 0f
        }
        repeat(count) { spawnBurst(x0, y0, power) }
        if (mark == "⭕") {
            // 画面上からも降らせる
            repeat(90) { spawnRain() }
        }
        if (mark == "❌") {
            // ❌ は控えめ。青い粒がふわっと上がるだけ
            repeat(24) { spawnBubble(x0, y0) }
        }
        stamp = mark
        stampX = width / 2f
        stampY = height * 0.42f
        shake = mark == "❌"
        val pick = { list: List<String> -> list[Random.nextInt(list.size)] }
        caption = when (mark) {
            "⭕" -> pick(listOf("すごい！", "天才！", "完璧！", "その調子！", "さすが！", "神！", "やったね！"))
            "🔺" -> pick(listOf("おしい！", "あと少し！", "いい線いってる！", "ほぼ正解！"))
            else -> pick(listOf("ドンマイ！", "次は解ける！", "伸びしろ！", "ここで覚えれば勝ち！"))
        }
        sub = when (mark) {
            "⭕" -> if (todayOk >= 2) "今日 ${todayOk} 個目の ⭕" else "今日はじめての ⭕"
            "🔺" -> "3日後にもう一度"
            else -> "明日の復習リストに入れたよ"
        }
        captionPaint.textSize = 30 * density
        stampPaint.textSize = 120 * density

        t = 0f
        lastFrame = System.nanoTime()
        val a = ValueAnimator.ofFloat(0f, 1f)
        anim = a
        a.apply {
            duration = if (mark == "⭕") 2200 else 1600
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                val now = System.nanoTime()
                val dt = min((now - lastFrame) / 1e9f, 0.05f)
                lastFrame = now
                t = va.animatedValue as Float
                step(dt)
                invalidate()
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (animation !== anim) return // 次の演出に置き換わった古いアニメーション
                    anim = null
                    parts.clear(); stamp = ""; invalidate()
                }
            })
            start()
        }
    }

    private fun spawnBurst(x: Float, y: Float, power: Float) {
        val ang = Math.toRadians(-90.0 + Random.nextDouble(-55.0, 55.0))
        val speed = (Random.nextFloat() * 900 + 700) * density * power
        parts += P(
            x, y, (cos(ang) * speed).toFloat(), (sin(ang) * speed).toFloat(),
            Random.nextFloat() * 360, Random.nextFloat() * 720 - 360,
            bright[Random.nextInt(bright.size)],
            (Random.nextFloat() * 6 + 6) * density, (Random.nextFloat() * 8 + 8) * density,
            Random.nextInt(3),
        )
    }

    private fun spawnRain() {
        parts += P(
            Random.nextFloat() * width, -Random.nextFloat() * height * 0.4f,
            (Random.nextFloat() - 0.5f) * 120 * density, Random.nextFloat() * 200 * density,
            Random.nextFloat() * 360, Random.nextFloat() * 540 - 270,
            bright[Random.nextInt(bright.size)],
            (Random.nextFloat() * 5 + 5) * density, (Random.nextFloat() * 7 + 7) * density,
            Random.nextInt(3),
        )
    }

    private fun spawnBubble(x: Float, y: Float) {
        parts += P(
            x + (Random.nextFloat() - 0.5f) * 160 * density, y,
            (Random.nextFloat() - 0.5f) * 80 * density, -(Random.nextFloat() * 300 + 200) * density,
            0f, 0f, 0x992F80FF.toInt(), (Random.nextFloat() * 6 + 5) * density, 0f, 1,
        )
    }

    private fun step(dt: Float) {
        val g = 1500 * density
        for (p in parts) {
            if (p.color == 0x992F80FF.toInt()) {
                p.vy += 60 * density * dt // 泡はゆっくり減速
            } else {
                p.vy += g * dt
                p.vx *= (1 - 1.2f * dt)
                p.vy = min(p.vy, 900 * density)
            }
            p.x += p.vx * dt
            p.y += p.vy * dt
            p.rot += p.vr * dt
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (stamp.isEmpty() && parts.isEmpty()) return
        val fade = if (t > 0.75f) max(0f, 1 - (t - 0.75f) / 0.25f) else 1f

        for (p in parts) {
            paint.color = p.color
            paint.alpha = (Color.alpha(p.color) * fade).toInt()
            canvas.save()
            canvas.translate(p.x, p.y)
            canvas.rotate(p.rot)
            when (p.shape) {
                0 -> canvas.drawRect(-p.w / 2, -p.h / 2, p.w / 2, p.h / 2, paint)
                1 -> canvas.drawCircle(0f, 0f, p.w / 2, paint)
                else -> {
                    // 細長いリボン
                    canvas.drawRect(-p.w / 4, -p.h, p.w / 4, p.h, paint)
                }
            }
            canvas.restore()
        }

        if (stamp.isNotEmpty()) {
            // ポンと大きくなって少し戻る（オーバーシュート）
            val pop = when {
                t < 0.12f -> t / 0.12f * 1.35f
                t < 0.22f -> 1.35f - (t - 0.12f) / 0.10f * 0.35f
                else -> 1f
            }
            val dx = if (shake && t < 0.3f) sin(t * 80).toFloat() * 10 * density * (1 - t / 0.3f) else 0f
            canvas.save()
            canvas.translate(stampX + dx, stampY)
            canvas.scale(pop, pop)
            stampPaint.alpha = (255 * fade).toInt()
            canvas.drawText(stamp, 0f, stampPaint.textSize * 0.35f, stampPaint)
            canvas.restore()
            if (t > 0.1f) {
                captionPaint.alpha = (255 * fade).toInt()
                subPaint.alpha = (255 * fade).toInt()
                canvas.drawText(caption, stampX, stampY + 110 * density, captionPaint)
                canvas.drawText(sub, stampX, stampY + 140 * density, subPaint)
            }
        }
    }
}
