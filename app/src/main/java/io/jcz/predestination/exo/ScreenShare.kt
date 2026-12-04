package io.jcz.predestination.exo

import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.FrameLayout
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule

private val screenAudioBitrates = setOf(32000, 128000, 256000, 384000, 512000)

internal class ScreenShare(private val activity: TvActivity, val id: String, offer: String, audioBitrate: Int,
    private val finished: (ScreenShare) -> Unit) {
    val container = FrameLayout(activity)
    private val main = Handler(Looper.getMainLooper())
    private val view = SurfaceViewRenderer(activity)
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var video: VideoTrack? = null
    private var closed = false
    private var localSet = false
    var answer = ""
        private set
    private val timeout = Runnable { end("Sender timeout") }
    private val disconnected = Runnable { end("ICE disconnected") }

    private fun post(action: () -> Unit) {
        main.post { if (!closed) action() }
    }

    private fun end(reason: String) {
        AppLog.record("TvScreenShare", reason)
        finished(this)
    }

    private fun publishAnswer() {
        val pc = peer ?: return
        if (localSet && pc.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE)
            answer = pc.localDescription?.description.orEmpty()
    }

    private open inner class Observer : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String) = post { end("Create answer: $error") }
        override fun onSetFailure(error: String) = post { end("Set description: $error") }
    }

    private val events = object : PeerConnection.Observer {
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = post { publishAnswer() }
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = post {
            main.removeCallbacks(disconnected)
            when (state) {
                PeerConnection.IceConnectionState.FAILED -> end("ICE failed")
                PeerConnection.IceConnectionState.DISCONNECTED -> main.postDelayed(disconnected, 5000)
                else -> Unit
            }
            Unit
        }
        override fun onTrack(transceiver: RtpTransceiver) = post {
            val track = transceiver.receiver.track() as? VideoTrack ?: return@post
            video?.removeSink(view)
            video = track
            track.addSink(view)
        }
        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceCandidate(candidate: IceCandidate) {}
        override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(channel: DataChannel) {}
        override fun onRenegotiationNeeded() {}
    }

    private fun audioAnswer(sdp: SessionDescription, bitrate: Int): SessionDescription {
        if (bitrate !in screenAudioBitrates) return sdp
        val lines = sdp.description.split("\r\n").toMutableList()
        val start = lines.indexOfFirst { it.startsWith("m=audio ") }
        if (start < 0) return sdp
        val section = (start + 1 until lines.size).takeWhile { !lines[it].startsWith("m=") }
        val opus = section.firstOrNull { lines[it].startsWith("a=rtpmap:") &&
            lines[it].substringAfter(' ').equals("opus/48000/2", ignoreCase = true) } ?: return sdp
        val payload = lines[opus].substringBefore(' ').substringAfter(':')
        val prefix = "a=fmtp:$payload "
        val fmt = section.firstOrNull { lines[it].startsWith(prefix) }
        val params = fmt?.let { lines[it].removePrefix(prefix).split(';') }.orEmpty()
            .map { it.trim() }.filter { it.isNotEmpty() && it.substringBefore('=') !in setOf("stereo", "maxaveragebitrate") }
        val line = prefix + (params + "stereo=${if (bitrate == 32000) 0 else 1}" +
            "maxaveragebitrate=$bitrate").joinToString(";")
        if (fmt == null) lines.add(opus + 1, line) else lines[fmt] = line
        return SessionDescription(sdp.type, lines.joinToString("\r\n"))
    }

    init {
        try {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions
                .builder(activity.applicationContext).createInitializationOptions())
            val root = EglBase.create()
            egl = root
            view.init(root.eglBaseContext, null)
            view.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            container.addView(view, FrameLayout.LayoutParams(-1, -1))
            container.setOnClickListener { (container.parent as? ViewGroup)?.performClick() }
            val decoders = DefaultVideoDecoderFactory(root.eglBaseContext)
            val builder = PeerConnectionFactory.builder().setVideoDecoderFactory(decoders)
            val audioModule = if (audioBitrate in screenAudioBitrates) {
                val stereo = audioBitrate != 32000
                val attributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                JavaAudioDeviceModule.builder(activity.applicationContext)
                    .setAudioAttributes(attributes)
                    .setUseStereoOutput(stereo)
                    .createAudioDeviceModule()
            } else null
            val pf = try {
                if (audioModule != null) builder.setAudioDeviceModule(audioModule)
                builder.createPeerConnectionFactory()
            } finally {
                audioModule?.release()
            }
            factory = pf
            val config = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            }
            val pc = checkNotNull(pf.createPeerConnection(config, events))
            pc.setAudioRecording(false)
            peer = pc
            pc.setRemoteDescription(object : Observer() {
                override fun onSetSuccess() = post {
                    pc.createAnswer(object : Observer() {
                        override fun onCreateSuccess(sdp: SessionDescription) = post {
                            pc.setLocalDescription(object : Observer() {
                                override fun onSetSuccess() = post {
                                    localSet = true
                                    publishAnswer()
                                }
                            }, audioAnswer(sdp, audioBitrate))
                        }
                    }, MediaConstraints())
                }
            }, SessionDescription(SessionDescription.Type.OFFER, offer))
            main.postDelayed(timeout, 25000)
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    fun heartbeat() {
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, 150000)
    }

    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        (container.parent as? ViewGroup)?.removeView(container)
        video?.removeSink(view)
        peer?.dispose()
        factory?.dispose()
        view.release()
        egl?.release()
    }
}
