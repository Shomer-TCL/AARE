package net.prototux.aare.car

import aap_protobuf.service.phonestatus.message.PhoneStatusInputOuterClass.PhoneStatusInput
import aap_protobuf.service.phonestatus.message.PhoneStatusOuterClass.PhoneStatus
import aap_protobuf.shared.InstrumentClusterInputOuterClass.InstrumentClusterInput.InstrumentClusterAction
import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.provider.ContactsContract
import android.telephony.TelephonyManager
import android.util.Log
import com.google.protobuf.ByteString
import net.prototux.aare.aap.AapSession
import net.prototux.aare.aap.channels.PhoneStatusChannel
import net.prototux.aare.aap.channels.sendBatteryStatus

/**
 * The phone's own state for the car: the current call and the signal on the phone status channel
 * (head units that draw their own phone screen or show calls in the cluster), and the battery
 * level and whether calls are possible on the control channel.
 *
 * Android only tells a non-dialer app about one call (idle, ringing or off-hook), so at most one
 * call is reported. Contact lookups run on the bridge thread. Call buttons and launcher state
 * are dispatched on the main thread, where the session owner can be checked.
 */
@SuppressLint("MissingPermission") // every permission is checked, or the call is wrapped
class PhoneStatusBridge(
    private val context: Context,
    private val aap: AapSession,
    /** Null when the head unit has no phone status service: battery and call availability still go out. */
    private val channel: PhoneStatusChannel?,
    private val main: Handler,
    private val isCurrent: () -> Boolean,
) {
    private val thread = HandlerThread("aare-phonestatus").apply { start() }
    private val handler = Handler(thread.looper)
    @Volatile private var running = false

    private fun ownsBridge() = running && isCurrent() && !aap.isClosed

    private var lastBattery = -1
    private var lastCritical = false
    /** The first level heard and when (elapsedRealtime), to estimate the drain before Android 12. */
    private var firstBattery = -1
    private var firstBatteryAtMs = 0L
    private var lastSent: PhoneStatus? = null

    private var callState = TelephonyManager.CALL_STATE_IDLE
    /** When the call went off-hook (elapsedRealtime), for its duration. */
    private var callSinceMs = 0L
    /** The current call already went off-hook (answered or dialled): [callSinceMs] is its start. */
    private var wasOffhook = false
    /** Keep a waiting call's broadcast from filling an already-active call's unknown number. */
    private var canFillOffhookNumber = true
    /** The active call's number: kept across a waiting call's RINGING/OFFHOOK blip so declining it doesn't lose it. */
    private var activeNumber: String? = null
    /** Whoever is ringing in right now: a fresh incoming call, or a second one waiting. */
    private var ringingNumber: String? = null

    private class Contact(val name: String?, val type: String?, val photo: ByteArray?)
    private val contacts = HashMap<String, Contact?>()

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = onBattery(i)
    }
    private val callReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION") // EXTRA_INCOMING_NUMBER: still the only number a non-dialer app gets
        override fun onReceive(c: Context, i: Intent) {
            if (!ownsBridge()) return
            // Sent twice with READ_CALL_LOG, once with the number and once without. Only
            // associate the number with a matching live state in refresh().
            val observedState = when (i.getStringExtra(TelephonyManager.EXTRA_STATE)) {
                TelephonyManager.EXTRA_STATE_RINGING -> TelephonyManager.CALL_STATE_RINGING
                TelephonyManager.EXTRA_STATE_OFFHOOK -> TelephonyManager.CALL_STATE_OFFHOOK
                else -> null
            }
            val number = if (observedState != null) i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER) else null
            refresh(observedState, number)
        }
    }
    private val tick = object : Runnable {
        override fun run() {
            if (!ownsBridge()) return
            refresh()
            // Every second during a call, for its duration; otherwise just signal and availability.
            if (ownsBridge()) handler.postDelayed(this, if (callState == TelephonyManager.CALL_STATE_IDLE) IDLE_TICK_MS else CALL_TICK_MS)
        }
    }

    fun start() {
        running = true
        // Both are system broadcasts; the battery one is sticky, so the current level comes at once.
        runCatching { context.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), null, handler) }
            .onFailure { Log.w(TAG, "no battery updates", it) }
        runCatching { context.registerReceiver(callReceiver, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED), null, handler) }
            .onFailure { Log.w(TAG, "no call-state broadcasts", it) }
        handler.post(tick)
    }

    fun stop() {
        running = false
        runCatching { context.unregisterReceiver(batteryReceiver) }
        runCatching { context.unregisterReceiver(callReceiver) }
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }

    /** The car's own call buttons. Called on the session's reader thread. */
    fun onInput(input: PhoneStatusInput) {
        main.post {
            if (!ownsBridge()) return@post
            val state = Calls.state(context)
            Log.i(TAG, "car phone input ${input.input.action} (call state $state)")
            when (input.input.action) {
                InstrumentClusterAction.ENTER, InstrumentClusterAction.CALL -> if (state == TelephonyManager.CALL_STATE_RINGING) Calls.answer(context)
                // Only decline a ringing call: BACK must never hang up an active one just because
                // the driver left the cluster screen.
                InstrumentClusterAction.BACK -> if (state == TelephonyManager.CALL_STATE_RINGING) Calls.end(context)
                // Placing a call from the car's input is left out: a stray press must never dial.
                else -> Unit
            }
            handler.post { refresh() }
        }
    }

    // ------------------------------------------------------------------ battery

    private fun onBattery(i: Intent) {
        if (!ownsBridge()) return
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        if (level < 0) return
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100).takeIf { it > 0 } ?: 100
        val percent = level * 100 / scale
        val critical = percent <= CRITICAL_PERCENT && i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) == 0
        // The broadcast comes for every voltage and temperature change: only the level matters.
        if (percent == lastBattery && critical == lastCritical) return
        lastBattery = percent
        lastCritical = critical
        if (firstBattery < 0) { firstBattery = percent; firstBatteryAtMs = SystemClock.elapsedRealtime() }
        val remaining = timeRemainingS(percent)
        if (ownsBridge()) aap.sendBatteryStatus(percent, critical, remaining)
    }

    /**
     * How long the battery lasts: Android's own discharge prediction on
     * Android 12+, otherwise the level divided by the drain seen since the session started. Null
     * when unknown (nothing drained yet, or no prediction).
     */
    private fun timeRemainingS(percent: Int): Int? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val left = runCatching { context.getSystemService(PowerManager::class.java)?.batteryDischargePrediction }.getOrNull()
            return left?.takeUnless { it.isNegative }?.seconds?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
        }
        val drained = firstBattery - percent
        val elapsedS = (SystemClock.elapsedRealtime() - firstBatteryAtMs) / 1_000
        if (drained <= 0 || elapsedS <= 0) return null
        return (percent.toLong() * elapsedS / drained).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    // ------------------------------------------------------------------ calls and signal

    private fun refresh(observedState: Int? = null, observedNumber: String? = null) {
        if (!ownsBridge()) return
        val state = Calls.state(context)
        val liveNumber = observedNumber?.takeIf { observedState == state && it.isNotBlank() }
        val now = SystemClock.elapsedRealtime()
        if (state != callState) {
            when (state) {
                TelephonyManager.CALL_STATE_IDLE -> {
                    activeNumber = null
                    ringingNumber = null
                    wasOffhook = false
                    canFillOffhookNumber = true
                }
                TelephonyManager.CALL_STATE_RINGING -> {
                    // A fresh or waiting call must not borrow a previous caller's number.
                    ringingNumber = null
                    if (wasOffhook) canFillOffhookNumber = false
                }
                TelephonyManager.CALL_STATE_OFFHOOK -> {
                    // The first answer/dial starts the timer. After call waiting, the phone
                    // cannot identify which call remained active, so preserve its existing state.
                    if (!wasOffhook) {
                        callSinceMs = now
                        activeNumber = if (callState == TelephonyManager.CALL_STATE_RINGING) ringingNumber
                            else Calls.lastPlaced?.takeIf { now - it.second < 30_000 }?.first
                        wasOffhook = true
                    }
                    ringingNumber = null
                }
            }
            callState = state
        }
        if (liveNumber != null) {
            if (state == TelephonyManager.CALL_STATE_RINGING) ringingNumber = liveNumber
            else if (state == TelephonyManager.CALL_STATE_OFFHOOK && activeNumber == null && canFillOffhookNumber) activeNumber = liveNumber
        }
        // The launcher's call screen on the car display.
        val shownNumber = if (state == TelephonyManager.CALL_STATE_RINGING) ringingNumber else activeNumber
        val who = shownNumber?.let { n -> lookup(n)?.name ?: n }
        main.post {
            if (ownsBridge()) CallScreen.update(state, who)
        }
        val ch = channel ?: return
        val status = PhoneStatus.newBuilder()
        // A signal strength is always sent: no SIM (or no reading) is 0 bars.
        status.setSignalStrength(signal() ?: 0)
        if (state != TelephonyManager.CALL_STATE_IDLE) status.addCalls(call(state, now))
        val built = status.build()
        if (built == lastSent || !ownsBridge()) return
        lastSent = built
        ch.status(built)
    }

    private fun call(state: Int, now: Long): PhoneStatus.Call {
        val ringing = state == TelephonyManager.CALL_STATE_RINGING
        val muted = !ringing && runCatching { context.getSystemService(AudioManager::class.java).isMicrophoneMute }.getOrDefault(false)
        val call = PhoneStatus.Call.newBuilder()
            .setPhoneState(when { ringing -> PhoneStatus.State.INCOMING; muted -> PhoneStatus.State.MUTED; else -> PhoneStatus.State.IN_CALL })
            .setCallDurationSeconds(if (ringing) 0 else ((now - callSinceMs) / 1000).toInt().coerceAtLeast(0))
        val number = if (ringing) ringingNumber else activeNumber
        val contact = number?.let(::lookup)
        number?.let { call.setCallerNumber(it) }
        contact?.name?.let { call.setCallerId(it) }
        contact?.type?.let { call.setCallerNumberType(it) }
        contact?.photo?.let { call.setCallerThumbnail(ByteString.copyFrom(it)) }
        return call.build()
    }

    /** Signal bars (0 to 4), as the status bar shows them; null without a SIM. TelephonyManager.signalStrength is Android 9+. */
    private fun signal(): Int? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val tm = context.getSystemService(TelephonyManager::class.java) ?: return null
        if (tm.simState != TelephonyManager.SIM_STATE_READY) return null
        return runCatching { tm.signalStrength?.level }.getOrNull()
    }

    // ------------------------------------------------------------------ contacts

    /** Name, number type and photo of [number]'s contact, once per number per connection. */
    private fun lookup(number: String): Contact? {
        if (!ownsBridge()) return null
        if (contacts.containsKey(number)) return contacts[number]
        val found = if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) null else runCatching {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            val cols = arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME, ContactsContract.PhoneLookup.TYPE,
                ContactsContract.PhoneLookup.LABEL, ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI)
            context.contentResolver.query(uri, cols, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use null
                val type = if (c.isNull(1)) null
                else ContactsContract.CommonDataKinds.Phone.getTypeLabel(context.resources, c.getInt(1), c.getString(2))?.toString()
                Contact(c.getString(0), type, c.getString(3)?.let { thumbnail(Uri.parse(it)) })
            }
        }.getOrNull()
        contacts[number] = found
        return found
    }

    /**
     * The contact's thumbnail as a PNG within [THUMB_SIZE] (well under the 256x256
     * cap, to keep the phone-status channel light): the head unit decodes the caller thumbnail
     * and refuses it unless it's PNG and within the bound, so the provider's JPEG always needs
     * re-encoding, not just the rare oversized one. [lookup] already caches this per number per
     * connection, so it isn't redone on every call status tick.
     */
    private fun thumbnail(uri: Uri): ByteArray? = runCatching {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching null
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@runCatching null
        try {
            CarImage.toCarPng(bmp, THUMB_SIZE)
        } finally {
            bmp.recycle()
        }
    }.getOrNull()

    companion object {
        private const val TAG = "AarePhoneStatus"
        private const val CALL_TICK_MS = 1_000L
        private const val IDLE_TICK_MS = 10_000L
        /** Android's own low-battery "critical" level. */
        private const val CRITICAL_PERCENT = 5
        private const val THUMB_SIZE = 96
    }
}
