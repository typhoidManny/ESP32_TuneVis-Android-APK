package com.example.bleaudioviz

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaMetadata
import android.media.MediaRecorder
import android.media.audiofx.AudioEffect
import android.media.audiofx.Visualizer
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

enum class AudioSourceMode {
    OUTPUT_MIX,
    MICROPHONE;

    companion object {
        fun fromNameOrNull(name: String?): AudioSourceMode? =
            entries.firstOrNull { it.name == name }
    }
}

enum class AudioConsumer {
    BLE,
    ANDROID_AUTO
}

enum class MediaCommand {
    PREVIOUS,
    PLAY_PAUSE,
    NEXT
}

/**
 * Shared, reference-counted audio capture and FFT engine used by both
 * [BleVizService] (ESP32 64-band BLE streaming) and [VisualizerCarAppService]
 * (Android Auto 60fps surface rendering) so they never fight over Audio Session 0
 * or the Microphone when running simultaneously.
 */
object AudioCaptureHub {
    private val lock = Any()
    private val activeConsumers = mutableSetOf<AudioConsumer>()
    private val frameListeners = CopyOnWriteArraySet<(ByteArray) -> Unit>()
    private val stateListeners = CopyOnWriteArraySet<() -> Unit>()

    private val spectrumProcessor = SpectrumProcessor(NUM_BANDS)

    private var appContext: Context? = null
    private var sessionReceiverRegistered = false
    private var visualizer: Visualizer? = null
    private var audioRecord: AudioRecord? = null
    private var micThread: Thread? = null
    private val micRunning = AtomicBoolean(false)

    @Volatile
    var sourceMode: AudioSourceMode = AudioSourceMode.OUTPUT_MIX
        private set

    @Volatile
    var sensitivity: Float = 1.0f
        private set

    /** User-configured session ID (0 = auto-follow active music player session or global mix). */
    @Volatile
    var sessionId: Int = 0
        private set

    /** Most recent active player session ID reported via OPEN_AUDIO_EFFECT_CONTROL_SESSION. */
    @Volatile
    var detectedMusicSessionId: Int = 0
        private set

    /** Actual session ID currently attached to [visualizer]. */
    @Volatile
    var activeVisualizerSessionId: Int = 0
        private set

    @Volatile
    var isCapturing: Boolean = false
        private set

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var latestBands: ByteArray = ByteArray(NUM_BANDS)
        private set

    @Volatile
    var currentTrack: String = ""
        private set

    @Volatile
    var isMediaPlaying: Boolean = false
        private set

    @Volatile
    private var captureStartMs: Long = 0L

    @Volatile
    private var lastNonZeroSignalMs: Long = 0L

    val isCarActive: Boolean
        get() = synchronized(lock) { AudioConsumer.ANDROID_AUTO in activeConsumers }

    val effectiveSessionId: Int
        get() = if (sessionId > 0) sessionId else activeVisualizerSessionId

    private val audioSessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val sid = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, AudioEffect.ERROR)
            if (sid <= 0) return

            when (intent.action) {
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> {
                    var shouldNotify = false
                    synchronized(lock) {
                        appContext = context.applicationContext
                        if (detectedMusicSessionId != sid) {
                            detectedMusicSessionId = sid
                            shouldNotify = true
                        }
                        if (
                            activeConsumers.isNotEmpty() &&
                            sourceMode == AudioSourceMode.OUTPUT_MIX &&
                            sessionId == 0 &&
                            activeVisualizerSessionId != sid
                        ) {
                            startCaptureLocked(context.applicationContext)
                            shouldNotify = true
                        }
                    }
                    if (shouldNotify) notifyStateChanged()
                }

                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                    var shouldNotify = false
                    synchronized(lock) {
                        if (detectedMusicSessionId == sid) {
                            detectedMusicSessionId = 0
                            shouldNotify = true
                            if (
                                activeConsumers.isNotEmpty() &&
                                sourceMode == AudioSourceMode.OUTPUT_MIX &&
                                sessionId == 0 &&
                                activeVisualizerSessionId == sid
                            ) {
                                startCaptureLocked(context.applicationContext)
                            }
                        }
                    }
                    if (shouldNotify) notifyStateChanged()
                }
            }
        }
    }

    fun ensureSessionReceiverRegistered(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            appContext = ctx
            if (sessionReceiverRegistered) return
            val filter = IntentFilter().apply {
                addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
                addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
            }
            try {
                ContextCompat.registerReceiver(
                    ctx,
                    audioSessionReceiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED
                )
                sessionReceiverRegistered = true
            } catch (_: Exception) {
            }
        }
    }

    fun hasAudioPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Returns true when Mix mode is capturing silence for >2.5s while the system reports
     * active music playback (common on Android Auto REMOTE_SUBMIX if playback started
     * before our app observed OPEN_AUDIO_EFFECT_CONTROL_SESSION, or for DRM offload streams).
     */
    fun isMusicPlayingButSilent(context: Context): Boolean {
        if (!isCapturing || sourceMode != AudioSourceMode.OUTPUT_MIX) return false
        val now = System.currentTimeMillis()
        if ((now - captureStartMs) < 2_500L) return false
        if ((now - lastNonZeroSignalMs) < 2_500L) return false
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return am.isMusicActive
    }

    fun addFrameListener(listener: (ByteArray) -> Unit) {
        frameListeners.add(listener)
    }

    fun removeFrameListener(listener: (ByteArray) -> Unit) {
        frameListeners.remove(listener)
    }

    fun addStateListener(listener: () -> Unit) {
        stateListeners.add(listener)
    }

    fun removeStateListener(listener: () -> Unit) {
        stateListeners.remove(listener)
    }

    fun acquire(context: Context, consumer: AudioConsumer): Boolean {
        val ctx = context.applicationContext
        ensureSessionReceiverRegistered(ctx)
        val ok: Boolean
        synchronized(lock) {
            appContext = ctx
            activeConsumers.add(consumer)
            ok = isCapturing || startCaptureLocked(ctx)
        }
        notifyStateChanged()
        return ok
    }

    fun release(consumer: AudioConsumer) {
        synchronized(lock) {
            activeConsumers.remove(consumer)
            if (activeConsumers.isEmpty()) {
                stopCaptureLocked()
                latestBands = ByteArray(NUM_BANDS)
                lastError = null
            }
        }
        notifyStateChanged()
    }

    fun retryIfNeeded(context: Context): Boolean {
        val ctx = context.applicationContext
        ensureSessionReceiverRegistered(ctx)
        val started: Boolean
        synchronized(lock) {
            appContext = ctx
            if (activeConsumers.isEmpty()) return false
            if (isCapturing) return true
            started = startCaptureLocked(ctx)
        }
        notifyStateChanged()
        return started
    }

    fun updateConfig(
        context: Context,
        newSourceMode: AudioSourceMode = sourceMode,
        newSensitivity: Float = sensitivity,
        newSessionId: Int = sessionId
    ) {
        val ctx = context.applicationContext
        ensureSessionReceiverRegistered(ctx)
        synchronized(lock) {
            appContext = ctx
            val restartNeeded = (newSourceMode != sourceMode) ||
                ((newSourceMode == AudioSourceMode.OUTPUT_MIX) && (newSessionId != sessionId))
            sourceMode = newSourceMode
            sensitivity = newSensitivity.coerceIn(0.5f, 2.5f)
            sessionId = newSessionId

            if (restartNeeded && activeConsumers.isNotEmpty()) {
                startCaptureLocked(ctx)
            }
        }
        notifyStateChanged()
    }

    /**
     * Reads active media session metadata and playback state via [MediaNotificationListener]
     * (falling back to [AudioManager.isMusicActive] for playback state if Notification Access
     * has not been granted).
     * Returns cleaned ASCII `"Title - Artist"`, `""` if no active media,
     * or `null` if Notification Access has not been granted.
     */
    fun refreshTrackMetadata(context: Context): String? {
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        val listener = ComponentName(context, MediaNotificationListener::class.java)

        val controllers = try {
            msm?.getActiveSessions(listener)
        } catch (_: SecurityException) {
            null
        }

        if (controllers == null) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val playing = am?.isMusicActive == true
            if (playing != isMediaPlaying) {
                isMediaPlaying = playing
                notifyStateChanged()
            }
            return null
        }

        val activeController = controllers.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: controllers.firstOrNull()

        val playing = activeController?.playbackState?.state == PlaybackState.STATE_PLAYING
        val meta = activeController?.metadata
        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()

        val raw = when {
            title.isNotEmpty() && artist.isNotEmpty() -> "$title - $artist"
            title.isNotEmpty() -> title
            else -> ""
        }

        // Strip non-ASCII chars so Adafruit_GFX and car headers stay clean
        val clean = raw.replace(Regex("[^\\x20-\\x7E]"), "").take(120)
        var changed = false
        if (clean != currentTrack) {
            currentTrack = clean
            changed = true
        }
        if (playing != isMediaPlaying) {
            isMediaPlaying = playing
            changed = true
        }
        if (changed) {
            notifyStateChanged()
        }
        return clean
    }

    /**
     * Sends Previous / Play-Pause / Next commands to the currently active media player
     * (Spotify, YouTube Music, etc.) using [MediaController.TransportControls] when
     * Notification Access is granted, or [AudioManager.dispatchMediaKeyEvent] otherwise.
     */
    fun sendMediaCommand(context: Context, command: MediaCommand) {
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        val listener = ComponentName(context, MediaNotificationListener::class.java)

        val controllers = try {
            msm?.getActiveSessions(listener)
        } catch (_: SecurityException) {
            null
        }

        val controller = controllers?.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: controllers?.firstOrNull()

        if (controller != null) {
            val controls = controller.transportControls
            when (command) {
                MediaCommand.PREVIOUS -> controls.skipToPrevious()
                MediaCommand.NEXT -> controls.skipToNext()
                MediaCommand.PLAY_PAUSE -> {
                    val wasPlaying = controller.playbackState?.state == PlaybackState.STATE_PLAYING
                    if (wasPlaying) {
                        controls.pause()
                    } else {
                        controls.play()
                    }
                    isMediaPlaying = !wasPlaying
                    notifyStateChanged()
                }
            }
            return
        }

        // Fallback when Notification Access is not granted: dispatch system media key events
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val keyCode = when (command) {
            MediaCommand.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            MediaCommand.PLAY_PAUSE -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            MediaCommand.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
        }
        val eventTime = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0))
        am.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0))
        if (command == MediaCommand.PLAY_PAUSE) {
            isMediaPlaying = !isMediaPlaying
            notifyStateChanged()
        }
    }

    private fun startCaptureLocked(context: Context): Boolean {
        stopCaptureLocked()
        if (!hasAudioPermission(context)) {
            lastError = "Microphone permission required to visualize audio"
            isCapturing = false
            return false
        }

        spectrumProcessor.reset()
        lastError = null
        captureStartMs = System.currentTimeMillis()
        lastNonZeroSignalMs = 0L
        return when (sourceMode) {
            AudioSourceMode.OUTPUT_MIX -> startVisualizerAutoLocked()
            AudioSourceMode.MICROPHONE -> startMicrophoneLocked(context)
        }
    }

    private fun stopCaptureLocked() {
        try {
            visualizer?.enabled = false
            visualizer?.release()
        } catch (_: Exception) {
        }
        visualizer = null
        activeVisualizerSessionId = 0

        micRunning.set(false)
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null
        micThread?.interrupt()
        micThread = null
        isCapturing = false
    }

    private fun startVisualizerAutoLocked(): Boolean {
        val preferredSession = if (sessionId > 0) sessionId else detectedMusicSessionId
        if (preferredSession > 0) {
            if (startVisualizerLocked(preferredSession)) {
                return true
            }
            // Fall back to global output mix (0) if the detected session is stale
            if (sessionId == 0) {
                detectedMusicSessionId = 0
            }
        }
        return startVisualizerLocked(0)
    }

    private fun startVisualizerLocked(audioSessionId: Int): Boolean {
        return try {
            val viz = Visualizer(audioSessionId).apply {
                captureSize = Visualizer.getCaptureSizeRange()[1]
                scalingMode = Visualizer.SCALING_MODE_NORMALIZED
                setDataCaptureListener(
                    object : Visualizer.OnDataCaptureListener {
                        override fun onWaveFormDataCapture(
                            v: Visualizer?,
                            waveform: ByteArray?,
                            samplingRate: Int
                        ) {
                        }

                        override fun onFftDataCapture(
                            v: Visualizer?,
                            fft: ByteArray?,
                            samplingRate: Int
                        ) {
                            if (fft == null) return
                            val bands = spectrumProcessor.computeFromVisualizerFft(
                                fft = fft,
                                samplingRateRaw = samplingRate,
                                sensitivity = sensitivity
                            )
                            publishBands(bands)
                        }
                    },
                    Visualizer.getMaxCaptureRate(),
                    false,
                    true
                )
                enabled = true
            }
            visualizer = viz
            activeVisualizerSessionId = audioSessionId
            isCapturing = true
            lastError = null
            true
        } catch (_: SecurityException) {
            lastError = "Audio permission denied for Visualizer"
            isCapturing = false
            false
        } catch (e: Exception) {
            lastError = "Visualizer error: ${e.message}"
            isCapturing = false
            false
        }
    }

    private fun startMicrophoneLocked(context: Context): Boolean {
        val sampleRate = 44_100
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            lastError = "Microphone unavailable (buffer error $minBuf)"
            isCapturing = false
            return false
        }

        val bufferSizeBytes = maxOf(minBuf * 2, 1024 * 2 * 2)
        val recorder = try {
            if (!hasAudioPermission(context)) {
                lastError = "Microphone permission required"
                isCapturing = false
                return false
            }
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSizeBytes
            )
        } catch (_: SecurityException) {
            lastError = "Microphone permission denied"
            isCapturing = false
            return false
        } catch (e: Exception) {
            lastError = "Mic init error: ${e.message}"
            isCapturing = false
            return false
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            lastError = "Microphone failed to initialize"
            isCapturing = false
            return false
        }

        audioRecord = recorder
        micRunning.set(true)
        try {
            recorder.startRecording()
        } catch (_: SecurityException) {
            recorder.release()
            audioRecord = null
            micRunning.set(false)
            lastError = "Microphone permission revoked"
            isCapturing = false
            return false
        }

        val worker = Thread(
            {
                val pcm = ShortArray(1024)
                while (micRunning.get() && !Thread.currentThread().isInterrupted) {
                    val read = recorder.read(pcm, 0, pcm.size)
                    if (read > 0) {
                        val bands = spectrumProcessor.computeFromPcm(
                            pcm = pcm,
                            sampleCount = read,
                            sampleRateHz = sampleRate.toDouble(),
                            sensitivity = sensitivity
                        )
                        publishBands(bands)
                    }
                }
            },
            "MicFftThread"
        )
        micThread = worker
        worker.start()

        isCapturing = true
        lastError = null
        return true
    }

    private fun publishBands(bands: ByteArray) {
        var hasSignal = false
        for (b in bands) {
            if ((b.toInt() and 0xFF) > 4) {
                hasSignal = true
                break
            }
        }
        if (hasSignal) {
            lastNonZeroSignalMs = System.currentTimeMillis()
        }
        latestBands = bands
        for (listener in frameListeners) {
            listener(bands)
        }
    }

    private fun notifyStateChanged() {
        for (listener in stateListeners) {
            listener()
        }
    }
}
