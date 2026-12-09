package net.prototux.aare

import android.content.Context
import android.util.Log
import net.prototux.aare.aap.ProtocolTrace
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The connection log: logcat (tag "Aare") plus a small file in the app's files dir
 * (connection.log), so what happened in the car can be read afterwards with adb. Thread-safe.
 */
object DiagLog {
    private const val TAG = "Aare"
    private const val MAX_FILE_BYTES = 128 * 1024
    private var file: File? = null

    @Synchronized
    fun init(context: Context) {
        if (file == null) file = File(context.filesDir, "connection.log")
    }

    @Synchronized
    fun add(message: String) {
        val line = ProtocolTrace.masked(message)
        Log.i(TAG, line)
        val f = file ?: return
        runCatching {
            // Start over when it grows too big: the last drive is what matters.
            if (f.length() > MAX_FILE_BYTES) f.renameTo(File(f.parentFile, "connection.old.log"))
            val stamp = SimpleDateFormat("dd/MM HH:mm:ss", Locale.US).format(Date())
            f.appendText("$stamp  $line\n")
        }
    }
}
