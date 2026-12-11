package jp.nosuke.chartviewer

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View

/**
 * §7-1 書き込みレイヤー。WebView の上に重ねる透明キャンバス。
 * editing=false のときはタッチを素通しし、書いた線の表示だけを行う。
 * 線は 0..1 に正規化した座標で持つ（回転・画面サイズが変わっても比率で追従）。
 */
class DrawingView(context: Context) : View(context) {

    var editing = false
        set(v) { field = v; invalidate() }
    var eraser = false
    var penColor = Color.RED
    var penWidthDp = 3f
    /** true ならスタイラスの入力だけを線にする（手のひらの誤タッチ防止） */
    var stylusOnly = false

    var strokes: MutableList<Stroke> = mutableListOf()
        set(v) { field = v; invalidate() }

    var onChanged: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val current = ArrayList<Float>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val undoStack = ArrayList<List<Stroke>>()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (editing) canvas.drawColor(0x08000000)
        strokes.forEach { drawStroke(canvas, it.points, it.color, it.widthDp) }
        if (current.size >= 2) drawStroke(canvas, current.toFloatArray(), penColor, penWidthDp)
    }

    private fun drawStroke(canvas: Canvas, pts: FloatArray, color: Int, widthDp: Float) {
        if (pts.size < 2) return
        val w = width.toFloat(); val h = height.toFloat()
        paint.color = color
        paint.strokeWidth = widthDp * density
        if (pts.size == 2) {
            paint.style = Paint.Style.FILL
            canvas.drawCircle(pts[0] * w, pts[1] * h, paint.strokeWidth / 2, paint)
            paint.style = Paint.Style.STROKE
            return
        }
        val path = Path()
        path.moveTo(pts[0] * w, pts[1] * h)
        var i = 2
        while (i + 1 < pts.size) { path.lineTo(pts[i] * w, pts[i + 1] * h); i += 2 }
        canvas.drawPath(path, paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!editing || width == 0 || height == 0) return false
        if (stylusOnly && e.getToolType(0) != MotionEvent.TOOL_TYPE_STYLUS) return true
        val w = width.toFloat(); val h = height.toFloat()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (eraser) { eraseAt(e.x, e.y); return true }
                current.clear(); current += e.x / w; current += e.y / h
            }
            MotionEvent.ACTION_MOVE -> {
                if (eraser) { eraseAt(e.x, e.y); return true }
                for (i in 0 until e.historySize) {
                    current += e.getHistoricalX(i) / w; current += e.getHistoricalY(i) / h
                }
                current += e.x / w; current += e.y / h
            }
            MotionEvent.ACTION_UP -> {
                if (!eraser && current.isNotEmpty()) {
                    pushUndo()
                    strokes = (strokes + Stroke(penColor, penWidthDp, current.toFloatArray())).toMutableList()
                    current.clear()
                    onChanged?.invoke()
                }
            }
            MotionEvent.ACTION_CANCEL -> current.clear()
        }
        invalidate()
        return true
    }

    private fun eraseAt(x: Float, y: Float) {
        val r = 16 * density
        val w = width.toFloat(); val h = height.toFloat()
        val hit = strokes.filter { s ->
            var i = 0; var found = false
            while (i + 1 < s.points.size && !found) {
                val dx = s.points[i] * w - x; val dy = s.points[i + 1] * h - y
                if (dx * dx + dy * dy < r * r) found = true
                i += 2
            }
            found
        }
        if (hit.isNotEmpty()) {
            pushUndo()
            strokes = strokes.filter { it !in hit }.toMutableList()
            onChanged?.invoke()
        }
    }

    private fun pushUndo() {
        undoStack += strokes.toList()
        if (undoStack.size > 50) undoStack.removeAt(0)
    }

    fun undo() {
        if (undoStack.isEmpty()) return
        strokes = undoStack.removeAt(undoStack.size - 1).toMutableList()
        onChanged?.invoke()
    }

    fun clearAll() {
        if (strokes.isEmpty()) return
        pushUndo()
        strokes = mutableListOf()
        onChanged?.invoke()
    }

    /** ページが変わったら undo 履歴は捨てる */
    fun resetHistory() = undoStack.clear()
}
