// ===== REPLACE (purani file hatao, ye daalo) =====
// Yaha rakho: app/src/main/java/com/bipin/clicker/ScreenOcrScanner.kt
package com.bipin.clicker

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.view.Display
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors

/**
 * Screen ka screenshot leke usme text padhta hai (OCR).
 *
 * Isse Accessibility tree par depend nahi rehna padta: photo, screenshot, ya doosre phone ki
 * screen jo camera me dikh rahi ho - jo bhi PIXELS me dikhe, uska text mil jata hai aur
 * uski jagah (x, y) bhi.
 *
 * Android 11+ chahiye (AccessibilityService.takeScreenshot).
 */
object ScreenOcrScanner {

    class Line(val text: String, val box: Rect)

    class Result(val bitmap: Bitmap, val lines: List<Line>)

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread({
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
            } catch (_: Exception) {
            }
            r.run()
        }, "SwiftGate-OCR").apply { isDaemon = true }
    }
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var reusableOcrBmp: Bitmap? = null
    private var reusableCanvas: Canvas? = null
    private val srcRect = Rect()
    private val dstRect = Rect()

    private fun obtainScaledBitmap(w: Int, h: Int): Bitmap {
        val prev = reusableOcrBmp
        if (prev != null && !prev.isRecycled && prev.width == w && prev.height == h) {
            return prev
        }
        try { prev?.recycle() } catch (_: Exception) {}
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
            reusableOcrBmp = it
            reusableCanvas = Canvas(it)
        }
    }

    fun warmUp() {
        recognizer
    }

    /** Pehle se bane bitmap (live screen frame) par OCR. */
    fun recognize(bmp: Bitmap, onResult: (Result?, String?) -> Unit) {
        recognizeRegion(bmp, 0, bmp.height, onResult)
    }

    /** Sirf popup card wale vertical slice par tez OCR; line boxes wapas full-screen coordinates me offset hote hain. */
    fun recognizeRegion(bmp: Bitmap, cropTop: Int, cropBottom: Int, onResult: (Result?, String?) -> Unit) {
        val top = cropTop.coerceIn(0, (bmp.height - 1).coerceAtLeast(0))
        val bottom = cropBottom.coerceIn(top + 1, bmp.height)
        val useCrop = (top > 0 || bottom < bmp.height) && (bottom - top) >= 80
        val targetBmp = if (useCrop) {
            try {
                Bitmap.createBitmap(bmp, 0, top, bmp.width, bottom - top)
            } catch (_: Exception) {
                bmp
            }
        } else {
            bmp
        }
        val offsetY = if (targetBmp !== bmp) top else 0

        recognizer.process(InputImage.fromBitmap(targetBmp, 0))
            .addOnSuccessListener(executor) { text ->
                if (targetBmp !== bmp) {
                    try { targetBmp.recycle() } catch (_: Exception) {}
                }
                val lines = ArrayList<Line>()
                for (block in text.textBlocks) {
                    for (line in block.lines) {
                        val box = line.boundingBox ?: continue
                        val shifted = Rect(box)
                        if (offsetY != 0) shifted.offset(0, offsetY)
                        lines.add(Line(line.text, shifted))
                    }
                }
                onResult(Result(bmp, lines), null)
            }
            .addOnFailureListener(executor) { e ->
                if (targetBmp !== bmp) {
                    try { targetBmp.recycle() } catch (_: Exception) {}
                }
                onResult(null, "OCR fail: ${e.message}")
            }
    }

    /** Screenshot + fast cropped/scaled OCR. Callback (result, errorMessage). Exactly ek hi non-null hoga. */
    fun capture(service: AccessibilityService, onResult: (Result?, String?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult(null, "Android 11+ chahiye")
            return
        }
        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                executor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        try {
                        val buffer = screenshot.hardwareBuffer
                        val hwBmp = try {
                            Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        } catch (_: Exception) {
                            null
                        }
                        val bmp: Bitmap? = try {
                            hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                        } catch (_: Exception) {
                            null
                        } finally {
                            try { hwBmp?.recycle() } catch (_: Exception) {}
                            try { buffer.close() } catch (_: Exception) {}
                        }
                        if (bmp == null) {
                            onResult(null, "screenshot bitmap nahi bana")
                            return
                        }

                        // Crop status/nav bars tightly + scale down to ~440px wide for ultra-fast ML Kit OCR
                        val cropTop = (bmp.height * 0.08f).toInt().coerceAtLeast(0)
                        val cropBottom = (bmp.height * 0.92f).toInt().coerceIn(cropTop + 100, bmp.height)
                        val cropH = cropBottom - cropTop
                        val scale = if (bmp.width > 460) 440f / bmp.width.toFloat() else 1f
                        val scaledW = (bmp.width * scale).toInt().coerceAtLeast(1)
                        val scaledH = (cropH * scale).toInt().coerceAtLeast(1)

                        val ocrBmp = if (scale < 0.99f || cropTop > 0 || cropBottom < bmp.height) {
                            try {
                                val out = obtainScaledBitmap(scaledW, scaledH)
                                val canvas = reusableCanvas ?: Canvas(out).also { reusableCanvas = it }
                                srcRect.set(0, cropTop, bmp.width, cropBottom)
                                dstRect.set(0, 0, scaledW, scaledH)
                                canvas.drawBitmap(bmp, srcRect, dstRect, scalePaint)
                                out
                            } catch (_: Exception) {
                                bmp
                            }
                        } else {
                            bmp
                        }
                        val usedScaled = ocrBmp !== bmp
                        val invScale = if (usedScaled) 1f / scale else 1f
                        val yOffset = if (usedScaled) cropTop else 0

                        try {
                            recognizer.process(InputImage.fromBitmap(ocrBmp, 0))
                            .addOnSuccessListener(executor) { text ->
                                val lines = ArrayList<Line>()
                                for (block in text.textBlocks) {
                                    for (line in block.lines) {
                                        val box = line.boundingBox ?: continue
                                        val mapped = if (usedScaled) {
                                            Rect(
                                                (box.left * invScale).toInt().coerceIn(0, bmp.width),
                                                (box.top * invScale + yOffset).toInt().coerceIn(0, bmp.height),
                                                (box.right * invScale).toInt().coerceIn(0, bmp.width),
                                                (box.bottom * invScale + yOffset).toInt().coerceIn(0, bmp.height)
                                            )
                                        } else {
                                            Rect(box)
                                        }
                                        lines.add(Line(line.text, mapped))
                                    }
                                }
                                onResult(Result(bmp, lines), null)
                            }
                            .addOnFailureListener(executor) { e ->
                                try { bmp.recycle() } catch (_: Exception) {}
                                onResult(null, "OCR fail: ${e.message}")
                            }
                        } catch (e: Throwable) {
                            try { bmp.recycle() } catch (_: Exception) {}
                            onResult(null, "OCR exception: ${e.message}")
                        }
                        } catch (e: Throwable) {
                            onResult(null, "screenshot parse exception: ${e.message}")
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        onResult(null, "screenshot error $errorCode")
                    }
                }
            )
        } catch (e: Exception) {
            onResult(null, "takeScreenshot exception: ${e.message}")
        }
    }

    /**
     * Slider ke andar safed gol thumb (>> wala) ka center X, pixel se.
     * Bulk getPixels se ek JNI call me poori row scan karta hai (< 0.2ms).
     */
    fun findThumbCenterX(bmp: Bitmap, slider: Rect): Int? {
        val pillH = slider.height().coerceAtLeast(1)
        val from = slider.left.coerceAtLeast(0)
        val to = minOf(slider.left + (slider.width() * 0.48f).toInt(), bmp.width - 1)
        val span = to - from + 1
        if (span <= 1) return null

        val row = IntArray(span)
        val yCandidates = intArrayOf(
            slider.centerY().coerceIn(0, bmp.height - 1),
            (slider.centerY() - pillH / 6).coerceIn(0, bmp.height - 1),
            (slider.centerY() + pillH / 6).coerceIn(0, bmp.height - 1)
        )
        val maxInnerGap = (pillH * 0.28f).toInt().coerceAtLeast(4)

        for (y in yCandidates) {
            bmp.getPixels(row, 0, span, from, y, span, 1)
            var bestStart = -1
            var bestEnd = -1
            var curStart = -1
            var curEnd = -1
            for (i in 0 until span) {
                val c = row[i]
                val isWhite = ((c shr 16) and 0xFF) > 215 &&
                    ((c shr 8) and 0xFF) > 215 &&
                    (c and 0xFF) > 215
                if (isWhite) {
                    val x = from + i
                    if (curStart < 0 || x - curEnd > maxInnerGap) {
                        if (curStart >= 0 && (curEnd - curStart) > (bestEnd - bestStart)) {
                            bestStart = curStart
                            bestEnd = curEnd
                        }
                        curStart = x
                    }
                    curEnd = x
                }
            }
            if (curStart >= 0 && (curEnd - curStart) > (bestEnd - bestStart)) {
                bestStart = curStart
                bestEnd = curEnd
            }
            if (bestStart >= 0) {
                val w = bestEnd - bestStart
                if (w >= pillH * 0.45f && w <= pillH * 1.45f) {
                    return (bestStart + bestEnd) / 2
                }
            }
        }
        return null
    }

    private fun isColored(c: Int): Boolean {
        val r = Color.red(c)
        val g = Color.green(c)
        val b = Color.blue(c)
        return (maxOf(r, g, b) - minOf(r, g, b)) > 45
    }

    /**
     * "Accept in 7s" text ke aas-paas ka rangeen (blue/green) slider pill dhoondhta hai.
     * Pixel se dhoondhta hai, isliye photo / camera se dikhi screen par bhi chalta hai.
     * Slider na mile to null.
     */
    fun estimateSlider(bmp: Bitmap, text: Rect): Rect? {
        val w = bmp.width
        val h = bmp.height
        val cy = text.centerY().coerceIn(0, h - 1)
        val probeXs = intArrayOf(
            (text.right + 24).coerceIn(0, w - 1),
            (text.left - 24).coerceIn(0, w - 1),
            text.centerX().coerceIn(0, w - 1)
        )
        var refX = -1
        var refY = cy
        for (px in probeXs) {
            if (isColored(bmp.getPixel(px, cy))) {
                refX = px
                break
            }
        }
        if (refX < 0) {
            val aboveY = (text.top - 10).coerceIn(0, h - 1)
            val belowY = (text.bottom + 10).coerceIn(0, h - 1)
            val cx = text.centerX().coerceIn(0, w - 1)
            if (isColored(bmp.getPixel(cx, aboveY))) {
                refX = cx
                refY = aboveY
            } else if (isColored(bmp.getPixel(cx, belowY))) {
                refX = cx
                refY = belowY
            }
        }
        if (refX < 0) return null

        var top = refY
        while (top > 0 && isColored(bmp.getPixel(refX, top - 1))) top--
        var bottom = refY
        while (bottom < h - 1 && isColored(bmp.getPixel(refX, bottom + 1))) bottom++
        val pillH = bottom - top
        if (pillH < 26) return null

        val gapMax = (pillH * 1.35f).toInt()
        val y = (top + bottom) / 2
        val row = IntArray(w)
        bmp.getPixels(row, 0, w, 0, y, w, 1)

        var last = refX
        var x = refX
        while (x > 0) {
            if (isColored(row[x])) last = x else if (last - x > gapMax) break
            x--
        }
        val left = last

        last = refX
        x = refX
        while (x < w - 1) {
            if (isColored(row[x])) last = x else if (x - last > gapMax) break
            x++
        }
        val right = last

        if (right - left < pillH * 2.2f) return null
        return Rect(left, top, right, bottom)
    }
}
