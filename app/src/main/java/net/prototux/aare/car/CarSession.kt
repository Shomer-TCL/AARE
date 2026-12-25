package net.prototux.aare.car

import aap_protobuf.service.ServiceOuterClass.Service
import aap_protobuf.service.control.message.AudioFocusNotificationOuterClass.AudioFocusNotification
import aap_protobuf.service.control.message.NavFocusTypeOuterClass.NavFocusType
import aap_protobuf.service.control.message.ServiceDiscoveryResponseOuterClass.ServiceDiscoveryResponse
import aap_protobuf.service.inputsource.message.InputReportOuterClass.InputReport
import aap_protobuf.service.media.shared.message.AudioConfigurationOuterClass.AudioConfiguration
import aap_protobuf.service.media.shared.message.MediaCodecTypeOuterClass.MediaCodecType
import aap_protobuf.service.media.shared.message.UiConfigOuterClass.UiConfig
import aap_protobuf.service.media.sink.message.AudioStreamTypeOuterClass.AudioStreamType
import aap_protobuf.service.media.sink.message.VideoCodecResolutionTypeOuterClass.VideoCodecResolutionType
import aap_protobuf.service.media.sink.message.VideoConfigurationOuterClass.VideoConfiguration
import aap_protobuf.service.media.sink.message.VideoFrameRateTypeOuterClass.VideoFrameRateType
import aap_protobuf.service.sensorsource.message.SensorBatchOuterClass.SensorBatch
import android.app.UiModeManager
import android.content.Context
import android.graphics.Bitmap
import android.location.Location
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.TelephonyManager
import android.util.Log
import android.view.KeyEvent
import net.prototux.aare.DiagLog
import net.prototux.aare.SessionAapLog
import net.prototux.aare.aap.AapSession
import net.prototux.aare.aap.CertificateRefusal
import net.prototux.aare.aap.PhoneDescription
import net.prototux.aare.aap.PhoneIdentity
import net.prototux.aare.aap.PinRefusal
import net.prototux.aare.aap.ServiceChannel
import net.prototux.aare.aap.SessionOptions
import net.prototux.aare.aap.Transport
import net.prototux.aare.aap.channels.AudioChannel
import net.prototux.aare.aap.channels.BluetoothChannel
import net.prototux.aare.aap.channels.InputChannel
import net.prototux.aare.aap.channels.PhoneStatusChannel
import net.prototux.aare.aap.channels.SensorChannel
import net.prototux.aare.aap.channels.VideoChannel
import net.prototux.aare.audio.AudioChannelSink
import net.prototux.aare.audio.AudioPolicySource
import net.prototux.aare.audio.CarAudioOut
import net.prototux.aare.audio.StartSilence
import net.prototux.aare.launcher.CarApps
import net.prototux.aare.launcher.CarOverlay
import net.prototux.aare.video.BitrateController
import net.prototux.aare.video.CarDisplay
import net.prototux.aare.video.VideoCodecKind
import net.prototux.aare.video.VideoEncoder
import java.io.ByteArrayOutputStream

/**
 * One USB connection to a head unit: AAP on one side, a hidden display with the car launcher and
 * the chosen apps on the other. Also navigation voice to the car, the car's GPS to the phone, its
 * night mode and driving status, the car's call screen and its Bluetooth pairing.
 */
class CarSession(
    private val context: Context,
    private val transport: Transport,
    identity: PhoneIdentity,
    /** Identifies the head unit (the USB accessory), for the logs. */
    peerKey: String,
    private val listener: Listener,
) : AapSession.Callbacks {

    interface Listener {
        fun onStatus(session: CarSession, status: String)
        /** [certificateRefusal]: the head unit refused the phone's certificate. */
        fun onEnded(session: CarSession, reason: String, certificateRefusal: CertificateRefusal?, pinRefusal: PinRefusal?)
    }

    private val main = Handler(Looper.getMainLooper())
    private val aap = AapSession(transport, identity, PhoneDescription(
        deviceName = deviceName(), label = "Android",
        smallIcon = icon(32), mediumIcon = icon(64), largeIcon = icon(128),
    ), this, SessionAapLog, SessionOptions(sendPings = false, pins = null, peerKey = peerKey, trustOnFirstUse = false,
        clockNanos = SystemClock::elapsedRealtimeNanos))

    private var video: VideoChannel? = null
    private var guidance: AudioChannel? = null
    private var phoneStatus: PhoneStatusChannel? = null
    @Volatile private var phoneBridge: PhoneStatusBridge? = null
    @Volatile private var btPairing: BluetoothPairing? = null
    @Volatile private var encoder: VideoEncoder? = null
    @Volatile private var display: CarDisplay? = null
    @Volatile private var overlay: CarOverlay? = null
    private data class InputTarget(val display: CarDisplay, val touch: TouchMapper)
    @Volatile private var inputTarget: InputTarget? = null
    @Volatile private var touchSize: Pair<Int, Int>? = null
    @Volatile private var videoCodec: VideoCodecKind = VideoCodecKind.H264
    @Volatile private var offeredVideo: List<VideoConfiguration> = emptyList()
    private var videoConfig: VideoConfiguration? = null
    @Volatile private var audioOut: CarAudioOut? = null
    private var guidanceConfig: AudioConfiguration? = null
    private var retiringGuidance: CarAudioOut? = null
    private var pendingGuidance: AudioConfiguration? = null
    private val locationFeed = PhoneLocationFeed(context)
    private val locationLock = Any()
    private var pendingLocation: Location? = null
    private var locationPosted = false
    private val publishLocation = Runnable {
        val fix = synchronized(locationLock) {
            locationPosted = false
            pendingLocation.also { pendingLocation = null }
        }
        if (fix != null && ownsSharedState()) locationFeed.push(fix)
    }
    private val audioFocus = CarAudioFocus({ type, priority -> aap.requestAudioFocus(type, priority) },
        object : CarAudioFocus.Scheduler {
            override fun at(timeMs: Long, task: Runnable) { main.postAtTime(task, timeMs) }
            override fun cancel(task: Runnable) = main.removeCallbacks(task)
        }, SystemClock::uptimeMillis)
    /** The night mode before the car set it, given back at the end (main thread). */
    private var uiModeBefore: Int? = null
    private var appliedNightInThisSession = false
    @Volatile private var closed = false
    @Volatile var headUnitName: String = ""
        private set

    // Session ownership and shared car-state writes are serialized on Main.
    private fun ownsSharedState() = !closed && current === this

    fun start() {
        // Hand off the original phone setting; the old teardown must not restore it mid-drive.
        current?.takeUnless { it === this }?.let { former ->
            uiModeBefore = former.uiModeBefore
            former.uiModeBefore = null
            former.locationFeed.close()
            CallScreen.update(TelephonyManager.CALL_STATE_IDLE, null)
            CarState.reset()
        }
        current = this
        try {
            aap.start()
        } catch (failure: Exception) {
            // Startup may already have created the reader. Close its transport to unblock it
            // even when the normal stop would wait for the head unit.
            runCatching { aap.stop() }
            runCatching { transport.close() }
            teardown()
            throw failure
        }
        listener.onStatus(this, "Connecting to the car")
    }

    fun stop() = aap.stop()

    /** For a car that doesn't let go after [stop]. On the main thread. */
    fun cutOff() {
        runCatching { transport.close() }
        teardown()
    }

    /** Opens [pkg] on the car screen (from the launcher's grid). */
    fun open(pkg: String, launchDisplayId: Int): Boolean =
        ownsSharedState() && display?.takeIf { it.id == launchDisplayId }?.open(pkg) == true

    // ------------------------------------------------------------------ session

    override fun onServiceDiscovery(session: AapSession, response: ServiceDiscoveryResponse): List<ServiceChannel> {
        headUnitName = AapSession.describe(response).substringBefore(" [").ifBlank { response.displayName }
        val reportedName = response.displayName.ifBlank { headUnitName }
        main.post {
            if (!ownsSharedState()) return@post
            CarState.headUnit = reportedName
            listener.onStatus(this, "Connected to $headUnitName")
        }
        val channels = ArrayList<ServiceChannel>()
        val inputServices = ArrayList<Service>()
        var mainDisplayId = 0
        for (s in response.channelsList) {
            when {
                s.hasMediaSinkService() && s.mediaSinkService.videoConfigsCount > 0 -> {
                    if (s.mediaSinkService.displayType.number == 0 && video == null) {
                        mainDisplayId = s.mediaSinkService.displayId
                        videoCodec = pickVideoCodec(s.mediaSinkService.videoConfigsList)
                        video = VideoChannel(s, videoListener, videoType(videoCodec)).also { channels += it }
                    }
                }
                // Navigation voice only: media and calls stay on the phone and Bluetooth.
                s.hasMediaSinkService() -> if (s.mediaSinkService.audioType == AudioStreamType.AUDIO_STREAM_GUIDANCE && guidance == null) {
                    guidance = AudioChannel(s, audioListener).also { channels += it }
                }
                s.hasInputSourceService() -> inputServices += s
                s.hasSensorSourceService() -> channels += SensorChannel(s, sensorListener)
                s.hasPhoneStatusService() -> phoneStatus = PhoneStatusChannel(s) { phoneBridge?.onInput(it) }.also { channels += it }
                s.hasBluetoothService() -> channels += BluetoothChannel(s, phoneBtAddress(), object : BluetoothChannel.Listener {
                    override fun onPairingResponse(alreadyPaired: Boolean, ok: Boolean) {
                        DiagLog.add("car bluetooth: pairing ${if (ok) "accepted" else "refused"}${if (alreadyPaired) " (already paired)" else ""}")
                    }
                    override fun onAuthenticationData(authData: String) { btPairing?.onAuthenticationData(authData) }
                }).also { btPairing = BluetoothPairing(context, it, main).apply { start() } }
            }
        }
        fun realTouch(s: Service) = s.inputSourceService.touchscreenList.any { (it.width > 0 || it.height > 0) && !it.isSecondary }
        val mainInput = inputServices.firstOrNull { it.inputSourceService.displayId == mainDisplayId && realTouch(it) }
            ?: inputServices.firstOrNull(::realTouch)
            ?: inputServices.firstOrNull()
        mainInput?.let { s ->
            InputChannel(s, inputListener).also { ch ->
                ch.touchScreen?.let { touchSize = it.width to it.height }
                channels += ch
                DiagLog.add("input: display ${s.inputSourceService.displayId} panel ${ch.touchScreen?.let { "${it.width}x${it.height}" } ?: "none"}")
            }
        }
        val unopened = response.channelsList.filter { s -> channels.none { it.id == s.id } }
        if (unopened.isNotEmpty()) DiagLog.add("not opening: " + unopened.joinToString { AapSession.serviceKind(it) + "#" + it.id })
        return channels
    }

    override fun onRunning(session: AapSession) {
        main.post {
            if (!ownsSharedState()) return@post
            CarState.connected = true
            listener.onStatus(this, "Projecting to $headUnitName")
            // The phone's navigation apps guide: the car's own navigation stops.
            aap.requestNavFocus(NavFocusType.NAV_FOCUS_PROJECTED)
            phoneBridge = PhoneStatusBridge(context, aap, phoneStatus, main, ::ownsSharedState).also { it.start() }
        }
    }

    override fun onAudioFocus(session: AapSession, notification: AudioFocusNotification) {
        audioFocus.onCarFocus(notification, mediaOnGainTransient = false)
    }

    override fun onClosed(session: AapSession, reason: String, error: Throwable?) {
        val rejected = session.certificateRefusal
        val refusal = session.pinRefusal
        main.post {
            teardown()
            listener.onEnded(this, reason, rejected, refusal)
        }
    }

    // ------------------------------------------------------------------ video

    private fun pickVideoCodec(configs: List<VideoConfiguration>): VideoCodecKind {
        val advertised = configs.map(::configCodec).toSet()
        val kind = matchVideoCodec(advertised, forceH264 = false) { VideoEncoder.hardwareEncodes(it) }
        DiagLog.add("video codec: ${kind.label} (car offers ${advertised.joinToString { it.name.removePrefix("MEDIA_CODEC_VIDEO_") }})")
        return kind
    }

    private val videoListener = object : VideoChannel.Listener {
        override fun chooseConfiguration(configs: List<VideoConfiguration>, preferred: List<Int>): Int {
            offeredVideo = configs
            return chooseVideo(configs, preferred, MAX_VIDEO_HEIGHT, prefer60 = false, codec = videoType(videoCodec))
        }

        override fun onVideoStart(index: Int, config: VideoConfiguration) {
            main.post {
                if (!ownsSharedState()) return@post
                try {
                    startProjection(config)
                    videoFocusAsks = 0
                    main.removeCallbacks(videoFocusCheck)
                    main.postDelayed(videoFocusCheck, VIDEO_FOCUS_RETRY_MS)
                } catch (e: Exception) {
                    Log.e(TAG, "can't start the projection", e)
                    DiagLog.add("can't start the car screen: ${e.message}")
                    aap.stop()
                }
            }
        }

        override fun onVideoFocus(projected: Boolean) {
            DiagLog.add("video focus: ${if (projected) "projected" else "native"}")
            main.post {
                if (!ownsSharedState()) return@post
                // The car shows its own screen (or a video of its own): the encoder rests.
                // setSuspended(false) already asks for a fresh key frame.
                encoder?.setSuspended(!projected)
                lastFrameMs = SystemClock.elapsedRealtime()
            }
        }

        override fun onKeyFrameNeeded() { if (ownsSharedState()) encoder?.requestKeyFrame() }

        override fun onUiConfig(config: UiConfig, applied: () -> Unit) {
            main.post {
                if (closed) return@post
                val updated = (videoConfig ?: return@post applied()).toBuilder().setUiConfig(config).build()
                videoConfig = updated
                val (w, h) = resolution(updated.codecResolution)
                inputTarget = inputTarget?.let { it.copy(touch = touchMapper(ProjectionLayout.of(updated, w, h))) }
                applied()
            }
        }
    }

    private fun startProjection(config: VideoConfiguration) {
        teardownVideo()
        videoConfig = config
        val (w, h) = resolution(config.codecResolution)
        val fps = if (config.frameRate == VideoFrameRateType.VIDEO_FPS_60) 60 else 30
        val dpi = if (config.density > 0) config.density else defaultDensity(minOf(w, h))
        DiagLog.add("car screen ${w}x$h@$fps ${dpi}dpi" + ProjectionLayout.of(config, w, h).describe())
        val ch = video ?: return
        lateinit var enc: VideoEncoder
        enc = VideoEncoder(w, h, fps, kind = videoCodec, sink = object : VideoEncoder.Sink {
            private fun ownsOutput() = ownsSharedState() && encoder === enc

            private val abr = BitrateController(VideoEncoder.defaultBitrate(w, h, fps)) {
                if (ownsOutput()) enc.setBitrate(it)
            }

            override fun onCodecConfig(data: ByteArray, offset: Int, length: Int) {
                if (ownsOutput()) ch.sendCodecConfig(data, offset, length)
            }

            override fun onFrame(data: ByteArray, offset: Int, length: Int, ptsUs: Long, keyFrame: Boolean) {
                if (!ownsOutput()) {
                    enc.recycle(data)
                    return
                }
                lastFrameMs = SystemClock.elapsedRealtime()
                ch.sendFrame(data, offset, length, ptsUs, keyFrame, enc::recycle)
                abr.onFrame(ch)
            }
            override fun onError(e: Exception) {
                SessionAapLog.e("video encoder failed, restarting", e)
                main.post {
                    if (!ownsSharedState() || encoder !== enc) return@post
                    try {
                        if (!encoderRestarts.allow()) throw IllegalStateException("the encoder keeps failing", e)
                        startProjection(videoConfig ?: config)
                    } catch (failure: Exception) {
                        Log.e(TAG, "can't restart the projection", failure)
                        aap.stop()
                    }
                }
            }
        })
        // Codec callbacks can begin before start() returns, including the first codec config.
        encoder = enc
        try {
            enc.start()
        } catch (failure: Throwable) {
            encoder = null
            throw failure
        }
        // A restart keeps the display (and the apps on it): only its surface is new. A new size needs a new one.
        val d = display
        val targetDisplay = if (d != null && d.width == w && d.height == h && d.dpi == dpi) {
            d.setSurface(enc.inputSurface)
            d
        } else {
            inputTarget = null
            overlay?.close(); overlay = null
            display = null
            CarState.displayId = -1
            d?.release()
            val nd = CarDisplay(context, w, h, dpi, enc.inputSurface)
            display = nd
            CarState.displayId = nd.id
            overlay = CarOverlay(context, nd, ::ownsSharedState)
            nd.home()
            nd
        }
        inputTarget = InputTarget(targetDisplay, touchMapper(ProjectionLayout.of(config, w, h)))
        lastFrameMs = SystemClock.elapsedRealtime()
        main.removeCallbacks(stallCheck)
        main.postDelayed(stallCheck, STALL_CHECK_MS)
    }

    private fun touchMapper(layout: ProjectionLayout): TouchMapper {
        val (tw, th) = touchSize ?: (layout.visibleWidth to layout.visibleHeight)
        val native = offeredVideo.map(::visibleSize).maxByOrNull { it.first * it.second } ?: (layout.visibleWidth to layout.visibleHeight)
        return TouchMapper(tw, th, layout, native.first, native.second)
    }

    private val encoderRestarts = RestartLimiter(MAX_RESTARTS, RESTART_WINDOW_MS)
    @Volatile private var lastFrameMs = 0L

    /** A still car screen can starve some encoders: a key frame asks for a fresh picture. */
    private val stallCheck = object : Runnable {
        override fun run() {
            if (!ownsSharedState() || display == null) return
            if (video?.focused == true && SystemClock.elapsedRealtime() - lastFrameMs > STALL_MS) encoder?.requestKeyFrame()
            main.postDelayed(this, STALL_CHECK_MS)
        }
    }

    private var videoFocusAsks = 0
    private val videoFocusCheck = object : Runnable {
        override fun run() {
            val ch = video ?: return
            if (!ownsSharedState() || ch.focusHeard) return
            if (videoFocusAsks >= VIDEO_FOCUS_RETRIES) { DiagLog.add("video focus: the car never answered"); return }
            videoFocusAsks++
            ch.requestProjectedFocus()
            main.postDelayed(this, VIDEO_FOCUS_RETRY_MS)
        }
    }

    private fun teardownVideo() {
        main.removeCallbacks(stallCheck)
        val former = encoder
        encoder = null
        former?.stop()
    }

    // ------------------------------------------------------------------ input

    private val inputListener = object : InputChannel.Listener {
        override fun onInput(report: InputReport) {
            if (!ownsSharedState()) return
            val target = inputTarget ?: return
            val d = target.display
            if (report.hasTouchEvent()) target.touch.map(report.touchEvent)?.let(d::touch)
            if (report.hasKeyEvent()) for (k in report.keyEvent.keysList) {
                if (!k.longpress) main.post { onKey(d, k.keycode, k.down, k.metastate) }
            }
            if (report.hasRelativeEvent()) {
                // The knob: each detent moves the focus, like Tab and Shift+Tab.
                for (r in report.relativeEvent.dataList) {
                    val meta = if (r.delta < 0) KeyEvent.META_SHIFT_ON else 0
                    repeat(kotlin.math.abs(r.delta)) { d.key(KeyEvent.KEYCODE_TAB, meta) }
                }
            }
        }
    }

    /** One of the car's keys (main thread). Car-only keys act on key up. */
    private fun onKey(d: CarDisplay, code: Int, down: Boolean, meta: Int) {
        if (!ownsSharedState() || inputTarget?.display !== d) return
        when (code) {
            KeyEvent.KEYCODE_HOME -> if (!down) d.home()
            KeyEvent.KEYCODE_CALL -> if (!down && CallScreen.state == TelephonyManager.CALL_STATE_RINGING) Calls.answer(context)
            KeyEvent.KEYCODE_ENDCALL -> if (!down) Calls.end(context)
            KEYCODE_NAVIGATION, KEYCODE_TURN_CARD -> if (!down) {
                if (CarApps.navApp(context)?.let(d::open) != true) d.home()
            }
            KEYCODE_RADIO -> if (!down) video?.requestNativeFocus()
            KEYCODE_MEDIA, KEYCODE_TEL -> if (!down) d.home()
            else -> d.keyEvent(code, down, meta)
        }
    }

    // ------------------------------------------------------------------ sensors

    private val sensorListener = object : SensorChannel.Listener {
        override fun onSensors(batch: SensorBatch) {
            batch.locationDataList.lastOrNull()?.let { l ->
                val fix = Location("car").apply {
                    latitude = l.latitudeE7 / 1e7
                    longitude = l.longitudeE7 / 1e7
                    if (l.hasAccuracyE3()) accuracy = l.accuracyE3 / 1e3f
                    if (l.hasAltitudeE2()) altitude = l.altitudeE2 / 1e2
                    if (l.hasSpeedE3()) speed = l.speedE3 / 1e3f
                    if (l.hasBearingE6()) bearing = l.bearingE6 / 1e6f
                    time = System.currentTimeMillis()
                    elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                }
                enqueueLocation(fix)
            }
            batch.nightModeDataList.lastOrNull()?.let { n -> main.post { if (ownsSharedState()) setNight(n.nightMode) } }
            batch.drivingStatusDataList.lastOrNull()?.let { d ->
                main.post { if (ownsSharedState()) CarState.driving = d.status != 0 }
            }
        }
    }

    // A busy main thread only needs the latest unsent fix, not a queue of old positions.
    private fun enqueueLocation(fix: Location) = synchronized<Unit>(locationLock) {
        if (!ownsSharedState()) return@synchronized
        pendingLocation = fix
        if (!locationPosted) locationPosted = main.post(publishLocation)
    }

    /** The car's lights: apps on its screen (and the phone) follow its day and night. */
    private fun setNight(night: Boolean) {
        if (CarState.night == night && appliedNightInThisSession) return
        CarState.night = night
        appliedNightInThisSession = false
        val ui = context.getSystemService(UiModeManager::class.java) ?: return
        runCatching {
            if (uiModeBefore == null) uiModeBefore = ui.nightMode
            ui.nightMode = if (night) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_NO
            appliedNightInThisSession = true
        }.onFailure { DiagLog.add("night mode: can't set it (${it.message})") }
    }

    // ------------------------------------------------------------------ audio

    private val audioListener = object : AudioChannel.Listener {
        override fun onAudioReady(channel: AudioChannel, config: AudioConfiguration) {
            main.post { startGuidance(channel, config) }
        }
        override fun onUnderflow(channel: AudioChannel) {
            if (ownsSharedState() && channel === guidance) audioOut?.onUnderflow()
        }
    }

    /** Navigation voice (USAGE_ASSISTANCE_NAVIGATION_GUIDANCE) to the car's speakers. */
    private fun startGuidance(channel: AudioChannel, cfg: AudioConfiguration) {
        if (!ownsSharedState() || channel !== guidance || channel.config != cfg) return
        if (audioOut != null && guidanceConfig == cfg) return
        if (retiringGuidance != null) {
            pendingGuidance = cfg
            return
        }
        val former = audioOut
        if (former != null) {
            // stop() has a bounded join. Do not share this channel/focus with a worker that
            // is still waiting for its last PCM read or cleaning up its stream.
            pendingGuidance = cfg
            retiringGuidance = former
            audioOut = null
            guidanceConfig = null
            former.stop()
            return
        }
        val source = AudioPolicySource(context, intArrayOf(USAGE_GUIDANCE), cfg.samplingRate, cfg.numberOfChannels)
        val silence = StartSilence.configured(false, true, aap.headUnitVersion?.first, null, null)
        DiagLog.add("car audio: navigation voice, ${cfg.samplingRate} Hz, ${cfg.numberOfChannels} ch")
        lateinit var worker: CarAudioOut
        worker = CarAudioOut(source, AudioChannelSink(channel, cfg), audioFocus.guidance, silence, onFailed = {
            main.post {
                if (!ownsSharedState() || audioOut !== worker) return@post
                audioOut = null
                guidanceConfig = null
                DiagLog.add("car audio: navigation voice failed (${source.failure})")
            }
        }, onStopped = {
            main.post {
                if (!ownsSharedState() || retiringGuidance !== worker) return@post
                retiringGuidance = null
                val next = pendingGuidance
                pendingGuidance = null
                if (next != null) startGuidance(channel, next)
            }
        })
        guidanceConfig = cfg
        audioOut = worker
        worker.start()
    }

    private fun stopGuidance() {
        val former = audioOut
        audioOut = null
        guidanceConfig = null
        pendingGuidance = null
        retiringGuidance = null
        former?.stop()
    }

    // ------------------------------------------------------------------ end

    private fun teardown() {
        if (closed) return
        closed = true
        main.removeCallbacks(videoFocusCheck)
        synchronized(locationLock) {
            main.removeCallbacks(publishLocation)
            pendingLocation = null
            locationPosted = false
        }
        inputTarget = null
        var interrupted = false
        fun cleanup(name: String, action: () -> Unit) {
            try {
                action()
            } catch (failure: Exception) {
                Log.w(TAG, "car session cleanup: $name (${failure.javaClass.simpleName})")
                if (failure is InterruptedException) interrupted = true
            }
        }
        val formerOverlay = overlay.also { overlay = null }
        cleanup("overlay") { formerOverlay?.close() }
        // Every app opened on the car is stopped, then the display goes.
        val formerDisplay = display.also { display = null }
        cleanup("display") { formerDisplay?.release() }
        cleanup("video encoder") { teardownVideo() }
        cleanup("guidance capture") { stopGuidance() }
        cleanup("audio focus") { audioFocus.close() }
        val formerPhoneBridge = phoneBridge.also { phoneBridge = null }
        cleanup("phone status") { formerPhoneBridge?.stop() }
        val formerPairing = btPairing.also { btPairing = null }
        cleanup("Bluetooth bridge") { formerPairing?.stop() }
        cleanup("location providers") { locationFeed.close() }
        uiModeBefore?.let { m -> cleanup("night mode") { context.getSystemService(UiModeManager::class.java)?.nightMode = m } }
        if (current === this) {
            current = null
            CarState.reset()
            CallScreen.update(TelephonyManager.CALL_STATE_IDLE, null)
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    // ------------------------------------------------------------------ phone

    private fun deviceName(): String {
        val m = Build.MODEL
        return if (m.startsWith(Build.MANUFACTURER, ignoreCase = true)) m else "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} $m"
    }

    /** The phone's Bluetooth address for the car's pairing, or null if hidden. */
    @Suppress("MissingPermission")
    private fun phoneBtAddress(): String? {
        val fromSecure = runCatching { android.provider.Settings.Secure.getString(context.contentResolver, "bluetooth_address") }.getOrNull()
        val fromAdapter = runCatching { context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.address }.getOrNull()
        return listOf(fromSecure, fromAdapter).firstOrNull(::isValidBtMac)
    }

    private fun isValidBtMac(s: String?): Boolean =
        !s.isNullOrBlank() && s != "02:00:00:00:00:00" && s.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))

    private fun icon(size: Int): ByteArray? = runCatching {
        val d = context.packageManager.getApplicationIcon(context.packageName)
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        d.setBounds(0, 0, size, size); d.draw(android.graphics.Canvas(b))
        ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }.getOrNull()

    companion object {
        private const val TAG = "AareSession"
        /** The running session, for the launcher's grid. */
        @Volatile var current: CarSession? = null
            private set
        /** The largest car picture asked for (short side): light on a 1 GB phone, and 800x480 rarely has margins. */
        const val MAX_VIDEO_HEIGHT = 480
        private const val USAGE_GUIDANCE = 12 // AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
        private const val VIDEO_FOCUS_RETRY_MS = 3_000L
        private const val VIDEO_FOCUS_RETRIES = 3
        private const val STALL_MS = 1_000L
        private const val STALL_CHECK_MS = 500L
        const val KEYCODE_MEDIA = 65537
        const val KEYCODE_NAVIGATION = 65538
        const val KEYCODE_RADIO = 65539
        const val KEYCODE_TEL = 65540
        const val KEYCODE_TURN_CARD = 65544
        internal const val MAX_RESTARTS = 3
        internal const val RESTART_WINDOW_MS = 10_000L

        /** The part of [c]'s resolution the car shows: the resolution less its declared margins. */
        fun visibleSize(c: VideoConfiguration): Pair<Int, Int> {
            val (w, h) = resolution(c.codecResolution)
            return (w - c.widthMargin.coerceIn(0, w)).coerceAtLeast(1) to (h - c.heightMargin.coerceIn(0, h)).coerceAtLeast(1)
        }

        fun resolution(r: VideoCodecResolutionType): Pair<Int, Int> = when (r) {
            VideoCodecResolutionType.VIDEO_800x480 -> 800 to 480
            VideoCodecResolutionType.VIDEO_1280x720 -> 1280 to 720
            VideoCodecResolutionType.VIDEO_1920x1080 -> 1920 to 1080
            VideoCodecResolutionType.VIDEO_2560x1440 -> 2560 to 1440
            VideoCodecResolutionType.VIDEO_3840x2160 -> 3840 to 2160
            VideoCodecResolutionType.VIDEO_720x1280 -> 720 to 1280
            VideoCodecResolutionType.VIDEO_1080x1920 -> 1080 to 1920
            VideoCodecResolutionType.VIDEO_1440x2560 -> 1440 to 2560
            VideoCodecResolutionType.VIDEO_2160x3840 -> 2160 to 3840
        }

        /**
         * Head units should always send a density; when one doesn't, keep the UI readable. By the
         * short side, so a 1080x1920 portrait screen gets the same density as a 1920x1080 one.
         */
        fun defaultDensity(shortSide: Int) = when {
            shortSide >= 1440 -> 320
            shortSide >= 1080 -> 240
            shortSide >= 720 -> 160
            else -> 140
        }


        /**
         * Picks the best configuration the phone can encode comfortably: the largest one within
         * [maxHeight] (short side), preferring 60 fps when asked, among the head unit's preferred
         * indices when it gave any.
         *
         * Sizes are what the car shows: the configuration's resolution less its margins. A wide
         * screen can offer 1920x1080 with 360 rows of margin for a 1920x720 picture, which is
         * within a 720 limit, while its 1280x720 configuration gets stretched across that width.
         *
         * [resolutions] ("800x480"…, from vehicles.json) leaves only those, when the head unit
         * offers any of them: some head units only get 800x480.
         */
        fun chooseVideo(configs: List<VideoConfiguration>, preferred: List<Int>, maxHeight: Int, prefer60: Boolean, codec: MediaCodecType,
                        resolutions: Set<String>? = null): Int {
            fun portrait(i: Int) = resolution(configs[i].codecResolution).let { it.second > it.first }
            val wanted = resolutions.orEmpty()
            fun allowed(i: Int) = resolution(configs[i].codecResolution).let { (w, h) -> wanted.any { it.equals("${w}x$h", ignoreCase = true) } }
            // A screen has one shape: when a head unit offers both, the shape of its first preferred
            // configuration is the screen's (the other one would be letterboxed or squeezed).
            val candidates = videoCandidates(configs, preferred, codec, TAG).let { all ->
                if (wanted.isEmpty()) all else all.filter(::allowed).ifEmpty { all }
            }.let { all ->
                val shape = portrait(preferred.firstOrNull { it in all } ?: all.firstOrNull() ?: return 0)
                all.filter { portrait(it) == shape }
            }
            fun shortSide(i: Int) = visibleSize(configs[i]).let { minOf(it.first, it.second) }
            fun score(i: Int): Long {
                val c = configs[i]
                val s = shortSide(i)
                val fits = s <= maxHeight
                val fps60 = c.frameRate == VideoFrameRateType.VIDEO_FPS_60
                // Same short side: the wider visible picture is the car's real shape (the other gets stretched).
                val long = visibleSize(c).let { maxOf(it.first, it.second) }
                return (if (fits) 1_000_000_000L else 0L) + (if (fits) s else -s) * 100_000L + long * 10L + (if (fps60 == prefer60) 1 else 0)
            }
            return candidates.maxByOrNull(::score) ?: 0
        }

        /**
         * The configurations worth choosing from: the head unit's preferred ones, and only those in
         * the matched [codec] (a config with no codec given means H.264). With none in that codec at
         * all, the old choice anyway: better a try than no video.
         */
        fun videoCandidates(configs: List<VideoConfiguration>, preferred: List<Int>, codec: MediaCodecType, tag: String): List<Int> {
            fun matches(i: Int) = configCodec(configs[i]) == codec
            val all = configs.indices.filter { preferred.isEmpty() || it in preferred }.ifEmpty { configs.indices.toList() }
            all.filter(::matches).ifEmpty { configs.indices.filter(::matches) }.let { if (it.isNotEmpty()) return it }
            Log.w(tag, "no ${codec.name.removePrefix("MEDIA_CODEC_VIDEO_")} video configuration offered (${configs.map { it.videoCodecType }}), trying one anyway")
            return all
        }

        /** A configuration with no codec set means H.264 (proto default / older head units). */
        fun configCodec(c: VideoConfiguration): MediaCodecType =
            if (c.hasVideoCodecType()) c.videoCodecType else MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP

        /** The head unit's codec type for one of the kinds the phone can hardware-encode. */
        fun videoType(k: VideoCodecKind): MediaCodecType = when (k) {
            VideoCodecKind.H264 -> MediaCodecType.MEDIA_CODEC_VIDEO_H264_BP
            VideoCodecKind.H265 -> MediaCodecType.MEDIA_CODEC_VIDEO_H265
            VideoCodecKind.VP9 -> MediaCodecType.MEDIA_CODEC_VIDEO_VP9
            VideoCodecKind.AV1 -> MediaCodecType.MEDIA_CODEC_VIDEO_AV1
        }

        /**
         * The best codec both sides can do: the most efficient one the head unit advertises and the
         * phone can hardware-encode. Falls back to H.264 (universal). [forceH264] pins H.264 for head
         * units that advertise a newer codec but decode it poorly. [hwEncodes] is the phone's side.
         */
        fun matchVideoCodec(advertised: Set<MediaCodecType>, forceH264: Boolean, hwEncodes: (VideoCodecKind) -> Boolean): VideoCodecKind {
            if (forceH264) return VideoCodecKind.H264
            // Best -> worst by compression efficiency; the first both sides support wins.
            for (kind in listOf(VideoCodecKind.AV1, VideoCodecKind.H265, VideoCodecKind.VP9, VideoCodecKind.H264)) {
                if (videoType(kind) in advertised && hwEncodes(kind)) return kind
            }
            return VideoCodecKind.H264
        }
    }
}

/** [length] bytes of [data] from [offset] in hex. */
internal fun hex(data: ByteArray, offset: Int, length: Int): String =
    (offset until offset + length).joinToString("") { "%02x".format(data[it]) }
