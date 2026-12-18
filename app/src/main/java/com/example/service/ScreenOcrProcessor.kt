package com.example.service

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import com.example.domain.AppCaseMode
import com.example.domain.CodeExtractor
import com.example.domain.NormalizedRegion
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

object ScreenOcrProcessor {
    private const val MAX_OCR_WIDTH = 720
    private const val SAMPLE_GRID = 8
    const val CHANNEL_MAIN = "main"
    const val CHANNEL_TEAMCODE = "teamcode"

    private val warmupExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MyCodeOcrWarmup").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    private val lastFrameHashes = ConcurrentHashMap<String, Long>(4)
    private val scaleMatrix = Matrix()

    @Volatile
    private var recognizerInstance: TextRecognizer? = null

    private fun getRecognizer(): TextRecognizer {
        return recognizerInstance ?: synchronized(this) {
            recognizerInstance ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also {
                recognizerInstance = it
            }
        }
    }

    fun warmup() {
        if (recognizerInstance != null) return
        warmupExecutor.execute {
            runCatching { getRecognizer() }
        }
    }

    fun resetFrameFingerprint(channelKey: String? = null) {
        if (channelKey == null) {
            lastFrameHashes.clear()
        } else {
            lastFrameHashes.remove(channelKey)
        }
    }

    /**
     * Releases ML Kit's native TextRecognizer (~40–80 MB RAM) when continuous OCR is idle.
     */
    fun releaseIfUnused() {
        val instance = synchronized(this) {
            val current = recognizerInstance
            recognizerInstance = null
            current
        }
        if (instance != null) {
            runCatching { instance.close() }
        }
        lastFrameHashes.clear()
    }

    fun cropToNormalizedRegion(
        source: Bitmap,
        region: NormalizedRegion?
    ): Bitmap {
        if (region == null || !region.isValid() || source.isRecycled) return source
        val w = source.width
        val h = source.height
        if (w <= 2 || h <= 2) return source

        val rect = region.toPixelRect(w, h)
        val x = rect.left.coerceIn(0, w - 1)
        val y = rect.top.coerceIn(0, h - 1)
        val cropW = (rect.width()).coerceIn(1, w - x)
        val cropH = (rect.height()).coerceIn(1, h - y)

        return try {
            Bitmap.createBitmap(source, x, y, cropW, cropH)
        } catch (_: Throwable) {
            source
        }
    }

    fun extractCodesFromBitmap(
        sourceBitmap: Bitmap,
        mode: AppCaseMode = AppCaseMode.GARENA_CODE,
        region: NormalizedRegion? = null,
        excludedScreenRects: List<Rect> = emptyList(),
        recycleSource: Boolean = true,
        channelKey: String = CHANNEL_MAIN,
        skipIfUnchanged: Boolean = false,
        onUnchanged: (() -> Unit)? = null,
        onResult: (List<String>) -> Unit
    ) {
        processBitmapLines(
            sourceBitmap = sourceBitmap,
            region = region,
            excludedScreenRects = excludedScreenRects,
            recycleSource = recycleSource,
            channelKey = channelKey,
            skipIfUnchanged = skipIfUnchanged,
            onUnchanged = onUnchanged
        ) { blockLines ->
            onResult(CodeExtractor.extractCodesFromOcrBlocks(blockLines, mode))
        }
    }

    fun extractTeamCodesFromBitmap(
        sourceBitmap: Bitmap,
        region: NormalizedRegion? = null,
        excludedScreenRects: List<Rect> = emptyList(),
        recycleSource: Boolean = true,
        channelKey: String = CHANNEL_TEAMCODE,
        skipIfUnchanged: Boolean = false,
        onUnchanged: (() -> Unit)? = null,
        onResult: (List<String>) -> Unit
    ) {
        processBitmapLines(
            sourceBitmap = sourceBitmap,
            region = region,
            excludedScreenRects = excludedScreenRects,
            recycleSource = recycleSource,
            channelKey = channelKey,
            skipIfUnchanged = skipIfUnchanged,
            onUnchanged = onUnchanged
        ) { blockLines ->
            onResult(CodeExtractor.extractTeamCodesFromOcrBlocks(blockLines))
        }
    }

    /**
     * Fast zero-allocation 64-bit FNV-1a hash over an 8x8 pixel grid inside [cropRect].
     * Detects static frames in <0.1ms so ML Kit doesn't waste CPU/battery/RAM re-reading unchanged screens.
     */
    private fun computeSampledFrameHash(bitmap: Bitmap, cropRect: Rect): Long {
        if (bitmap.isRecycled || bitmap.config == Bitmap.Config.HARDWARE) return 0L
        val left = cropRect.left.coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
        val top = cropRect.top.coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
        val right = cropRect.right.coerceIn(left + 1, bitmap.width)
        val bottom = cropRect.bottom.coerceIn(top + 1, bitmap.height)
        val w = right - left
        val h = bottom - top
        var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
        val prime = 1099511628211L
        val stepX = (w / SAMPLE_GRID).coerceAtLeast(1)
        val stepY = (h / SAMPLE_GRID).coerceAtLeast(1)
        val startX = left + stepX / 2
        val startY = top + stepY / 2

        return try {
            var y = startY
            while (y < bottom) {
                var x = startX
                while (x < right) {
                    val pixel = bitmap.getPixel(x, y)
                    hash = hash xor pixel.toLong()
                    hash *= prime
                    x += stepX
                }
                y += stepY
            }
            // Also mix in dimensions so region changes never collide
            hash = (hash xor ((w.toLong() shl 32) or h.toLong())) * prime
            hash
        } catch (_: Throwable) {
            0L
        }
    }

    private fun processBitmapLines(
        sourceBitmap: Bitmap,
        region: NormalizedRegion?,
        excludedScreenRects: List<Rect>,
        recycleSource: Boolean,
        channelKey: String,
        skipIfUnchanged: Boolean,
        onUnchanged: (() -> Unit)?,
        onParsed: (List<List<String>>) -> Unit
    ) {
        if (sourceBitmap.isRecycled) {
            onParsed(emptyList())
            return
        }

        val srcW = sourceBitmap.width.coerceAtLeast(1)
        val srcH = sourceBitmap.height.coerceAtLeast(1)
        val cropRect = if (region != null && region.isValid()) {
            region.toPixelRect(srcW, srcH)
        } else {
            Rect(0, 0, srcW, srcH)
        }

        val frameHash = computeSampledFrameHash(sourceBitmap, cropRect)
        if (skipIfUnchanged && frameHash != 0L) {
            val prev = lastFrameHashes[channelKey]
            if (prev != null && prev == frameHash) {
                if (recycleSource && !sourceBitmap.isRecycled) {
                    sourceBitmap.recycle()
                }
                onUnchanged?.invoke()
                return
            }
        }
        if (frameHash != 0L) {
            lastFrameHashes[channelKey] = frameHash
        }

        val workingBitmap = try {
            val x = cropRect.left.coerceIn(0, srcW - 1)
            val y = cropRect.top.coerceIn(0, srcH - 1)
            val cropW = cropRect.width().coerceIn(1, srcW - x)
            val cropH = cropRect.height().coerceIn(1, srcH - y)
            val needsCrop = (region != null && region.isValid()) && (x != 0 || y != 0 || cropW != srcW || cropH != srcH)
            val needsScale = cropW > MAX_OCR_WIDTH

            when {
                !needsCrop && !needsScale -> sourceBitmap
                !needsScale -> Bitmap.createBitmap(sourceBitmap, x, y, cropW, cropH)
                else -> {
                    val ratio = MAX_OCR_WIDTH.toFloat() / cropW.toFloat()
                    synchronized(scaleMatrix) {
                        scaleMatrix.reset()
                        scaleMatrix.postScale(ratio, ratio)
                        Bitmap.createBitmap(sourceBitmap, x, y, cropW, cropH, scaleMatrix, false)
                    }
                }
            }.also { result ->
                if (recycleSource && result !== sourceBitmap && !sourceBitmap.isRecycled) {
                    sourceBitmap.recycle()
                }
            }
        } catch (_: Throwable) {
            if (recycleSource && !sourceBitmap.isRecycled) sourceBitmap.recycle()
            onParsed(emptyList())
            return
        }

        val scaleX = workingBitmap.width.toFloat() / cropRect.width().coerceAtLeast(1).toFloat()
        val scaleY = workingBitmap.height.toFloat() / cropRect.height().coerceAtLeast(1).toFloat()

        val image = try {
            InputImage.fromBitmap(workingBitmap, 0)
        } catch (_: Throwable) {
            if ((recycleSource || workingBitmap !== sourceBitmap) && !workingBitmap.isRecycled) {
                workingBitmap.recycle()
            }
            onParsed(emptyList())
            return
        }

        try {
            getRecognizer().process(image)
                .addOnSuccessListener { visionText ->
                    val blockLinesList = ArrayList<List<String>>(visionText.textBlocks.size)
                    for (block in visionText.textBlocks) {
                        val keptLines = ArrayList<String>(block.lines.size)
                        for (line in block.lines) {
                            val txt = line.text.trim()
                            if (txt.isEmpty()) continue
                            val box = line.boundingBox
                            if (box != null && excludedScreenRects.isNotEmpty()) {
                                val screenX = (cropRect.left + (box.centerX() / scaleX)).toInt()
                                val screenY = (cropRect.top + (box.centerY() / scaleY)).toInt()
                                var insideOwnOverlay = false
                                for (rIdx in excludedScreenRects.indices) {
                                    if (excludedScreenRects[rIdx].contains(screenX, screenY)) {
                                        insideOwnOverlay = true
                                        break
                                    }
                                }
                                if (insideOwnOverlay) continue
                            }
                            keptLines.add(txt)
                        }
                        if (keptLines.isNotEmpty()) {
                            blockLinesList.add(keptLines)
                        }
                    }
                    if ((recycleSource || workingBitmap !== sourceBitmap) && !workingBitmap.isRecycled) {
                        workingBitmap.recycle()
                    }
                    onParsed(blockLinesList)
                }
                .addOnFailureListener {
                    if ((recycleSource || workingBitmap !== sourceBitmap) && !workingBitmap.isRecycled) {
                        workingBitmap.recycle()
                    }
                    onParsed(emptyList())
                }
        } catch (_: Throwable) {
            if ((recycleSource || workingBitmap !== sourceBitmap) && !workingBitmap.isRecycled) {
                workingBitmap.recycle()
            }
            onParsed(emptyList())
        }
    }
}
