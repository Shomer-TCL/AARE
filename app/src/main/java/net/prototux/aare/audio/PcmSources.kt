package net.prototux.aare.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Looper
import android.util.Log

/** A stream of 16-bit PCM captured from the phone, for one car audio channel. */
interface PcmSource {
    /** Starts capturing; false if this source can't work now. Called on the audio thread. */
    fun start(): Boolean
    /** Blocking read, like AudioRecord.read; -1 once the source is gone. */
    fun read(buf: ByteArray, offset: Int, length: Int): Int
    fun release()
    /** Why [start] returned false (the root cause, short); null if unknown. */
    val failure: String? get() = null
}

internal fun pcmFormat(rate: Int, channels: Int, out: Boolean): AudioFormat = AudioFormat.Builder()
    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
    .setSampleRate(rate)
    .setChannelMask(
        if (out) (if (channels == 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO)
        else (if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO),
    )
    .build()

/**
 * Android Auto's way: an audio policy whose mix takes the matching usages away from the phone's
 * speaker and loops them back to a recorder. Registering one needs MODIFY_AUDIO_ROUTING, which a
 * platform-signed privileged app holds (rom/). Platform-signed apps are also exempt from the
 * hidden-API checks these reflective calls would otherwise hit.
 */
internal object AudioPolicyCapture {
    private const val RULE_MATCH_ATTRIBUTE_USAGE = 0x1
    private const val ROUTE_FLAG_LOOP_BACK = 0x2

    class Handle(private val audioManager: AudioManager, private val policy: Any, val record: AudioRecord) {
        fun close() {
            runCatching { record.stop() }
            runCatching { record.release() }.onFailure { Log.w(TAG, "release audio record", it) }
            runCatching {
                AudioManager::class.java.getMethod("unregisterAudioPolicy", policy.javaClass).invoke(audioManager, policy)
            }.onFailure { Log.w(TAG, "unregisterAudioPolicy", it) }
        }
    }

    /** Registers the policy and starts recording; throws if the system refuses. */
    fun open(context: Context, audioManager: AudioManager, usages: IntArray, rate: Int, channels: Int, looper: Looper): Handle {
        val ruleBuilder = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder").getConstructor().newInstance()
        val addRule = ruleBuilder.javaClass.getMethod("addRule", AudioAttributes::class.java, Int::class.javaPrimitiveType)
        for (u in usages) addRule.invoke(ruleBuilder, AudioAttributes.Builder().setUsage(u).build(), RULE_MATCH_ATTRIBUTE_USAGE)
        val rule = ruleBuilder.javaClass.getMethod("build").invoke(ruleBuilder)

        val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
        val mixBuilder = Class.forName("android.media.audiopolicy.AudioMix\$Builder").getConstructor(rule.javaClass).newInstance(rule)
        mixBuilder.javaClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, pcmFormat(rate, channels, out = true))
        mixBuilder.javaClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixBuilder, ROUTE_FLAG_LOOP_BACK)
        val mix = mixBuilder.javaClass.getMethod("build").invoke(mixBuilder)

        val policyBuilder = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder").getConstructor(Context::class.java).newInstance(context)
        policyBuilder.javaClass.getMethod("addMix", mixClass).invoke(policyBuilder, mix)
        policyBuilder.javaClass.getMethod("setLooper", Looper::class.java).invoke(policyBuilder, looper)
        val p = policyBuilder.javaClass.getMethod("build").invoke(policyBuilder)

        val status = AudioManager::class.java.getMethod("registerAudioPolicy", p.javaClass).invoke(audioManager, p) as Int
        if (status != 0) throw IllegalStateException("registerAudioPolicy: $status")
        var pendingRecord: AudioRecord? = null
        val record = try {
            val sink = p.javaClass.getMethod("createAudioRecordSink", mixClass).invoke(p, mix) as AudioRecord?
            (sink ?: throw IllegalStateException("createAudioRecordSink refused")).also {
                pendingRecord = it
                it.startRecording()
            }
        } catch (e: Throwable) {
            runCatching { pendingRecord?.release() }
            runCatching { AudioManager::class.java.getMethod("unregisterAudioPolicy", p.javaClass).invoke(audioManager, p) }
            throw e
        }
        return Handle(audioManager, p, record)
    }
}

/** [AudioPolicyCapture] for the given usages (navigation guidance, for the car's guidance channel). */
class AudioPolicySource(
    private val context: Context,
    private val usages: IntArray,
    private val rate: Int,
    private val channels: Int,
) : PcmSource {
    private var handle: AudioPolicyCapture.Handle? = null
    override var failure: String? = null
        private set

    override fun start(): Boolean = try {
        handle = AudioPolicyCapture.open(context, context.getSystemService(AudioManager::class.java), usages, rate, channels, Looper.getMainLooper())
        true
    } catch (e: Throwable) {
        Log.w(TAG, "audio policy capture unavailable", e)
        failure = describeFailure(e)
        release()
        false
    }

    override fun read(buf: ByteArray, offset: Int, length: Int): Int = handle?.record?.read(buf, offset, length) ?: -1

    override fun release() {
        val former = handle
        handle = null
        former?.close()
    }
}

/** The root cause of a reflective failure, short. */
internal fun describeFailure(e: Throwable): String {
    var t: Throwable = e
    while (t is java.lang.reflect.InvocationTargetException && t.cause != null) t = t.cause!!
    return "${t.javaClass.simpleName}: ${t.message ?: ""}".trim()
}

private const val TAG = "AareCapture"
