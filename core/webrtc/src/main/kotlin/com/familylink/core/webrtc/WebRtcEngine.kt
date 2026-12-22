package com.familylink.core.webrtc

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wraps WebRTC PeerConnectionFactory, shared EglBase, local microphone, front/back camera,
 * and MediaProjection screen capturer with hardware-accelerated codecs.
 *
 * Battery-aware design:
 * - Lazily initializes EglBase (GPU context) and PeerConnectionFactory only when a call begins,
 *   and fully releases them via [release] once the call ends so the idle daemon holds zero
 *   GPU or native WebRTC thread overhead.
 * - Stops the Camera2 capture session completely when local video is muted or screen sharing is active.
 * - Uses [PeerConnection.ContinualGatheringPolicy.GATHER_ONCE] instead of continuous STUN/TURN polling.
 */
class WebRtcEngine(private val context: Context) {

    private var _eglBase: EglBase? = null
    private var _peerConnectionFactory: PeerConnectionFactory? = null

    private val _eglContext = MutableStateFlow<EglBase.Context?>(null)
    val eglContext: StateFlow<EglBase.Context?> = _eglContext.asStateFlow()

    val isInitialized: Boolean
        get() = _peerConnectionFactory != null && _eglBase != null

    private var audioSource: AudioSource? = null
    private var cameraVideoSource: VideoSource? = null
    private var screenVideoSource: VideoSource? = null
    private var cameraCapturer: CameraVideoCapturer? = null
    private var screenCapturer: VideoCapturer? = null
    private var cameraTextureHelper: SurfaceTextureHelper? = null
    private var screenTextureHelper: SurfaceTextureHelper? = null

    @Volatile
    private var cameraCapturing: Boolean = false

    var localAudioTrack: AudioTrack? = null
        private set
    var localCameraTrack: VideoTrack? = null
        private set
    var localScreenTrack: VideoTrack? = null
        private set

    @Synchronized
    fun ensureInitialized(): PeerConnectionFactory {
        _peerConnectionFactory?.let { return it }

        if (factoryGlobalsInitialized.compareAndSet(false, true)) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
        }
        val egl = _eglBase ?: EglBase.create().also {
            _eglBase = it
            _eglContext.value = it.eglBaseContext
        }
        val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)
        val factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
        _peerConnectionFactory = factory
        return factory
    }

    fun startLocalMedia(enableVideo: Boolean, profile: VideoQualityProfile) {
        val factory = ensureInitialized()
        if (localAudioTrack == null) {
            val constraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            }
            audioSource = factory.createAudioSource(constraints)
            localAudioTrack = factory.createAudioTrack("fl_audio_local", audioSource)
            localAudioTrack?.setEnabled(true)
        }
        if (enableVideo) {
            resumeCameraCapture(profile)
        }
    }

    fun startCameraCapture(profile: VideoQualityProfile) {
        val factory = ensureInitialized()
        val egl = _eglBase ?: return
        if (localCameraTrack != null) {
            resumeCameraCapture(profile)
            return
        }
        val capturer = createCameraCapturer() ?: return
        cameraCapturer = capturer
        cameraTextureHelper = SurfaceTextureHelper.create("CameraCaptureThread", egl.eglBaseContext)
        cameraVideoSource = factory.createVideoSource(capturer.isScreencast)
        capturer.initialize(cameraTextureHelper, context.applicationContext, cameraVideoSource!!.capturerObserver)
        try {
            capturer.startCapture(profile.width, profile.height, profile.fps)
            cameraCapturing = true
        } catch (e: Exception) {
            cameraCapturing = false
            Log.w(TAG, "Failed to start camera capture: ${e.message}")
        }
        localCameraTrack = factory.createVideoTrack("fl_video_local", cameraVideoSource).apply {
            setEnabled(true)
        }
    }

    fun pauseCameraCapture() {
        localCameraTrack?.setEnabled(false)
        if (cameraCapturing) {
            try {
                cameraCapturer?.stopCapture()
            } catch (_: Exception) {
            }
            cameraCapturing = false
        }
    }

    fun resumeCameraCapture(profile: VideoQualityProfile) {
        if (localCameraTrack == null) {
            startCameraCapture(profile)
            return
        }
        if (!cameraCapturing) {
            try {
                cameraCapturer?.startCapture(profile.width, profile.height, profile.fps)
                cameraCapturing = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to resume camera capture: ${e.message}")
            }
        }
        localCameraTrack?.setEnabled(true)
    }

    fun updateCameraFormat(profile: VideoQualityProfile) {
        if (!cameraCapturing) return
        try {
            cameraCapturer?.changeCaptureFormat(profile.width, profile.height, profile.fps)
        } catch (_: Exception) {
        }
    }

    fun flipCamera() {
        if (!cameraCapturing) return
        cameraCapturer?.switchCamera(null)
    }

    fun startScreenShare(mediaProjectionData: Intent, onStopped: () -> Unit): VideoTrack? {
        val factory = ensureInitialized()
        val egl = _eglBase ?: return null
        stopScreenShare()
        val capturer = ScreenCapturerAndroid(
            mediaProjectionData,
            object : MediaProjection.Callback() {
                override fun onStop() {
                    onStopped()
                }
            }
        )
        screenCapturer = capturer
        screenTextureHelper = SurfaceTextureHelper.create("ScreenCaptureThread", egl.eglBaseContext)
        screenVideoSource = factory.createVideoSource(true)
        capturer.initialize(screenTextureHelper, context.applicationContext, screenVideoSource!!.capturerObserver)
        val profile = AdaptiveBitratePolicy.profileForParticipantCount(2, isScreenShare = true)
        capturer.startCapture(profile.width, profile.height, profile.fps)
        val track = factory.createVideoTrack("fl_screen_local", screenVideoSource).apply {
            setEnabled(true)
        }
        localScreenTrack = track
        return track
    }

    fun stopScreenShare() {
        try {
            screenCapturer?.stopCapture()
        } catch (_: Exception) {
        }
        screenCapturer?.dispose()
        screenCapturer = null
        localScreenTrack?.dispose()
        localScreenTrack = null
        screenVideoSource?.dispose()
        screenVideoSource = null
        screenTextureHelper?.dispose()
        screenTextureHelper = null
    }

    fun createPeerConnection(
        iceServers: List<PeerConnection.IceServer>,
        observer: PeerConnection.Observer
    ): PeerConnection? {
        val factory = ensureInitialized()
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        }
        return factory.createPeerConnection(rtcConfig, observer)
    }

    fun stopLocalMedia() {
        stopScreenShare()
        if (cameraCapturing) {
            try {
                cameraCapturer?.stopCapture()
            } catch (_: Exception) {
            }
            cameraCapturing = false
        }
        cameraCapturer?.dispose()
        cameraCapturer = null
        localCameraTrack?.dispose()
        localCameraTrack = null
        cameraVideoSource?.dispose()
        cameraVideoSource = null
        cameraTextureHelper?.dispose()
        cameraTextureHelper = null

        localAudioTrack?.dispose()
        localAudioTrack = null
        audioSource?.dispose()
        audioSource = null
    }

    @Synchronized
    fun release() {
        stopLocalMedia()
        runCatching { _peerConnectionFactory?.dispose() }
        _peerConnectionFactory = null
        _eglContext.value = null
        runCatching { _eglBase?.release() }
        _eglBase = null
    }

    private fun createCameraCapturer(): CameraVideoCapturer? {
        val enumerator = Camera2Enumerator(context)
        val names = enumerator.deviceNames
        val front = names.firstOrNull { enumerator.isFrontFacing(it) }
        val chosen = front ?: names.firstOrNull() ?: return null
        return enumerator.createCapturer(chosen, null)
    }

    companion object {
        private const val TAG = "WebRtcEngine"
        private val factoryGlobalsInitialized = AtomicBoolean(false)
    }
}

