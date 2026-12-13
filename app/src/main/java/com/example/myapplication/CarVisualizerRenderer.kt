package com.example.bleaudioviz

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.Surface
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Renders an old-school segmented gradient spectrum visualizer with floating peak-hold
 * caps and Now Playing track metadata at ~60fps onto Android Auto's Navigation Surface.
 */
class CarVisualizerRenderer(
    private val context: Context,
    initialBandCount: Int = DEFAULT_CAR_BANDS
) : SurfaceCallback {

    companion object {
        const val DEFAULT_CAR_BANDS = 24
        const val HIGH_RES_CAR_BANDS = NUM_BANDS
    }

    private val surfaceLock = Any()
    private var surface: Surface? = null
    private var width = 0
    private var height = 0
    private var visibleArea = Rect()
    private var stableArea = Rect()
    private var executor: ScheduledExecutorService? = null

    @Volatile
    var bandCount: Int = initialBandCount
        private set

    // Pre-allocated animation buffers (sized to max supported bands for zero GC churn)
    private val targetLevels = FloatArray(NUM_BANDS)
    private val displayLevels = FloatArray(NUM_BANDS)
    private val peakLevels = FloatArray(NUM_BANDS)
    private var frameCounter = 0L

    private val bgPaint = Paint().apply {
        color = 0xFF070A0D.toInt()
    }
    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF0E131A.toInt()
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val segmentGapPaint = Paint().apply {
        color = 0xFF070A0D.toInt()
        strokeWidth = 3f
    }
    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE6EDF3.toInt()
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE6EDF3.toInt()
        textSize = 30f
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val badgePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF00E5FF.toInt()
        textSize = 22f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.RIGHT
    }
    private val messagePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFBAC6D4.toInt()
        textSize = 28f
        textAlign = Paint.Align.CENTER
    }
    private val barRect = RectF()
    private val panelRect = RectF()

    fun setBandCount(count: Int) {
        synchronized(surfaceLock) {
            bandCount = count.coerceIn(8, NUM_BANDS)
            displayLevels.fill(0f)
            peakLevels.fill(0f)
        }
    }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        synchronized(surfaceLock) {
            surface = surfaceContainer.surface
            width = surfaceContainer.width
            height = surfaceContainer.height
            visibleArea = Rect(0, 0, width, height)
            stableArea = Rect(0, 0, width, height)
            updateGradientLocked()
        }
        AudioCaptureHub.acquire(context, AudioConsumer.ANDROID_AUTO)
        AudioCaptureHub.refreshTrackMetadata(context)
        startRenderLoop()
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) {
        synchronized(surfaceLock) {
            this.visibleArea = Rect(visibleArea)
            updateGradientLocked()
        }
    }

    override fun onStableAreaChanged(stableArea: Rect) {
        synchronized(surfaceLock) {
            this.stableArea = Rect(stableArea)
            updateGradientLocked()
        }
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        stopRenderLoop()
        AudioCaptureHub.release(AudioConsumer.ANDROID_AUTO)
        synchronized(surfaceLock) {
            surface = null
            displayLevels.fill(0f)
            peakLevels.fill(0f)
        }
    }

    private fun updateGradientLocked() {
        val area = activeDrawRectLocked()
        val bottom = area.bottom.toFloat().coerceAtLeast(area.top + 2f)
        val top = (area.top + 72f).coerceAtMost(bottom - 1f)
        barPaint.shader = LinearGradient(
            0f, bottom, 0f, top,
            intArrayOf(
                0xFF00E5FF.toInt(), // Cyan (low)
                0xFF2979FF.toInt(), // Electric blue (mid)
                0xFFFF1744.toInt()  // Red (peak)
            ),
            floatArrayOf(0f, 0.65f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun activeDrawRectLocked(): Rect {
        return if (!visibleArea.isEmpty) visibleArea else Rect(0, 0, width, height)
    }

    private fun headerRectLocked(): Rect {
        return if (!stableArea.isEmpty) stableArea else activeDrawRectLocked()
    }

    private fun startRenderLoop() {
        stopRenderLoop()
        frameCounter = 0L
        executor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "CarVizRenderThread")
        }.apply {
            scheduleWithFixedDelay({ drawFrame() }, 0, 16, TimeUnit.MILLISECONDS)
        }
    }

    private fun stopRenderLoop() {
        executor?.shutdownNow()
        executor = null
    }

    private fun drawFrame() {
        // Every ~1.5 seconds (90 frames at 60fps), refresh Now Playing track & retry audio if permission was just granted
        if (frameCounter % 90L == 0L) {
            AudioCaptureHub.refreshTrackMetadata(context)
            if (!AudioCaptureHub.isCapturing && AudioCaptureHub.hasAudioPermission(context)) {
                AudioCaptureHub.retryIfNeeded(context)
            }
        }
        frameCounter++

        synchronized(surfaceLock) {
            val s = surface ?: return
            if (!s.isValid || width <= 0 || height <= 0) return

            val canvas: Canvas = try {
                s.lockHardwareCanvas()
            } catch (_: Exception) {
                try {
                    s.lockCanvas(null)
                } catch (_: Exception) {
                    return
                }
            } ?: return

            try {
                renderSceneLocked(canvas)
            } finally {
                try {
                    s.unlockCanvasAndPost(canvas)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun renderSceneLocked(canvas: Canvas) {
        // Full dark backdrop
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        val drawArea = activeDrawRectLocked()
        val headerArea = headerRectLocked()

        val padX = 28f
        val padTop = 18f
        val padBottom = 24f
        val headerHeight = 46f

        val headerLeft = max(drawArea.left, headerArea.left) + padX
        val headerRight = minOf(drawArea.right, headerArea.right) - padX
        val headerTop = max(drawArea.top, headerArea.top) + padTop

        val count = bandCount
        val modeLabel = if (AudioCaptureHub.sourceMode == AudioSourceMode.OUTPUT_MIX) "MIX" else "MIC"
        val bleSuffix = if (BleVizService.uiState.value.isConnected) " • BLE" else ""
        val badgeText = String.format(
            Locale.US,
            "%s • %dB • %.1fx%s",
            modeLabel,
            count,
            AudioCaptureHub.sensitivity,
            bleSuffix
        )

        val badgeWidth = badgePaint.measureText(badgeText)
        val titleMaxWidth = (headerRight - headerLeft - badgeWidth - 24f).coerceAtLeast(60f)
        val rawTitle = AudioCaptureHub.currentTrack.ifBlank { "Old School BLE Visualizer" }
        val ellipsizedTitle = TextUtils.ellipsize(
            rawTitle,
            titlePaint,
            titleMaxWidth,
            TextUtils.TruncateAt.END
        ).toString()

        val headerBaseline = headerTop + 28f
        canvas.drawText(ellipsizedTitle, headerLeft, headerBaseline, titlePaint)
        canvas.drawText(badgeText, headerRight, headerBaseline, badgePaint)

        val panelLeft = drawArea.left + padX
        val panelRight = drawArea.right - padX
        val panelTop = (headerTop + headerHeight).coerceAtMost(drawArea.bottom - 40f)
        val panelBottom = drawArea.bottom - padBottom
        if (panelRight <= panelLeft + 20f || panelBottom <= panelTop + 20f) return

        // Subtle recessed display panel
        panelRect.set(panelLeft, panelTop, panelRight, panelBottom)
        canvas.drawRoundRect(panelRect, 14f, 14f, panelPaint)

        // Show friendly permission / error banner if capture cannot run
        if (!AudioCaptureHub.isCapturing) {
            val msg = if (!AudioCaptureHub.hasAudioPermission(context)) {
                "Open Old School BLE Visualizer on your phone to grant Microphone permission"
            } else {
                AudioCaptureHub.lastError ?: "Waiting for audio..."
            }
            val cx = (panelLeft + panelRight) * 0.5f
            val cy = (panelTop + panelBottom) * 0.5f + 10f
            val clippedMsg = TextUtils.ellipsize(
                msg,
                messagePaint,
                (panelRight - panelLeft - 48f).coerceAtLeast(100f),
                TextUtils.TruncateAt.END
            ).toString()
            canvas.drawText(clippedMsg, cx, cy, messagePaint)
            return
        }

        // Resample latest 64-band FFT frame into active car bar count & animate smoothly at 60fps
        SpectrumProcessor.resampleBands(AudioCaptureHub.latestBands, count, targetLevels)

        val innerPadX = 16f
        val innerPadY = 16f
        val barsLeft = panelLeft + innerPadX
        val barsRight = panelRight - innerPadX
        val barsTop = panelTop + innerPadY
        val barsBottom = panelBottom - innerPadY
        val barsHeight = (barsBottom - barsTop).coerceAtLeast(10f)
        val totalWidth = (barsRight - barsLeft).coerceAtLeast(10f)

        val gap = if (count > 32) 3f else 10f
        val barWidth = ((totalWidth - gap * (count - 1)) / count).coerceAtLeast(2f)
        val cornerRadius = if (count > 32) 2f else 5f
        val peakHeight = if (count > 32) 4f else 6f

        for (i in 0 until count) {
            val target = targetLevels[i]
            val current = displayLevels[i]
            val next = if (target > current) {
                current + (target - current) * 0.55f
            } else {
                max(0f, current - 0.032f)
            }
            displayLevels[i] = next

            val peak = if (next >= peakLevels[i]) {
                next
            } else {
                max(next, peakLevels[i] - 0.011f)
            }
            peakLevels[i] = peak

            val left = barsLeft + i * (barWidth + gap)
            val right = left + barWidth
            val barH = (next * barsHeight).coerceAtLeast(4f)
            barRect.set(left, barsBottom - barH, right, barsBottom)
            canvas.drawRoundRect(barRect, cornerRadius, cornerRadius, barPaint)

            // Floating peak-hold cap
            if (peak > 0.02f) {
                val peakY = (barsBottom - (peak * barsHeight)).coerceAtLeast(barsTop + peakHeight)
                canvas.drawRoundRect(
                    left,
                    peakY - peakHeight,
                    right,
                    peakY,
                    2f,
                    2f,
                    peakPaint
                )
            }
        }

        // Retro segmented LED horizontal scanline gaps across the bars
        val segmentStep = 14f
        var y = barsBottom - segmentStep
        while (y > barsTop) {
            canvas.drawLine(barsLeft, y, barsRight, y, segmentGapPaint)
            y -= segmentStep
        }

        // Helpful hint when Android Auto REMOTE_SUBMIX audio started before session detection
        if (AudioCaptureHub.isMusicPlayingButSilent(context)) {
            val hint = if (AudioCaptureHub.activeVisualizerSessionId == 0) {
                "Mix waiting for car audio session — pause & play music once, or tap Mic"
            } else {
                "Audio stream blocked by DRM/offload — tap Mic mode"
            }
            val cx = (panelLeft + panelRight) * 0.5f
            val cy = (panelTop + panelBottom) * 0.5f + 10f
            val clippedHint = TextUtils.ellipsize(
                hint,
                messagePaint,
                (panelRight - panelLeft - 48f).coerceAtLeast(100f),
                TextUtils.TruncateAt.END
            ).toString()
            canvas.drawText(clippedHint, cx, cy, messagePaint)
        }
    }
}
