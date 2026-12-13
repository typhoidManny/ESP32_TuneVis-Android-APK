package com.example.bleaudioviz

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import androidx.car.app.AppManager
import androidx.car.app.CarAppService
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.validation.HostValidator
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import java.util.Locale
import kotlin.math.abs

class VisualizerCarAppService : CarAppService() {

    @SuppressLint("PrivateResource")
    override fun createHostValidator(): HostValidator {
        return if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
                .build()
        }
    }

    override fun onCreateSession(): Session = VisualizerCarSession()
}

class VisualizerCarSession : Session() {
    private var renderer: CarVisualizerRenderer? = null

    override fun onCreateScreen(intent: Intent): Screen {
        val surfaceRenderer = CarVisualizerRenderer(carContext)
        renderer = surfaceRenderer
        carContext.getCarService(AppManager::class.java).setSurfaceCallback(surfaceRenderer)
        return VisualizerCarScreen(carContext, surfaceRenderer)
    }
}

class VisualizerCarScreen(
    carContext: CarContext,
    private val renderer: CarVisualizerRenderer
) : Screen(carContext) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sensitivitySteps = floatArrayOf(1.0f, 1.5f, 2.0f, 0.75f)

    @Volatile
    private var lastRenderedMode: AudioSourceMode = AudioCaptureHub.sourceMode

    @Volatile
    private var lastRenderedSensitivity: Float = AudioCaptureHub.sensitivity

    @Volatile
    private var lastRenderedPlaying: Boolean = AudioCaptureHub.isMediaPlaying

    private val hubStateListener: () -> Unit = {
        val modeChanged = AudioCaptureHub.sourceMode != lastRenderedMode
        val sensChanged = abs(AudioCaptureHub.sensitivity - lastRenderedSensitivity) >= 0.05f
        val playingChanged = AudioCaptureHub.isMediaPlaying != lastRenderedPlaying
        if (modeChanged || sensChanged || playingChanged) {
            mainHandler.post { invalidate() }
        }
    }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                AudioCaptureHub.addStateListener(hubStateListener)
            }

            override fun onStop(owner: LifecycleOwner) {
                AudioCaptureHub.removeStateListener(hubStateListener)
            }
        })
    }

    private fun carIcon(resId: Int): CarIcon {
        return CarIcon.Builder(IconCompat.createWithResource(carContext, resId))
            .setTint(CarColor.DEFAULT)
            .build()
    }

    override fun onGetTemplate(): Template {
        val currentMode = AudioCaptureHub.sourceMode
        val currentSensitivity = AudioCaptureHub.sensitivity
        val isPlaying = AudioCaptureHub.isMediaPlaying
        lastRenderedMode = currentMode
        lastRenderedSensitivity = currentSensitivity
        lastRenderedPlaying = isPlaying

        val modeTitle = if (currentMode == AudioSourceMode.OUTPUT_MIX) "Mix" else "Mic"
        val bandsTitle = "${renderer.bandCount}B"
        val sensTitle = String.format(Locale.US, "%.1fx", currentSensitivity)

        val actionStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle(modeTitle)
                    .setOnClickListener {
                        val nextMode = if (AudioCaptureHub.sourceMode == AudioSourceMode.OUTPUT_MIX) {
                            AudioSourceMode.MICROPHONE
                        } else {
                            AudioSourceMode.OUTPUT_MIX
                        }
                        AudioCaptureHub.updateConfig(
                            context = carContext,
                            newSourceMode = nextMode
                        )
                        invalidate()
                    }
                    .build()
            )
            .addAction(
                Action.Builder()
                    .setTitle(bandsTitle)
                    .setOnClickListener {
                        val nextBands = if (renderer.bandCount == CarVisualizerRenderer.DEFAULT_CAR_BANDS) {
                            CarVisualizerRenderer.HIGH_RES_CAR_BANDS
                        } else {
                            CarVisualizerRenderer.DEFAULT_CAR_BANDS
                        }
                        renderer.setBandCount(nextBands)
                        invalidate()
                    }
                    .build()
            )
            .addAction(
                Action.Builder()
                    .setTitle(sensTitle)
                    .setOnClickListener {
                        val cur = AudioCaptureHub.sensitivity
                        val nextIndex = sensitivitySteps.indexOfFirst { abs(it - cur) < 0.12f }
                        val nextSens = sensitivitySteps[(nextIndex + 1) % sensitivitySteps.size]
                        AudioCaptureHub.updateConfig(
                            context = carContext,
                            newSensitivity = nextSens
                        )
                        invalidate()
                    }
                    .build()
            )
            .addAction(
                Action.Builder()
                    .setTitle("Close")
                    .setOnClickListener { carContext.finishCarApp() }
                    .build()
            )
            .build()

        val templateBuilder = NavigationTemplate.Builder()
            .setActionStrip(actionStrip)

        if (carContext.carAppApiLevel >= 2) {
            val playPauseRes = if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow
            val mediaStrip = ActionStrip.Builder()
                .addAction(
                    Action.Builder()
                        .setIcon(carIcon(R.drawable.ic_skip_previous))
                        .setOnClickListener {
                            AudioCaptureHub.sendMediaCommand(carContext, MediaCommand.PREVIOUS)
                        }
                        .build()
                )
                .addAction(
                    Action.Builder()
                        .setIcon(carIcon(playPauseRes))
                        .setOnClickListener {
                            AudioCaptureHub.sendMediaCommand(carContext, MediaCommand.PLAY_PAUSE)
                        }
                        .build()
                )
                .addAction(
                    Action.Builder()
                        .setIcon(carIcon(R.drawable.ic_skip_next))
                        .setOnClickListener {
                            AudioCaptureHub.sendMediaCommand(carContext, MediaCommand.NEXT)
                        }
                        .build()
                )
                .build()
            templateBuilder.setMapActionStrip(mediaStrip)
        }

        return templateBuilder.build()
    }
}
