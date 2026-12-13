package com.sculptdroid.alex

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Лаунчер в стиле Genode Sculpt OS, целиком нарисованный на Canvas:
 * тёмно-синий фон с сеткой, полупрозрачные "окна" с параллаксом,
 * вкладки сверху и список приложений в виде дерева узлов.
 */
@SuppressLint("ClickableViewAccessibility")
class SculptView(context: Context) : View(context) {

    private class App(val label: String, val pkg: String, val intent: Intent, val installed: Long)

    private class Node(val app: App, val depth: Int, val parent: Int) {
        var x = 0f
        var y = 0f
        var w = 0f
        var h = 0f
        var text = ""
    }

    // ---------- единицы ----------
    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density
    private fun sp(v: Float) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    // ---------- состояние ----------
    private var apps: List<App> = emptyList()
    private var nodes: List<Node> = emptyList()
    private var tab = 1                 // 0 = Files (новые сверху), 1 = Components (по алфавиту)
    private var showInspect = false
    private var infoLines: List<String> = emptyList()
    private var scroll = 0f
    private var topInset = 0f
    private var bottomInset = 0f
    private var pressedNode = -1
    private var pressedTab = -1

    private val tabNames = arrayOf("Files", "Components", "Inspect", "System")
    private val tabRects = Array(4) { RectF() }

    // ---------- размеры ----------
    private val rowH get() = dp(52f)
    private val nodeH get() = dp(34f)
    private val indent get() = dp(34f)
    private val nodePad get() = dp(14f)
    private val topPad get() = topInset + dp(80f)
    private val contentHeight get() = topPad + nodes.size * rowH + bottomInset + dp(48f)
    private fun maxScroll() = max(0f, contentHeight - height)

    // ---------- краски ----------
    private val bgPaint = Paint()
    private val scrimPaint = Paint()
    private val gridPaint = Paint().apply {
        color = Color.argb(22, 255, 255, 255)
        strokeWidth = 1f
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(215, 225, 225, 225)
        strokeWidth = dp(1.6f)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val nodeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(15f)
        color = Color.rgb(24, 24, 24)
    }
    private val tabText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(13f)
        color = Color.rgb(24, 24, 24)
    }
    private val mono = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = sp(12f)
        color = Color.argb(235, 220, 230, 245)
    }
    private val ghostTitle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = sp(10f)
        color = Color.argb(110, 220, 230, 245)
    }
    private val watermark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(34f)
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        color = Color.argb(45, 255, 255, 255)
        textAlign = Paint.Align.RIGHT
    }

    // ---------- прокрутка ----------
    private val scroller = OverScroller(context)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val maxFling = ViewConfiguration.get(context).scaledMaximumFlingVelocity
    private var tracker: VelocityTracker? = null
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var moved = false
    private var longPressed = false
    private val handler = Handler(Looper.getMainLooper())

    private val longPress = Runnable {
        if (pressedNode in nodes.indices && !moved) {
            longPressed = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            openAppInfo(nodes[pressedNode].app)
            pressedNode = -1
            invalidate()
        }
    }

    init {
        @Suppress("DEPRECATION")
        setOnApplyWindowInsetsListener { _, insets ->
            topInset = insets.systemWindowInsetTop.toFloat()
            bottomInset = insets.systemWindowInsetBottom.toFloat()
            updateScrim()
            layoutTabs()
            rebuild()
            invalidate()
            insets
        }
    }

    // ============================================================
    //  Загрузка приложений
    // ============================================================

    fun reload() {
        Thread {
            val pm = context.packageManager
            val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val out = pm.queryIntentActivities(query, 0)
                .filter { it.activityInfo.packageName != context.packageName }
                .map { ri ->
                    val pkg = ri.activityInfo.packageName
                    val installed = try {
                        pm.getPackageInfo(pkg, 0).firstInstallTime
                    } catch (e: Exception) {
                        0L
                    }
                    val launch = Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .setClassName(pkg, ri.activityInfo.name)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    App(ri.loadLabel(pm).toString(), pkg, launch, installed)
                }
            post {
                apps = out
                rebuild()
                invalidate()
            }
        }.start()
    }

    fun handleBack() {
        if (showInspect) {
            showInspect = false
        } else if (scroll > 0f) {
            scroller.startScroll(0, scroll.toInt(), 0, -scroll.toInt(), 350)
        }
        postInvalidateOnAnimation()
    }

    // ============================================================
    //  Раскладка
    // ============================================================

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            Color.rgb(8, 22, 42), Color.rgb(18, 40, 74), Shader.TileMode.CLAMP
        )
        updateScrim()
        layoutTabs()
        rebuild()
    }

    private fun updateScrim() {
        val bottom = topInset + dp(64f)
        scrimPaint.shader = LinearGradient(
            0f, 0f, 0f, bottom,
            Color.argb(238, 8, 22, 42), Color.argb(0, 8, 22, 42), Shader.TileMode.CLAMP
        )
    }

    private fun layoutTabs() {
        if (width == 0) return
        val gap = dp(6f)
        val h = dp(32f)
        val top = topInset + dp(12f)
        var pad = dp(12f)
        fun total(p: Float) = tabNames.sumOf { (tabText.measureText(it) + p * 2).toDouble() }.toFloat() +
            gap * (tabNames.size - 1)
        while (total(pad) > width - dp(16f) && pad > dp(4f)) pad -= dp(1f)
        var x = (width - total(pad)) / 2f
        for (i in tabNames.indices) {
            val w = tabText.measureText(tabNames[i]) + pad * 2
            tabRects[i].set(x, top, x + w, top + h)
            x += w + gap
        }
    }

    // Схема отступов узлов: так получается "дерево", как в Sculpt
    private val pattern = intArrayOf(0, 1, 2, 2, 1, 2, 0, 1, 1, 2, 2, 2)

    private fun rebuild() {
        if (width == 0) return
        val sorted = if (tab == 0) apps.sortedByDescending { it.installed }
        else apps.sortedBy { it.label.lowercase() }

        val depths = IntArray(sorted.size) { pattern[it % pattern.size] }
        val list = ArrayList<Node>(sorted.size)
        for (i in sorted.indices) {
            val d = depths[i]
            var parent = -1
            var j = i - 1
            while (j >= 0) {
                if (depths[j] == (if (d == 0) 0 else d - 1)) {
                    parent = j
                    break
                }
                j--
            }
            val n = Node(sorted[i], d, parent)
            n.x = dp(22f) + d * indent
            n.y = topPad + i * rowH
            n.h = nodeH
            val maxText = width - n.x - dp(24f) - nodePad * 2
            n.text = TextUtils.ellipsize(
                sorted[i].label, android.text.TextPaint(nodeText), maxText, TextUtils.TruncateAt.END
            ).toString()
            n.w = nodeText.measureText(n.text) + nodePad * 2
            list.add(n)
        }
        nodes = list
        scroll = scroll.coerceIn(0f, maxScroll())
    }

    // ============================================================
    //  Рисование
    // ============================================================

    override fun onDraw(c: Canvas) {
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        drawGrid(c)
        drawGhostWindows(c)
        c.drawText(
            "SCULPTDROID", width - dp(20f), height - bottomInset - dp(22f), watermark
        )
        drawGraph(c)
        c.drawRect(0f, 0f, width.toFloat(), topInset + dp(64f), scrimPaint)
        drawTabs(c)
        if (showInspect) drawInspect(c)
    }

    private fun drawGrid(c: Canvas) {
        val step = dp(32f)
        val off = -((scroll * 0.5f) % step)
        var x = 0f
        while (x <= width) {
            c.drawLine(x, 0f, x, height.toFloat(), gridPaint)
            x += step
        }
        var y = off
        while (y <= height) {
            c.drawLine(0f, y, width.toFloat(), y, gridPaint)
            y += step
        }
    }

    private val ghostTitles = arrayOf(
        "falkon_qt6 -> Falkon", "system_shell -> terminal",
        "msr_gui -> menu_view -> dialog", "launcher -> files"
    )

    private fun drawGhostWindows(c: Canvas) {
        val period = dp(420f)
        val par = scroll * 0.35f
        val first = floor(par / period).toInt()
        for (n in first..first + (height / period).toInt() + 2) {
            val top = n * period - par + dp(90f)
            val left = dp(24f) + (n and 1) * dp(70f)
            val right = width - dp(24f) - ((n + 1) and 1) * dp(70f)
            val bottom = top + dp(300f)
            fill.color = Color.argb(16, 255, 255, 255)
            c.drawRoundRect(left, top, right, bottom, dp(4f), dp(4f), fill)
            fill.color = Color.argb(26, 255, 255, 255)
            c.drawRect(left, top, right, top + dp(22f), fill)
            c.drawText(
                ghostTitles[n % ghostTitles.size], left + dp(10f),
                top + dp(15f), ghostTitle
            )
            fill.color = Color.argb(20, 255, 255, 255)
            for (j in 0 until 9) {
                val frac = 0.25f + ((n * 31 + j * 17) % 60) / 100f
                val ly = top + dp(38f) + j * dp(26f)
                c.drawRect(left + dp(12f), ly, left + dp(12f) + (right - left - dp(24f)) * frac, ly + dp(8f), fill)
            }
        }
    }

    private val path = Path()

    private fun drawGraph(c: Canvas) {
        c.save()
        c.translate(0f, -scroll)
        val visTop = scroll - rowH * 2
        val visBottom = scroll + height + rowH

        // линии
        for (i in nodes.indices) {
            val n = nodes[i]
            if (n.y < visTop || n.y > visBottom || n.parent < 0) continue
            val p = nodes[n.parent]
            val lx = p.x + dp(14f)
            path.reset()
            path.moveTo(lx, p.y + p.h)
            if (n.depth == 0) {
                path.lineTo(lx, n.y)
            } else {
                path.lineTo(lx, n.y + n.h / 2f)
                path.lineTo(n.x, n.y + n.h / 2f)
            }
            c.drawPath(path, linePaint)
        }

        // узлы
        val fm = nodeText.fontMetrics
        for (i in nodes.indices) {
            val n = nodes[i]
            if (n.y < visTop || n.y > visBottom) continue
            fill.color = Color.argb(100, 0, 0, 0)
            c.drawRoundRect(
                n.x + dp(2f), n.y + dp(3f), n.x + n.w + dp(2f), n.y + n.h + dp(3f),
                dp(3f), dp(3f), fill
            )
            fill.color = if (i == pressedNode) Color.rgb(232, 224, 106) else Color.rgb(218, 218, 218)
            c.drawRoundRect(n.x, n.y, n.x + n.w, n.y + n.h, dp(3f), dp(3f), fill)
            stroke.color = Color.argb(200, 255, 255, 255)
            c.drawRoundRect(n.x, n.y, n.x + n.w, n.y + n.h, dp(3f), dp(3f), stroke)
            c.drawText(n.text, n.x + nodePad, n.y + n.h / 2f - (fm.ascent + fm.descent) / 2f, nodeText)
        }
        c.restore()
    }

    private fun drawTabs(c: Canvas) {
        val fm = tabText.fontMetrics
        for (i in tabNames.indices) {
            val r = tabRects[i]
            val selected = (i == tab && i < 2) || (i == 2 && showInspect)
            fill.color = if (selected || i == pressedTab) Color.rgb(232, 224, 106)
            else Color.rgb(214, 214, 214)
            c.drawRoundRect(r, dp(3f), dp(3f), fill)
            stroke.color = Color.argb(170, 255, 255, 255)
            c.drawRoundRect(r, dp(3f), dp(3f), stroke)
            val tw = tabText.measureText(tabNames[i])
            c.drawText(tabNames[i], r.centerX() - tw / 2f, r.centerY() - (fm.ascent + fm.descent) / 2f, tabText)
        }
    }

    private fun drawInspect(c: Canvas) {
        val w = min(width - dp(32f), dp(330f))
        val h = dp(34f) + infoLines.size * dp(20f) + dp(12f)
        val l = (width - w) / 2f
        val t = topInset + dp(64f)
        fill.color = Color.argb(240, 12, 26, 48)
        c.drawRoundRect(l, t, l + w, t + h, dp(4f), dp(4f), fill)
        fill.color = Color.argb(60, 255, 255, 255)
        c.drawRect(l, t, l + w, t + dp(24f), fill)
        stroke.color = Color.argb(120, 255, 255, 255)
        c.drawRoundRect(l, t, l + w, t + h, dp(4f), dp(4f), stroke)
        c.drawText("inspect -> device", l + dp(10f), t + dp(16f), ghostTitle.apply { alpha = 230 })
        ghostTitle.alpha = 110
        for ((i, line) in infoLines.withIndex()) {
            c.drawText(line, l + dp(12f), t + dp(46f) + i * dp(20f), mono)
        }
    }

    private fun refreshInfo() {
        val bi = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val temp = (bi?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val mi = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        val totalMb = mi.totalMem / (1024 * 1024)
        val usedMb = totalMb - mi.availMem / (1024 * 1024)
        infoLines = listOf(
            "device  | ${Build.MANUFACTURER} ${Build.MODEL}",
            "android | ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "battery | $pct % | $temp °C",
            "ram     | $usedMb / $totalMb MB",
            "apps    | ${apps.size}"
        )
    }

    // ============================================================
    //  Касания
    // ============================================================

    private fun tabAt(x: Float, y: Float): Int {
        for (i in tabRects.indices) if (tabRects[i].contains(x, y)) return i
        return -1
    }

    private fun nodeAt(x: Float, y: Float): Int {
        val cy = y + scroll
        val padX = dp(6f)
        val padY = dp(8f)
        for (i in nodes.indices) {
            val n = nodes[i]
            if (x >= n.x - padX && x <= n.x + n.w + padX && cy >= n.y - padY && cy <= n.y + n.h + padY) return i
        }
        return -1
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                downX = e.x
                downY = e.y
                lastY = e.y
                moved = false
                longPressed = false
                tracker?.recycle()
                tracker = VelocityTracker.obtain().also { it.addMovement(e) }
                pressedTab = tabAt(e.x, e.y)
                pressedNode = if (pressedTab < 0 && !showInspect) nodeAt(e.x, e.y) else -1
                if (pressedNode >= 0) {
                    handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                }
                invalidate()
            }

            MotionEvent.ACTION_MOVE -> {
                tracker?.addMovement(e)
                if (!moved && abs(e.y - downY) > slop) {
                    moved = true
                    pressedNode = -1
                    pressedTab = -1
                    handler.removeCallbacks(longPress)
                }
                if (moved) {
                    scroll = (scroll + (lastY - e.y)).coerceIn(0f, maxScroll())
                    invalidate()
                }
                lastY = e.y
            }

            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPress)
                tracker?.addMovement(e)
                if (moved) {
                    tracker?.computeCurrentVelocity(1000, maxFling.toFloat())
                    val vy = tracker?.yVelocity ?: 0f
                    scroller.fling(0, scroll.toInt(), 0, (-vy).toInt(), 0, 0, 0, maxScroll().toInt())
                    postInvalidateOnAnimation()
                } else if (!longPressed) {
                    performTap(e.x, e.y)
                }
                finishTouch()
            }

            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPress)
                finishTouch()
            }
        }
        return true
    }

    private fun finishTouch() {
        pressedNode = -1
        pressedTab = -1
        tracker?.recycle()
        tracker = null
        invalidate()
    }

    private fun performTap(x: Float, y: Float) {
        val t = tabAt(x, y)
        if (t >= 0) {
            when (t) {
                0, 1 -> {
                    tab = t
                    showInspect = false
                    scroll = 0f
                    scroller.forceFinished(true)
                    rebuild()
                }
                2 -> {
                    showInspect = !showInspect
                    if (showInspect) refreshInfo()
                }
                3 -> startSafely(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return
        }
        if (showInspect) {
            showInspect = false
            return
        }
        val i = nodeAt(x, y)
        if (i >= 0) startSafely(nodes[i].app.intent)
    }

    private fun openAppInfo(app: App) {
        startSafely(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${app.pkg}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun startSafely(intent: Intent) {
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
        } catch (_: SecurityException) {
        }
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scroll = scroller.currY.toFloat().coerceIn(0f, maxScroll())
            postInvalidateOnAnimation()
        }
    }
}
