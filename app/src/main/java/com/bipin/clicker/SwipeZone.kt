package com.bipin.clicker

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/**
 * SWIPE ZONE (Smart Auto-Fix + Manual Draggable Overlay + Auto-Learn):
 * 1) Har phone ki screen width, height, DPI, font scale aur status-bar notch ke hisab se
 *    swipe line khud apni sahi jagah calculate hoti hai.
 * 2) Pehli baar asli order aate hi agar real slider dikh jaye, to app us phone ka exact
 *    pixel position khud learn & save kar leta hai (jab tak manual lock na ho).
 * 3) User chahe to kisi bhi app/order screen ke upar green line ko haath se drag karke
 *    (upar/neeche/left/right) manual fix kar sakta hai aur SAVE daba sakta hai.
 */
object SwipeZone {
    class Zone(val startX: Float, val endX: Float, val y: Float)

    @Volatile
    var service: AccessibilityService? = null

    private const val PREFS = "swipe_zone"
    private const val AUTO_ZONE_VERSION = 7

    @Volatile private var cachedDims: Pair<Int, Int>? = null
    @Volatile private var cachedDimsAtUptime: Long = 0L
    @Volatile private var cachedZone: Zone? = null
    @Volatile private var cachedManual: Boolean? = null

    private val handler = Handler(Looper.getMainLooper())
    private var editorOverlay: LinearLayout? = null
    private var editorCanvas: EditorCanvasView? = null
    private var editorWm: WindowManager? = null
    private var editorInfoText: TextView? = null
    private var onSavedCallback: (() -> Unit)? = null

    fun getScreenDimensions(ctx: Context, forceRefresh: Boolean = false): Pair<Int, Int> {
        val now = android.os.SystemClock.uptimeMillis()
        val prev = cachedDims
        if (!forceRefresh && prev != null && (now - cachedDimsAtUptime) < 15_000L) {
            return prev
        }
        try {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val b = wm.maximumWindowMetrics.bounds
                    if (b.width() > 0 && b.height() > 0) {
                        return Pair(b.width(), b.height()).also {
                            cachedDims = it
                            cachedDimsAtUptime = now
                        }
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val dm = DisplayMetrics()
                    @Suppress("DEPRECATION")
                    wm.defaultDisplay?.getRealMetrics(dm)
                    if (dm.widthPixels > 0 && dm.heightPixels > 0) {
                        return Pair(dm.widthPixels, dm.heightPixels).also {
                            cachedDims = it
                            cachedDimsAtUptime = now
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        val fallback = ctx.resources.displayMetrics
        return Pair(fallback.widthPixels.coerceAtLeast(1), fallback.heightPixels.coerceAtLeast(1)).also {
            cachedDims = it
            cachedDimsAtUptime = now
        }
    }

    private fun getStatusBarHeightPx(ctx: Context, density: Float): Float {
        try {
            val resId = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
            if (resId > 0) {
                val px = ctx.resources.getDimensionPixelSize(resId)
                if (px > 0) return px.toFloat()
            }
        } catch (_: Exception) {
        }
        return 28f * density
    }

    fun computeAutoZone(ctx: Context): Zone {
        val (realW, realH) = getScreenDimensions(ctx, forceRefresh = true)
        val w = realW.toFloat()
        val h = realH.toFloat()
        val dm = ctx.resources.displayMetrics
        val density = dm.density.coerceAtLeast(1f)
        val fontScale = ctx.resources.configuration.fontScale.coerceIn(0.85f, 1.35f)
        val widthDp = w / density
        val statusBarPx = getStatusBarHeightPx(ctx, density)

        val isWideTablet = widthDp > 600f
        val sx: Float
        val ex: Float
        if (isWideTablet) {
            val cardW = minOf(w * 0.92f, 440f * density)
            val cardLeft = (w - cardW) / 2f
            sx = cardLeft + cardW * 0.115f
            ex = cardLeft + cardW * 0.92f
        } else {
            val cardMargin = 14f * density
            val cardW = (w - 2f * cardMargin).coerceAtLeast(w * 0.85f)
            // Porter white >> thumb center sits ~13.5-16.5% from left edge of screen
            sx = (cardMargin + cardW * 0.115f).coerceIn(w * 0.135f, w * 0.165f)
            ex = (w - cardMargin - cardW * 0.045f).coerceIn(w * 0.89f, w * 0.945f)
        }

        val minSide = minOf(w, h)
        val maxSide = maxOf(w, h)
        val aspect = maxSide / minSide.coerceAtLeast(1f)

        // Account for notch/status-bar height, font scaling, and narrow screens wrapping addresses
        val narrowShiftPx = if (widthDp < 355f) 18f * density else 0f
        val fontShiftPx = (fontScale - 1f) * 34f * density
        val dpBasedY = (376f * density) + statusBarPx + narrowShiftPx + fontShiftPx

        // Real Porter modal slider ("» Accept in 8s") sits right around 51.5% - 53% of screen height
        val ratioBasedY = when {
            aspect >= 2.10f -> h * 0.525f
            aspect >= 1.95f -> h * 0.518f
            aspect >= 1.80f -> h * 0.512f
            else -> h * 0.520f
        }
        val zy = ((dpBasedY + ratioBasedY) * 0.5f).coerceIn(h * 0.40f, h * 0.66f)

        return Zone(sx, ex, zy)
    }

    fun isManualLocked(ctx: Context): Boolean =
        cachedManual ?: ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("manual", false)
            .also { cachedManual = it }

    fun autoCalibrateAndSave(ctx: Context): Zone {
        val (w, h) = getScreenDimensions(ctx, forceRefresh = true)
        val zone = computeAutoZone(ctx)
        cachedZone = zone
        cachedManual = false
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("set", true)
            .putBoolean("manual", false)
            .putInt("ver", AUTO_ZONE_VERSION)
            .putInt("w", w)
            .putInt("h", h)
            .putFloat("sx", zone.startX)
            .putFloat("ex", zone.endX)
            .putFloat("y", zone.y)
            .putFloat("sxPct", zone.startX / w.toFloat().coerceAtLeast(1f))
            .putFloat("exPct", zone.endX / w.toFloat().coerceAtLeast(1f))
            .putFloat("yPct", zone.y / h.toFloat().coerceAtLeast(1f))
            .apply()
        OrderWatcherService.instance?.rebuildCachedGestureIfNeeded()
        return zone
    }

    fun saveManualZone(ctx: Context, startX: Float, endX: Float, y: Float): Zone {
        val (w, h) = getScreenDimensions(ctx, forceRefresh = true)
        val maxW = w.toFloat()
        val maxH = h.toFloat()
        val cleanSx = startX.coerceIn(10f, maxW - 150f)
        val cleanEx = endX.coerceIn(cleanSx + 120f, maxW - 10f)
        val cleanY = y.coerceIn(maxH * 0.12f, maxH * 0.90f)
        val zone = Zone(cleanSx, cleanEx, cleanY)
        cachedZone = zone
        cachedManual = true
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("set", true)
            .putBoolean("manual", true)
            .putInt("ver", AUTO_ZONE_VERSION)
            .putInt("w", w)
            .putInt("h", h)
            .putFloat("sx", cleanSx)
            .putFloat("ex", cleanEx)
            .putFloat("y", cleanY)
            .putFloat("sxPct", cleanSx / maxW.coerceAtLeast(1f))
            .putFloat("exPct", cleanEx / maxW.coerceAtLeast(1f))
            .putFloat("yPct", cleanY / maxH.coerceAtLeast(1f))
            .apply()
        OrderWatcherService.instance?.rebuildCachedGestureIfNeeded()
        return zone
    }

    /**
     * Jab OrderWatcherService kisi phone par asli Accept slider pakad le (Accessibility ya OCR se),
     * to agar user ne manual lock nahi kiya hai, to us exact position ko is phone ke liye
     * khud-ba-khud save kar lo.
     */
    fun learnFromDetectedSlider(ctx: Context, startX: Float, endX: Float, y: Float) {
        if (isManualLocked(ctx)) return
        val (w, h) = getScreenDimensions(ctx)
        if (endX <= startX + 120f) return
        if (y < h * 0.15f || y > h * 0.88f) return
        val cur = get(ctx)
        if (cur != null &&
            abs(cur.startX - startX) < 8f &&
            abs(cur.endX - endX) < 8f &&
            abs(cur.y - y) < 8f
        ) {
            return
        }
        val cleanSx = startX.coerceIn(10f, w.toFloat() - 150f)
        val cleanEx = endX.coerceIn(cleanSx + 120f, w.toFloat() - 10f)
        val cleanY = y.coerceIn(h * 0.15f, h * 0.88f)
        cachedZone = Zone(cleanSx, cleanEx, cleanY)
        cachedManual = false
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean("set", true)
            .putBoolean("manual", false)
            .putInt("ver", AUTO_ZONE_VERSION)
            .putInt("w", w)
            .putInt("h", h)
            .putFloat("sx", cleanSx)
            .putFloat("ex", cleanEx)
            .putFloat("y", cleanY)
            .putFloat("sxPct", cleanSx / w.toFloat().coerceAtLeast(1f))
            .putFloat("exPct", cleanEx / w.toFloat().coerceAtLeast(1f))
            .putFloat("yPct", cleanY / h.toFloat().coerceAtLeast(1f))
            .apply()
        OrderWatcherService.instance?.rebuildCachedGestureIfNeeded()
    }

    fun ensureAutoCalibrated(ctx: Context): Zone {
        cachedZone?.let { return it }
        val (w, h) = getScreenDimensions(ctx)
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val isManual = p.getBoolean("manual", false)
        val isReady = p.getBoolean("set", false) &&
            (isManual || p.getInt("ver", 0) == AUTO_ZONE_VERSION) &&
            p.getInt("w", 0) == w &&
            p.getInt("h", 0) == h
        if (isReady) {
            val sx = p.getFloat("sx", 0f)
            val ex = p.getFloat("ex", 0f)
            val y = p.getFloat("y", 0f)
            if (sx > 0f && ex > sx + 80f && y > 0f) {
                cachedManual = isManual
                return Zone(sx, ex, y).also { cachedZone = it }
            }
        }
        return autoCalibrateAndSave(ctx)
    }

    fun get(ctx: Context): Zone? = cachedZone ?: ensureAutoCalibrated(ctx)

    fun isSet(ctx: Context): Boolean {
        val (w, h) = getScreenDimensions(ctx)
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val isManual = p.getBoolean("manual", false)
        return p.getBoolean("set", false) &&
            (isManual || p.getInt("ver", 0) == AUTO_ZONE_VERSION) &&
            p.getInt("w", 0) == w &&
            p.getInt("h", 0) == h
    }

    fun isEditing(): Boolean = editorOverlay != null

    fun closeEditor() {
        handler.post {
            val view = editorOverlay ?: return@post
            runCatching { editorWm?.removeView(view) }
            editorOverlay = null
            editorCanvas = null
            editorInfoText = null
            editorWm = null
        }
    }

    /**
     * Har phone par screen ke upar draggable Swipe Zone Editor kholta hai.
     * User kisi bhi order app / screenshot ke upar green line ko haath se drag karke
     * exact jagah par fix karke SAVE kar sakta hai, ya AUTO FIX daba sakta hai.
     */
    fun openEditor(ctx: Context, onSaved: (() -> Unit)? = null) {
        onSavedCallback = onSaved
        handler.post {
            if (editorOverlay != null) {
                closeEditorNow()
            }
            val hostCtx: Context = service ?: ctx.applicationContext
            if (!PermissionManager.isOverlayPermissionGranted(hostCtx) && service == null) {
                Toast.makeText(ctx, "Pehle Overlay permission ON karein", Toast.LENGTH_SHORT).show()
                return@post
            }

            val wm = hostCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
            editorWm = wm

            val (realW, realH) = getScreenDimensions(hostCtx)
            val current = ensureAutoCalibrated(hostCtx)
            val density = hostCtx.resources.displayMetrics.density.coerceAtLeast(1f)

            val root = LinearLayout(hostCtx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.argb(95, 0, 0, 0))
            }

            val canvasView = EditorCanvasView(
                hostCtx,
                realW.toFloat(),
                realH.toFloat(),
                current.startX,
                current.endX,
                current.y
            ) {
                updateInfoLabel()
            }
            editorCanvas = canvasView

            val canvasLp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            root.addView(canvasView, canvasLp)

            // Bottom control dock (screen ke neeche rehta hai taaki beech ka order slider clear dikhe)
            val dock = LinearLayout(hostCtx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#EE16161A"))
                val pad = (12f * density).toInt()
                setPadding(pad, (10f * density).toInt(), pad, (16f * density).toInt())
            }

            val titleTv = TextView(hostCtx).apply {
                text = "Green line ko order ke 'Accept >>' slider par drag karke SAVE karein"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
            }
            dock.addView(titleTv)

            val infoTv = TextView(hostCtx).apply {
                setTextColor(Color.parseColor("#81C784"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = Gravity.CENTER
                setPadding(0, (3f * density).toInt(), 0, (8f * density).toInt())
            }
            editorInfoText = infoTv
            dock.addView(infoTv)

            val nudgeRow = LinearLayout(hostCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }

            fun makeBtn(label: String, bgHex: String, weight: Float = 1f, onClick: () -> Unit): Button {
                return Button(hostCtx).apply {
                    text = label
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTypeface(null, Typeface.BOLD)
                    setBackgroundColor(Color.parseColor(bgHex))
                    isAllCaps = false
                    val lp = LinearLayout.LayoutParams(0, (42f * density).toInt(), weight)
                    val m = (3f * density).toInt()
                    lp.setMargins(m, m, m, m)
                    layoutParams = lp
                    setOnClickListener { onClick() }
                }
            }

            val stepPx = (6f * density)
            nudgeRow.addView(makeBtn("▲ Upar", "#2C303A") {
                canvasView.nudgeY(-stepPx)
            })
            nudgeRow.addView(makeBtn("▼ Neeche", "#2C303A") {
                canvasView.nudgeY(stepPx)
            })
            nudgeRow.addView(makeBtn("TEST", "#1976D2") {
                canvasView.runTestAnimation()
            })
            dock.addView(nudgeRow)

            val actionRow = LinearLayout(hostCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            actionRow.addView(makeBtn("AUTO FIX", "#5E35B1") {
                val auto = autoCalibrateAndSave(hostCtx)
                canvasView.setCoords(auto.startX, auto.endX, auto.y)
                updateInfoLabel()
                Toast.makeText(
                    hostCtx,
                    "Auto-Fixed (${realW}x${realH})! Zaroorat ho to drag karke SAVE karein",
                    Toast.LENGTH_SHORT
                ).show()
            })
            actionRow.addView(makeBtn("CANCEL", "#424242") {
                closeEditorNow()
            })
            actionRow.addView(makeBtn("SAVE ✅", "#2E7D32") {
                saveManualZone(hostCtx, canvasView.sx, canvasView.ex, canvasView.cy)
                closeEditorNow()
                onSavedCallback?.invoke()
                Toast.makeText(hostCtx, "Manual Swipe Zone SAVE ho gaya!", Toast.LENGTH_SHORT).show()
            })
            dock.addView(actionRow)

            root.addView(
                dock,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )

            val overlayType = when {
                hostCtx is AccessibilityService -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.O -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else -> @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            }

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }

            try {
                wm.addView(root, lp)
                editorOverlay = root
                updateInfoLabel()
            } catch (e: Exception) {
                editorOverlay = null
                editorCanvas = null
                editorInfoText = null
                Toast.makeText(ctx, "Editor open nahi ho paya: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun closeEditorNow() {
        val view = editorOverlay ?: return
        runCatching { editorWm?.removeView(view) }
        editorOverlay = null
        editorCanvas = null
        editorInfoText = null
        editorWm = null
    }

    private fun updateInfoLabel() {
        val c = editorCanvas ?: return
        val yPct = ((c.cy / c.screenH.coerceAtLeast(1f)) * 100f).toInt()
        editorInfoText?.text =
            "Start: ${c.sx.toInt()}px · End: ${c.ex.toInt()}px · Height(Y): ${c.cy.toInt()}px ($yPct%)"
    }

    private class EditorCanvasView(
        context: Context,
        val screenW: Float,
        val screenH: Float,
        var sx: Float,
        var ex: Float,
        var cy: Float,
        private val onChanged: () -> Unit
    ) : View(context) {

        private val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        private val guidePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(65, 0, 220, 90)
            strokeWidth = 2f * density
        }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(240, 0, 220, 90)
            strokeWidth = 10f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00C853")
        }
        private val endPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1976D2")
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 3f * density
        }
        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 16f * density
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 12f * density
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(185, 18, 22, 28)
        }

        private var testOrbX = -1f
        private var dragMode = 0 // 0=none, 1=startHandle, 2=endHandle, 3=lineMove
        private var lastRawX = 0f
        private var lastRawY = 0f

        fun setCoords(newSx: Float, newEx: Float, newCy: Float) {
            sx = newSx.coerceIn(12f, screenW - 150f)
            ex = newEx.coerceIn(sx + 120f, screenW - 12f)
            cy = newCy.coerceIn(screenH * 0.12f, screenH * 0.88f)
            invalidate()
            onChanged()
        }

        fun nudgeY(deltaPx: Float) {
            cy = (cy + deltaPx).coerceIn(screenH * 0.12f, screenH * 0.88f)
            invalidate()
            onChanged()
        }

        fun runTestAnimation() {
            val started = android.os.SystemClock.uptimeMillis()
            val duration = 180L
            val r = object : Runnable {
                override fun run() {
                    val f = ((android.os.SystemClock.uptimeMillis() - started).toFloat() / duration).coerceIn(0f, 1f)
                    testOrbX = sx + (ex - sx) * f
                    invalidate()
                    if (f < 1f) handler.postDelayed(this, 16L)
                    else {
                        testOrbX = -1f
                        invalidate()
                    }
                }
            }
            handler.post(r)
        }

        override fun onDraw(canvas: Canvas) {
            val loc = IntArray(2)
            getLocationOnScreen(loc)
            canvas.save()
            canvas.translate(-loc[0].toFloat(), -loc[1].toFloat())

            // Full-width subtle horizontal crosshair guide
            canvas.drawLine(0f, cy, screenW, cy, guidePaint)

            // Green swipe track
            canvas.drawLine(sx, cy, ex, cy, linePaint)

            // Floating label above line
            val labelY = (cy - 36f * density).coerceAtLeast(80f * density)
            val labelW = 210f * density
            val labelH = 26f * density
            val midX = (sx + ex) * 0.5f
            canvas.drawRoundRect(
                midX - labelW / 2f,
                labelY - labelH / 2f,
                midX + labelW / 2f,
                labelY + labelH / 2f,
                14f * density,
                14f * density,
                pillBgPaint
            )
            canvas.drawText("Yahan drag karke slider par rakhein", midX, labelY + 4f * density, hintPaint)

            // Left start handle (>>)
            val r = 20f * density
            canvas.drawCircle(sx, cy, r, startPaint)
            canvas.drawCircle(sx, cy, r, ringPaint)
            canvas.drawText("»", sx, cy + 5.5f * density, arrowPaint)

            // Right end handle
            val rEnd = 16f * density
            canvas.drawCircle(ex, cy, rEnd, endPaint)
            canvas.drawCircle(ex, cy, rEnd, ringPaint)

            // Test animation orb
            if (testOrbX >= 0f) {
                canvas.drawCircle(testOrbX, cy, 14f * density, ringPaint)
            }

            canvas.restore()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val tx = event.rawX
            val ty = event.rawY
            val grabR = 44f * density

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastRawX = tx
                    lastRawY = ty
                    dragMode = when {
                        abs(tx - sx) <= grabR && abs(ty - cy) <= grabR -> 1
                        abs(tx - ex) <= grabR && abs(ty - cy) <= grabR -> 2
                        abs(ty - cy) <= grabR * 1.3f && tx in (sx - grabR)..(ex + grabR) -> 3
                        else -> 3 // allow dragging from anywhere on canvas vertically for quick reach
                    }
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = tx - lastRawX
                    val dy = ty - lastRawY
                    lastRawX = tx
                    lastRawY = ty

                    when (dragMode) {
                        1 -> {
                            sx = (sx + dx).coerceIn(12f, ex - 120f)
                            cy = (cy + dy).coerceIn(screenH * 0.12f, screenH * 0.88f)
                        }
                        2 -> {
                            ex = (ex + dx).coerceIn(sx + 120f, screenW - 12f)
                            cy = (cy + dy).coerceIn(screenH * 0.12f, screenH * 0.88f)
                        }
                        3 -> {
                            cy = (cy + dy).coerceIn(screenH * 0.12f, screenH * 0.88f)
                        }
                    }
                    invalidate()
                    onChanged()
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragMode = 0
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
