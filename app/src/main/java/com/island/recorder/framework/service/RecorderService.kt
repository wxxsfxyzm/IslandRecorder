package com.island.recorder.framework.service

import android.Manifest
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.view.Display
import com.island.recorder.R
import com.island.recorder.core.audio.AudioRecorder
import com.island.recorder.core.codec.AudioEncoder
import com.island.recorder.core.codec.MediaMuxerWrapper
import com.island.recorder.core.codec.VideoEncoder
import com.island.recorder.core.projection.ScreenCaptureManager
import com.island.recorder.domain.recording.model.AudioSource
import com.island.recorder.domain.recording.model.RecordingOutput
import com.island.recorder.domain.recording.model.RecordingSettings
import com.island.recorder.domain.recording.model.RecordingState
import com.island.recorder.domain.recording.model.ScreenOrientation
import com.island.recorder.domain.recording.model.TileStyle
import com.island.recorder.domain.recording.provider.RecordingStorageProvider
import com.island.recorder.framework.notification.RecordingNotificationManager
import com.island.recorder.framework.notification.RecordingSavedNotificationManager
import com.island.recorder.framework.privileged.core.infrastructure.lifecycle.RecordingRootProcessSession
import com.island.recorder.framework.privileged.provider.PrivilegedOperationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import org.koin.core.parameter.parametersOf
import timber.log.Timber
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

/**
 * Foreground service that manages the screen recording process
 */
class RecorderService : Service() {

    private val binder = RecorderBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val privilegedOperations: PrivilegedOperationProvider by inject()
    private val rootProcessSession: RecordingRootProcessSession by inject()
    private val appScope: CoroutineScope by inject()
    private val recordingStorageProvider: RecordingStorageProvider by inject()

    private val recordingNotificationManager: RecordingNotificationManager by inject()
    private val recordingSavedNotificationManager by lazy {
        RecordingSavedNotificationManager(this)
    }
    private val screenCaptureManager: ScreenCaptureManager by inject()

    private var videoEncoder: VideoEncoder? = null
    private var audioEncoder: AudioEncoder? = null
    private var audioRecorder: AudioRecorder? = null

    private var muxer: MediaMuxerWrapper? = null
    private var recordingOutput: RecordingOutput? = null
    private var startJob: Job? = null
    private var recordingJob: Job? = null
    private var audioJob: Job? = null
    private var cleanupJob: Job? = null

    private var startTime: Long = 0
    private var startupTraceStartElapsedMs: Long = 0
    private var captureStartElapsedMs: Long = 0
    private var pausedDuration: Long = 0
    private var pauseStartTime: Long = 0
    private var currentSettings: RecordingSettings? = null
    private var touchVisualizationEnabled = false
    private var screenShareProtectionDisabledForRecording = false
    private var stopOnLockScreen = false

    private var lastHdrState = false
    private var videoFpsWindowStartUs = -1L
    private var lastVideoPresentationTimeUs = -1L
    private var videoFramesInWindow = 0
    private var videoMinDeltaUs = Long.MAX_VALUE
    private var videoMaxDeltaUs = 0L
    private var videoTotalFrames = 0L
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                checkHdrState()
            }
        }
    }
    private val lockScreenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                stopRecordingOnLockScreen("screen_off")
            }
        }
    }

    companion object {
        const val ACTION_START_RECORDING = "com.island.recorder.START_RECORDING"
        const val ACTION_STOP_RECORDING = "com.island.recorder.STOP_RECORDING"
        const val ACTION_PAUSE_RECORDING = "com.island.recorder.PAUSE_RECORDING"
        const val ACTION_RESUME_RECORDING = "com.island.recorder.RESUME_RECORDING"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_SETTINGS = "settings"
        const val EXTRA_START_WITH_COUNTDOWN = "start_with_countdown"
        const val DIAGNOSTIC_FPS_TAG = "IR-Fps"
        const val STARTUP_TIMING_TAG = "IR-Startup"
        const val VIDEO_FPS_LOG_WINDOW_US = 2_000_000L
        private const val START_COUNTDOWN_MS = 3_000L

        private val _recordingState = MutableStateFlow<RecordingState>(RecordingState.Idle)
        val recordingState: StateFlow<RecordingState> = _recordingState.asStateFlow()

        fun requestTileRefresh(context: Context) {
            TileService.requestListeningState(
                context,
                ComponentName(context, QuickTileService::class.java)
            )
        }
    }

    override fun onCreate() {
        super.onCreate()
        val displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        displayManager.registerDisplayListener(displayListener, null)
        registerLockScreenMonitoring()

        Timber.d("RecorderService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_RECORDING -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                val settings =
                    intent.getParcelableExtra(EXTRA_SETTINGS, RecordingSettings::class.java)

                if (resultData != null && settings != null) {
                    startRecording(
                        resultCode,
                        resultData,
                        settings,
                        intent.getBooleanExtra(EXTRA_START_WITH_COUNTDOWN, false)
                    )
                } else {
                    appScope.launch(Dispatchers.IO) {
                        rootProcessSession.releaseRecorderService()
                    }
                    stopSelf()
                }
            }

            ACTION_STOP_RECORDING -> stopRecording()
            ACTION_PAUSE_RECORDING -> pauseRecording()
            ACTION_RESUME_RECORDING -> resumeRecording()
        }

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    private fun startRecording(
        resultCode: Int,
        data: Intent,
        settings: RecordingSettings,
        startWithCountdown: Boolean
    ) {
        val startupStartElapsedMs = SystemClock.elapsedRealtime()
        var lastStartupMarkElapsedMs = startupStartElapsedMs
        startupTraceStartElapsedMs = startupStartElapsedMs
        captureStartElapsedMs = 0L

        fun logStartupStep(step: String) {
            val now = SystemClock.elapsedRealtime()
            Timber.tag(STARTUP_TIMING_TAG).d(
                "$step deltaMs=${now - lastStartupMarkElapsedMs} " +
                    "totalMs=${now - startupStartElapsedMs}"
            )
            lastStartupMarkElapsedMs = now
        }

        logStartupStep("startRecording entered")

        if (_recordingState.value !is RecordingState.Idle) {
            Timber.w("Recording already in progress")
            return
        }
        if (cleanupJob?.isActive == true) {
            Timber.w("Recording cleanup is still in progress")
            return
        }
        if (settings.audioSource.usesMicrophone() && !hasRecordAudioPermission()) {
            Timber.e("RECORD_AUDIO is required for ${settings.audioSource}")
            _recordingState.value =
                RecordingState.Error(getString(R.string.permission_audio_required))
            requestTileRefresh(this)
            stopSelf()
            return
        }
        currentSettings = settings
        stopOnLockScreen = settings.stopOnLockScreen

        _recordingState.value = if (startWithCountdown) {
            RecordingState.Countdown
        } else {
            RecordingState.Processing(0)
        }
        requestTileRefresh(this)

        startJob = serviceScope.launch {
            try {
                var countdownDeadline: Long? = null
                // Start foreground service on the main thread after firewall preparation.
                var foregroundServiceType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                if (settings.audioSource.usesMicrophone()) {
                    foregroundServiceType =
                        foregroundServiceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                recordingNotificationManager.runWithSuperIslandBypass(
                    bypass = settings.bypassFocusIsland
                ) {
                    withContext(Dispatchers.Main) {
                        countdownDeadline = if (startWithCountdown) {
                            SystemClock.elapsedRealtime() + START_COUNTDOWN_MS
                        } else {
                            null
                        }
                        val notification = recordingNotificationManager.createRecordingNotification(
                            0L,
                            tileStyle = settings.tileStyle,
                            bypass = settings.bypassFocusIsland,
                            countdownEndsAtMs = if (startWithCountdown) {
                                System.currentTimeMillis() + START_COUNTDOWN_MS
                            } else {
                                null
                            }
                        )
                        logStartupStep("notification created")
                        startForeground(
                            RecordingNotificationManager.NOTIFICATION_ID,
                            notification,
                            foregroundServiceType
                        )
                    }
                }
                logStartupStep("startForeground completed")

                // Preserve legacy startup order. HyperOS 4 checks its AppOp before starting projection.
                if (!privilegedOperations.usesPersistentScreenShareProtectionBypass) {
                    val initialized = withContext(Dispatchers.Main) {
                        screenCaptureManager.initializeProjection(resultCode, data)
                    }
                    if (!initialized) {
                        _recordingState.value =
                            RecordingState.Error(getString(R.string.error_screen_capture))
                        requestTileRefresh(this@RecorderService)
                        withContext(Dispatchers.Main) { stopSelf() }
                        return@launch
                    }
                    logStartupStep("mediaProjection initialized")
                }

                countdownDeadline?.let { deadline ->
                    delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
                    val canStart = withContext(Dispatchers.Main) {
                        if (_recordingState.value != RecordingState.Countdown) {
                            false
                        } else {
                            _recordingState.value = RecordingState.Processing(0)
                            requestTileRefresh(this@RecorderService)
                            true
                        }
                    }
                    if (!canStart) return@launch
                    logStartupStep("countdown completed")
                }
                if (privilegedOperations.usesPersistentScreenShareProtectionBypass) {
                    // The OS4 switch is the actual AppOp, independent of the legacy DataStore setting.
                    val bypassed = withContext(Dispatchers.IO) {
                        privilegedOperations.readPersistentScreenShareProtectionBypass()
                    }
                    Timber.tag(STARTUP_TIMING_TAG).i(
                        "HyperOS 4 screen share protection before recording: bypassed=$bypassed"
                    )
                    if (bypassed == null) {
                        Timber.w("Unable to check HyperOS 4 screen share protection with selected authorizer")
                    }
                    val initialized = withContext(Dispatchers.Main) {
                        screenCaptureManager.initializeProjection(resultCode, data)
                    }
                    if (!initialized) {
                        _recordingState.value =
                            RecordingState.Error(getString(R.string.error_screen_capture))
                        requestTileRefresh(this@RecorderService)
                        withContext(Dispatchers.Main) { stopSelf() }
                        return@launch
                    }
                    logStartupStep("mediaProjection initialized")
                }

                // Root/Shizuku privileged calls may initialize app_process/binder wrappers; keep them off main.
                if (settings.showTouches) {
                    val touchVisualizationEnabled = withContext(Dispatchers.IO) {
                        privilegedOperations.setShowTouches(true)
                    }
                    logStartupStep("setShowTouches completed success=$touchVisualizationEnabled")
                    if (touchVisualizationEnabled) {
                        this@RecorderService.touchVisualizationEnabled = true
                        Timber.d("Touch visualization enabled for recording")
                    }
                }

                if (privilegedOperations.usesPersistentScreenShareProtectionBypass) {
                    // OS4 keeps the per-app AppOp selected by the user; never changes global settings.
                    logStartupStep("HyperOS 4 persistent screen share protection state retained")
                } else if (settings.bypassScreenShareProtection) {
                    val screenShareProtectionEnabled = withContext(Dispatchers.IO) {
                        privilegedOperations.isScreenShareProtectionEnabled()
                    }
                    Timber.tag(STARTUP_TIMING_TAG).i(
                        "Screen share protection before recording: " +
                            "enabled=$screenShareProtectionEnabled " +
                            "capability=${privilegedOperations.capability()}"
                    )
                    if (screenShareProtectionEnabled) {
                        val disabled = withContext(Dispatchers.IO) {
                            privilegedOperations.setScreenShareProtectionEnabled(false)
                        }
                        logStartupStep("screenShareProtection disabled success=$disabled")
                        if (disabled) {
                            screenShareProtectionDisabledForRecording = true
                            Timber.d("Screen share protection disabled for recording")
                        }
                    }
                } else {
                    Timber.tag(STARTUP_TIMING_TAG).i(
                        "Screen share protection bypass disabled in recording settings"
                    )
                }

                // Create output file
                recordingOutput = recordingStorageProvider.createRecordingOutput()
                logStartupStep("recording output created")

                // Calculate dimensions based on device screen and quality tier
                val (screenWidth, screenHeight) = screenCaptureManager.getScreenDimensions()
                val (rawW, rawH) = settings.videoQuality.computeDimensions(
                    screenWidth,
                    screenHeight
                )

                // Apply orientation override
                val (width, height) = when (settings.screenOrientation) {
                    ScreenOrientation.AUTO -> Pair(rawW, rawH)
                    ScreenOrientation.PORTRAIT -> if (rawW < rawH) Pair(rawW, rawH) else Pair(
                        rawH,
                        rawW
                    )

                    ScreenOrientation.LANDSCAPE -> if (rawW > rawH) Pair(rawW, rawH) else Pair(
                        rawH,
                        rawW
                    )
                }
                logStartupStep("recording dimensions resolved ${width}x$height")

                // Setup Audio Encoder & Recorder before screen capture starts so the video
                // writer does not sit behind audio initialization after VirtualDisplay creation.
                var audioEnabled = false
                Timber.d("Audio Source Setting: ${settings.audioSource}")

                if (settings.audioSource != AudioSource.NONE) {
                    Timber.d("Initializing audio encoder and recorder...")
                    audioEncoder = get()
                    audioEncoder?.prepare()

                    audioRecorder = get()

                    // Keep the permission check adjacent to the call site so lint can verify it,
                    // and so we still fail safely if the permission is revoked mid-session.
                    val success = if (hasRecordAudioPermission()) {
                        try {
                            audioRecorder?.start(
                                screenCaptureManager.getMediaProjection(),
                                settings.audioSource
                            ) ?: false
                        } catch (e: SecurityException) {
                            Timber.e(e, "Missing RECORD_AUDIO when starting audio recorder")
                            false
                        }
                    } else {
                        Timber.e("RECORD_AUDIO permission missing when starting audio recorder")
                        false
                    }

                    if (success) {
                        audioEnabled = true
                        Timber.d("Audio recording enabled: ${settings.audioSource}")
                    } else {
                        Timber.e(
                            "Failed to start audio recorder for source: ${settings.audioSource}"
                        )
                        audioEncoder?.release()
                        audioEncoder = null
                    }
                } else {
                    Timber.w("Audio source is NONE - no audio will be recorded")
                }
                logStartupStep("audio prepared enabled=$audioEnabled")

                // Initialize muxer before VirtualDisplay starts producing frames.
                val output = recordingOutput
                    ?: throw IllegalStateException("Recording output is unavailable")
                muxer = MediaMuxerWrapper(
                    output = output.fileDescriptor.fileDescriptor,
                    displayName = output.displayName
                ).apply {
                    prepare()
                    setAudioExpected(audioEnabled)
                }
                logStartupStep("muxer prepared")

                // Initialize encoder
                val maxRefreshRate = screenCaptureManager.getMaxRefreshRate()
                val frameRate = settings.frameRate.fps.takeIf { it > 0 } ?: maxRefreshRate
                val bitrate = settings.calculateBitrate(width, height, maxRefreshRate)
                screenCaptureManager.logDisplayDiagnostics(
                    targetFrameRate = frameRate,
                    requestedWidth = width,
                    requestedHeight = height
                )
                videoEncoder = get {
                    parametersOf(
                        width,
                        height,
                        bitrate,
                        frameRate,
                        settings.frameRate.fps.takeIf { it > 0 },
                        settings.videoCodec.mimeType,
                        settings.videoCodec.isHdrEnabled
                    )
                }

                val encoderSurface = videoEncoder?.prepare()
                logStartupStep("video encoder prepared surface=${encoderSurface != null}")
                if (encoderSurface == null) {
                    withContext(Dispatchers.Main) {
                        _recordingState.value =
                            RecordingState.Error(getString(R.string.error_encoder))
                        stopSelf()
                    }
                    return@launch
                }

                // Create virtual display as the last blocking startup step. From this point on,
                // timestamps are normalized to this start marker and drain loops begin promptly.
                val recordingStartTimestampUs = System.nanoTime() / 1000
                startTime = System.currentTimeMillis()
                captureStartElapsedMs = SystemClock.elapsedRealtime()
                muxer?.setRecordingStartTimestampUs(recordingStartTimestampUs)
                val virtualDisplay = screenCaptureManager.createVirtualDisplay(
                    encoderSurface,
                    width,
                    height,
                    screenCaptureManager.getScreenDensity()
                )

                if (virtualDisplay == null) {
                    withContext(Dispatchers.Main) {
                        _recordingState.value =
                            RecordingState.Error(getString(R.string.error_virtual_display))
                        stopSelf()
                    }
                    return@launch
                }
                videoEncoder?.requestSyncFrame()
                logStartupStep("virtualDisplay created")

                // Start recording loop
                resetVideoFpsDiagnostics()
                _recordingState.value = RecordingState.Recording(0)
                logStartupStep("state set Recording")
                requestTileRefresh(this@RecorderService)
                val bypass = settings.bypassFocusIsland
                recordingNotificationManager.updateNotification(
                    recordingNotificationManager.createRecordingNotification(
                        0L,
                        tileStyle = settings.tileStyle,
                        bypass = bypass
                    ),
                    bypass = bypass
                )

                recordingJob = serviceScope.launch {
                    recordingLoop()
                }
                logStartupStep("video loop launched")

                if (audioEnabled) {
                    audioJob = serviceScope.launch(Dispatchers.IO) {
                        audioLoop()
                    }
                    logStartupStep("audio loop launched")
                }

                Timber.d("Recording started")

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Error starting recording")
                _recordingState.value = RecordingState.Error(e.message ?: "Unknown error")
                requestTileRefresh(this@RecorderService)
                withContext(Dispatchers.Main) { stopSelf() }
            }
        }
    }

    private suspend fun recordingLoop() {
        var videoTrackAdded = false
        var waitingForFirstVideoKeyFrame = true
        var lastSyncFrameRequestElapsedMs = 0L
        var lastDurationUpdateElapsedMs = 0L

        fun updateRecordingDuration(force: Boolean = false) {
            val now = SystemClock.elapsedRealtime()
            if (!force && now - lastDurationUpdateElapsedMs < 250L) return
            if (_recordingState.value !is RecordingState.Recording) return

            val currentDuration = System.currentTimeMillis() - startTime - pausedDuration
            _recordingState.value = RecordingState.Recording(currentDuration)
            lastDurationUpdateElapsedMs = now
        }

        fun requestSyncFrameThrottled() {
            val now = SystemClock.elapsedRealtime()
            if (now - lastSyncFrameRequestElapsedMs < 250L) return

            videoEncoder?.requestSyncFrame()
            lastSyncFrameRequestElapsedMs = now
        }

        while (currentCoroutineContext().isActive) {
            val state = _recordingState.value
            if (state !is RecordingState.Recording && state !is RecordingState.Paused) break

            if (state is RecordingState.Paused) {
                // Drain encoder output and discard (don't write to muxer)
                val drainOutput = videoEncoder?.getEncodedData()
                if (drainOutput is VideoEncoder.EncoderOutput.Data) {
                    videoEncoder?.releaseOutputBuffer(drainOutput.index)
                }

                delay(10.milliseconds)
                continue
            }

            try {
                var drainedOutput = false
                var outputAvailable = true
                var outputsDrainedInBatch = 0
                while (outputAvailable && currentCoroutineContext().isActive) {
                    val output = videoEncoder?.getEncodedData(timeoutUs = 0L)
                        ?: VideoEncoder.EncoderOutput.TryAgain

                    when (output) {
                        is VideoEncoder.EncoderOutput.FormatChanged -> {
                            drainedOutput = true
                            Timber.d("Encoder format changed")
                            val format = videoEncoder?.getOutputFormat()
                            if (format != null && !videoTrackAdded) {
                                muxer?.addVideoTrack(format)
                                videoTrackAdded = true
                                videoEncoder?.requestSyncFrame()
                                Timber.d(
                                    "Video track added to muxer, HDR=${videoEncoder?.isHdrActive}"
                                )
                            } else if (format != null) {
                                // Format changed during recording - HDR state may have changed
                                Timber.d(
                                    "Format changed during recording, HDR=${videoEncoder?.isHdrActive}"
                                )
                            }
                        }

                        is VideoEncoder.EncoderOutput.Data -> {
                            drainedOutput = true
                            val (buffer, bufferInfo, bufferIndex) = output

                            if (videoTrackAdded && (bufferInfo.flags and android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                val muxerStarted = muxer?.isStarted() == true
                                val isKeyFrame =
                                    (bufferInfo.flags and android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                                if (!muxerStarted) {
                                    requestSyncFrameThrottled()
                                } else if (waitingForFirstVideoKeyFrame && !isKeyFrame) {
                                    requestSyncFrameThrottled()
                                } else {
                                    waitingForFirstVideoKeyFrame = false
                                    recordVideoFpsSample(bufferInfo)
                                    muxer?.writeVideoSample(buffer, bufferInfo)
                                }
                            }

                            videoEncoder?.releaseOutputBuffer(bufferIndex)
                        }

                        is VideoEncoder.EncoderOutput.TryAgain -> {
                            outputAvailable = false
                        }
                    }

                    if (drainedOutput) {
                        updateRecordingDuration()
                    }
                    outputsDrainedInBatch += 1
                    if (outputsDrainedInBatch >= 64) {
                        outputAvailable = false
                    }
                }

                updateRecordingDuration(force = true)

                if (drainedOutput) {
                    yield()
                } else {
                    delay(1.milliseconds)
                }

            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Error in recording loop")
                break
            }
        }
    }

    private fun resetVideoFpsDiagnostics() {
        videoFpsWindowStartUs = -1L
        lastVideoPresentationTimeUs = -1L
        videoFramesInWindow = 0
        videoMinDeltaUs = Long.MAX_VALUE
        videoMaxDeltaUs = 0L
        videoTotalFrames = 0L
    }

    private fun recordVideoFpsSample(bufferInfo: android.media.MediaCodec.BufferInfo) {
        val presentationTimeUs = bufferInfo.presentationTimeUs
        if (presentationTimeUs < 0) return

        if (videoFpsWindowStartUs < 0) {
            videoFpsWindowStartUs = presentationTimeUs
            lastVideoPresentationTimeUs = presentationTimeUs
            videoFramesInWindow = 1
            videoTotalFrames = 1
            val now = SystemClock.elapsedRealtime()
            Timber.tag(STARTUP_TIMING_TAG).d(
                "first video sample totalMs=${now - startupTraceStartElapsedMs} " +
                    "afterCaptureStartMs=${now - captureStartElapsedMs} ptsUs=$presentationTimeUs"
            )
            Timber.tag(DIAGNOSTIC_FPS_TAG).d("videoOutput firstPtsUs=$presentationTimeUs")
            return
        }

        val deltaUs = presentationTimeUs - lastVideoPresentationTimeUs
        if (deltaUs > 0) {
            videoMinDeltaUs = minOf(videoMinDeltaUs, deltaUs)
            videoMaxDeltaUs = maxOf(videoMaxDeltaUs, deltaUs)
        } else {
            Timber.tag(DIAGNOSTIC_FPS_TAG).w(
                "Non-increasing video PTS: last=$lastVideoPresentationTimeUs current=$presentationTimeUs"
            )
        }

        lastVideoPresentationTimeUs = presentationTimeUs
        videoFramesInWindow += 1
        videoTotalFrames += 1

        val windowDurationUs = presentationTimeUs - videoFpsWindowStartUs
        if (windowDurationUs < VIDEO_FPS_LOG_WINDOW_US || videoFramesInWindow < 2) return

        val frameIntervals = videoFramesInWindow - 1
        val fps = frameIntervals * 1_000_000.0 / windowDurationUs
        val avgDeltaUs = windowDurationUs.toDouble() / frameIntervals
        val minDelta = if (videoMinDeltaUs == Long.MAX_VALUE) 0L else videoMinDeltaUs

        Timber.tag(DIAGNOSTIC_FPS_TAG).d(
            String.format(
                Locale.US,
                "videoOutput windowFps=%.2f frames=%d total=%d windowUs=%d " +
                    "avgDeltaUs=%.1f minDeltaUs=%d maxDeltaUs=%d lastPtsUs=%d",
                fps,
                videoFramesInWindow,
                videoTotalFrames,
                windowDurationUs,
                avgDeltaUs,
                minDelta,
                videoMaxDeltaUs,
                presentationTimeUs
            )
        )

        videoFpsWindowStartUs = presentationTimeUs
        videoFramesInWindow = 1
        videoMinDeltaUs = Long.MAX_VALUE
        videoMaxDeltaUs = 0L
    }

    private suspend fun audioLoop() {
        var audioTrackAdded = false
        val bufferSize = audioRecorder?.getBufferSize() ?: 4096
        val audioBuffer = ByteArray(bufferSize)
        var readCount = 0
        var firstAudioReadLogged = false

        Timber.d("Starting audio loop with buffer size: $bufferSize")

        suspend fun drainAudioEncoderOutput(writeSamples: Boolean) {
            var outputAvailable = true
            while (outputAvailable && currentCoroutineContext().isActive) {
                val output = audioEncoder?.getEncodedData() ?: AudioEncoder.Output.TryAgain

                when (output) {
                    is AudioEncoder.Output.Data -> {
                        val canWriteSample =
                            writeSamples && _recordingState.value is RecordingState.Recording
                        if (canWriteSample && output.info.size > 0) {
                            if (audioTrackAdded) {
                                muxer?.writeAudioSample(output.buffer, output.info)
                            } else {
                                Timber.w(
                                    "Audio data available but track not added yet"
                                )
                            }
                        }
                        audioEncoder?.releaseOutputBuffer(output.index)
                    }

                    is AudioEncoder.Output.FormatChanged -> {
                        val format = audioEncoder?.getOutputFormat()
                        if (format != null && !audioTrackAdded) {
                            muxer?.addAudioTrack(format)
                            audioTrackAdded = true
                            val now = SystemClock.elapsedRealtime()
                            Timber.tag(STARTUP_TIMING_TAG).d(
                                "audio track added totalMs=${now - startupTraceStartElapsedMs} " +
                                    "afterCaptureStartMs=${now - captureStartElapsedMs}"
                            )
                            Timber.d("?Audio track added to muxer")
                        }
                    }

                    is AudioEncoder.Output.TryAgain -> {
                        outputAvailable = false
                    }
                }
            }
        }

        while (currentCoroutineContext().isActive) {
            val state = _recordingState.value
            if (state !is RecordingState.Recording && state !is RecordingState.Paused) break

            if (state is RecordingState.Paused) {
                // Drain recorder and encoder buffers to prevent stale samples from being written
                // with the post-resume timestamp offset.
                audioRecorder?.read(audioBuffer, bufferSize)
                drainAudioEncoderOutput(writeSamples = false)
                delay(10.milliseconds)
                continue
            }
            try {
                // 1. Read Audio
                val readResult = audioRecorder?.read(audioBuffer, bufferSize) ?: -1

                if (readResult > 0) {
                    readCount++
                    if (!firstAudioReadLogged) {
                        firstAudioReadLogged = true
                        val now = SystemClock.elapsedRealtime()
                        Timber.tag(STARTUP_TIMING_TAG).d(
                            "first audio read totalMs=${now - startupTraceStartElapsedMs} " +
                                "afterCaptureStartMs=${now - captureStartElapsedMs} " +
                                "bytes=$readResult"
                        )
                    }
                    if (readCount % 100 == 0) {
                        Timber.d("Audio read count: $readCount, bytes: $readResult")
                    }

                    val timestampUs = System.nanoTime() / 1000

                    // 2. Encode Audio
                    audioEncoder?.encode(audioBuffer, readResult, timestampUs)

                    // 3. Retrieve Encoded Data
                    drainAudioEncoderOutput(writeSamples = true)
                } else {
                    if (readCount == 0 && readResult == -1) {
                        Timber.e("Audio recorder returning -1 (no data)")
                    }
                    delay(5.milliseconds)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Error in audio loop")
                break
            }
        }

        Timber.d("Audio loop ended. Total reads: $readCount, Track added: $audioTrackAdded")
    }

    private fun pauseRecording() {
        val currentState = _recordingState.value
        if (currentState is RecordingState.Recording) {
            Timber.d("Pausing recording at duration=${currentState.durationMs}")
            pauseStartTime = System.currentTimeMillis()
            _recordingState.value = RecordingState.Paused(currentState.durationMs)
            muxer?.onPause()
            requestTileRefresh(this)

            val notification = recordingNotificationManager.createRecordingNotification(
                currentState.durationMs,
                tileStyle = currentSettings?.tileStyle ?: TileStyle.DEFAULT,
                isPaused = true,
                bypass = currentSettings?.bypassFocusIsland ?: false
            )
            recordingNotificationManager.updateNotification(
                notification,
                bypass = currentSettings?.bypassFocusIsland ?: false
            )
        } else {
            Timber.d("Ignoring pause request in state=$currentState")
        }
    }

    private fun resumeRecording() {
        val currentState = _recordingState.value
        if (currentState is RecordingState.Paused) {
            Timber.d("Resuming recording from duration=${currentState.durationMs}")
            pausedDuration += System.currentTimeMillis() - pauseStartTime
            muxer?.onResume()
            _recordingState.value = RecordingState.Recording(currentState.durationMs)
            videoEncoder?.requestSyncFrame()
            requestTileRefresh(this)

            val notification = recordingNotificationManager.createRecordingNotification(
                currentState.durationMs,
                tileStyle = currentSettings?.tileStyle ?: TileStyle.DEFAULT,
                bypass = currentSettings?.bypassFocusIsland ?: false
            )
            recordingNotificationManager.updateNotification(
                notification,
                bypass = currentSettings?.bypassFocusIsland ?: false
            )
        } else {
            Timber.d("Ignoring resume request in state=$currentState")
        }
    }

    private fun checkHdrState() {
        val displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        val display = displayManager.getDisplay(Display.DEFAULT_DISPLAY) ?: return

        val isHdr = display.mode.supportedHdrTypes.isNotEmpty()

        if (isHdr != lastHdrState) {
            lastHdrState = isHdr
            Timber.d("Dynamic content HDR state changed to: $isHdr")
            // With global HDR enabled, we stay in HLG mode to avoid glitches during transition.
        }
    }

    private fun stopRecording() {
        if (cleanupJob?.isActive == true) return
        if (_recordingState.value is RecordingState.Idle && startJob?.isActive != true) return
        Timber.d("Stopping recording")

        // Mark the service busy until cleanup finishes so quick tile starts are not dropped.
        _recordingState.value = RecordingState.Stopping
        requestTileRefresh(this)

        cleanupJob = serviceScope.launch(Dispatchers.IO) {
            startJob?.cancelAndJoin()
            startJob = null
            recordingJob?.cancelAndJoin()
            recordingJob = null
            audioJob?.cancelAndJoin()
            audioJob = null

            // Heavy cleanup must finish even if the service is being destroyed.
            withContext(NonCancellable) {
                val currentVideoEncoder = videoEncoder
                val currentAudioEncoder = audioEncoder
                val currentAudioRecorder = audioRecorder
                val currentMuxer = muxer
                val currentRecordingOutput = recordingOutput

                videoEncoder = null
                audioEncoder = null
                audioRecorder = null
                muxer = null
                recordingOutput = null
                currentSettings = null
                stopOnLockScreen = false
                startTime = 0L
                pausedDuration = 0L
                pauseStartTime = 0L

                try {
                    // Signal end of stream
                    currentVideoEncoder?.signalEndOfStream()
                    delay(100.milliseconds) // Ensure last frames are written

                    // Release resources
                    currentMuxer?.release()
                    currentVideoEncoder?.release()
                    currentAudioRecorder?.stop()
                    currentAudioEncoder?.release()
                } catch (e: Exception) {
                    Timber.e(e, "Error releasing resources")
                }
                try {
                    currentRecordingOutput?.fileDescriptor?.close()
                } catch (e: Exception) {
                    Timber.e(e, "Error closing recording output")
                }
                if (currentRecordingOutput != null) {
                    try {
                        recordingStorageProvider.finalize(currentRecordingOutput)
                    } catch (e: Exception) {
                        Timber.e(e, "Error finalizing recording output")
                    }
                    recordingSavedNotificationManager.showRecordingSavedNotification(
                        currentRecordingOutput
                    )
                }

                try {
                    screenCaptureManager.stop()
                } catch (e: Exception) {
                    Timber.e(e, "Error stopping screen capture")
                }

                // Disable touch visualization only if this service enabled it.
                if (touchVisualizationEnabled) {
                    if (privilegedOperations.setShowTouches(false)) {
                        Timber.d("Touch visualization disabled after recording")
                    }
                    touchVisualizationEnabled = false
                }

                // Restore screen share protection only if this service disabled it.
                if (screenShareProtectionDisabledForRecording) {
                    Timber.tag(STARTUP_TIMING_TAG).i(
                        "Restoring screen share protection after recording"
                    )
                    val restored = privilegedOperations.setScreenShareProtectionEnabled(true)
                    if (restored) {
                        Timber.d("Screen share protection restored after recording")
                    }
                    Timber.tag(STARTUP_TIMING_TAG).i(
                        "Screen share protection restore completed success=$restored"
                    )
                    screenShareProtectionDisabledForRecording = false
                }

                rootProcessSession.releaseRecorderService()

                withContext(Dispatchers.Main) {
                    _recordingState.value = RecordingState.Idle
                    requestTileRefresh(this@RecorderService)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }

                Timber.d("Recording stopped, file saved: ${currentRecordingOutput?.uri}")
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        val displayManager = getSystemService(DISPLAY_SERVICE) as DisplayManager
        displayManager.unregisterDisplayListener(displayListener)
        unregisterLockScreenMonitoring()

        if (_recordingState.value !is RecordingState.Idle) {
            stopRecording()
        }
        appScope.launch(Dispatchers.IO) {
            recordingNotificationManager.release()
        }
        val cleanup = cleanupJob
        if (cleanup?.isActive == true) {
            cleanup.invokeOnCompletion {
                appScope.launch(Dispatchers.IO) {
                    rootProcessSession.releaseRecorderService()
                }
                serviceScope.cancel()
            }
        } else {
            appScope.launch(Dispatchers.IO) {
                rootProcessSession.releaseRecorderService()
            }
            serviceScope.cancel()
        }
        Timber.d("RecorderService destroyed")
    }

    private fun hasRecordAudioPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun AudioSource.usesMicrophone(): Boolean =
        this == AudioSource.MICROPHONE || this == AudioSource.BOTH

    private fun registerLockScreenMonitoring() {
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(lockScreenReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(lockScreenReceiver, filter)
        }
    }

    private fun unregisterLockScreenMonitoring() {
        runCatching {
            unregisterReceiver(lockScreenReceiver)
        }.onFailure {
            Timber.w(it, "Failed to unregister lock screen receiver")
        }
    }

    private fun stopRecordingOnLockScreen(reason: String) {
        val state = _recordingState.value
        if (!stopOnLockScreen) return
        if (state !is RecordingState.Recording && state !is RecordingState.Paused &&
            state != RecordingState.Countdown
        ) {
            return
        }
        Timber.i("Stopping recording because lock screen was detected: $reason")
        stopRecording()
    }

    inner class RecorderBinder : Binder() {
        fun getService(): RecorderService = this@RecorderService
    }
}
