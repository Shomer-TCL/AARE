package net.prototux.aare

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Bundle
import android.util.Log
import net.prototux.aare.launcher.CarApps
import net.prototux.aare.video.CarDisplay
import java.io.File

/**
 * The car's screen without a car, for the emulator: the app's own [CarDisplay] on a picture reader instead of
 * the video encoder. Shows the car launcher, opens "app", keeps it open until the system property
 * debug.shomer.car is "close", then lets the screen go as a disconnect does. Answers go to the log (CarCheck).
 */
class CarCheck : Instrumentation() {
    private lateinit var args: Bundle

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        args = arguments
        start()
    }

    override fun onStart() {
        val app = args.getString("app")!!
        val id = args.getString("id")!!
        ImageReader.newInstance(800, 480, PixelFormat.RGBA_8888, 3).use { reader ->
            lateinit var car: CarDisplay
            runOnMainSync {
                car = CarDisplay(targetContext, 800, 480, 160, reader.surface)
                car.home()
            }
            Thread.sleep(4000)
            picture(reader, "$id-launcher")
            say(id, "shown " + CarApps.shown(targetContext).joinToString(",") { it.activityInfo.packageName })
            var opened = false
            runOnMainSync { opened = car.open(app) }
            say(id, "display ${car.id} opened $opened")
            if (opened) {
                Thread.sleep(3000)
                picture(reader, "$id-app")
                say(id, "holding")
                val end = System.currentTimeMillis() + 240_000
                while (property() != "close" && System.currentTimeMillis() < end) Thread.sleep(500)
            }
            runOnMainSync { car.release() }
            // Said before this process ends, which would make the Store hide it anyway.
            say(id, "let go, hidden=${targetContext.packageManager.getLaunchIntentForPackage(app) == null}")
        }
        say(id, "closed")
        finish(Activity.RESULT_OK, Bundle())
    }

    private fun say(id: String, what: String) { Log.i("CarCheck", "$id $what") }

    private fun property() = Runtime.getRuntime().exec(arrayOf("getprop", "debug.shomer.car"))
        .inputStream.bufferedReader().readText().trim()

    private fun picture(reader: ImageReader, name: String) {
        val image = reader.acquireLatestImage() ?: return say(name, "no picture")
        image.use {
            val plane = it.planes[0]
            val bitmap = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, it.height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(plane.buffer)
            File(targetContext.filesDir, "car-$name.png").outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
        }
    }
}
