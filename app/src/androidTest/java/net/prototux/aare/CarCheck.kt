package net.prototux.aare

import android.app.Activity
import android.app.Instrumentation
import android.app.UiModeManager
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Bundle
import android.util.Log
import net.prototux.aare.aap.CertificateRefusal
import net.prototux.aare.aap.PhoneIdentity
import net.prototux.aare.aap.PinRefusal
import net.prototux.aare.aap.SocketTransport
import net.prototux.aare.aap.cert.SelfSignedCertificate
import net.prototux.aare.aap.sim.HeadUnitSimulator
import net.prototux.aare.car.CarSession
import net.prototux.aare.car.CarState
import net.prototux.aare.launcher.CarApps
import net.prototux.aare.video.CarDisplay
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
        if (args.getString("session") == "true") return session(app, id)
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
                val end = System.currentTimeMillis() + 900_000
                while (property() != "close" && System.currentTimeMillis() < end) Thread.sleep(500)
            }
            runOnMainSync { car.release() }
            // Said before this process ends, which would make the Store hide it anyway.
            say(id, "let go, hidden=${targetContext.packageManager.getLaunchIntentForPackage(app) == null}")
        }
        say(id, "closed")
        finish(Activity.RESULT_OK, Bundle())
    }

    /**
     * A whole car session, the app's own [CarSession] with a simulated head unit on the other end of a socket. It
     * shows [app] in the car and stays until somebody ends the session (or debug.shomer.car says "close").
     */
    private fun session(app: String, id: String) {
        val ours = targetContext.getSystemService(UiModeManager::class.java)
        say(id, "night before ${ours.nightMode}")
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val car = HeadUnitSimulator(SocketTransport(Socket(server.inetAddress, server.localPort)), width = 800, height = 480)
        val phone = SocketTransport(server.accept())
        server.close()
        val own = SelfSignedCertificate.generate("phone")
        val ended = CountDownLatch(1)
        runOnMainSync {
            CarSession(targetContext, phone, PhoneIdentity(own.certificate, own.keyPair.private), "check", object : CarSession.Listener {
                override fun onStatus(session: CarSession, status: String) = say(id, "status $status")
                override fun onEnded(session: CarSession, reason: String, certificateRefusal: CertificateRefusal?, pinRefusal: PinRefusal?) {
                    say(id, "session ended, $reason; night ${ours.nightMode}; left ${CarSession.current != null}; " +
                        "hidden=${targetContext.packageManager.getLaunchIntentForPackage(app) == null}")
                    ended.countDown()
                }
            }).start()
        }
        car.start()
        say(id, "first picture in the car ${car.firstVideoFrame.await(60, TimeUnit.SECONDS)} error=${car.error}")
        var opened = false
        runOnMainSync { opened = CarSession.current?.open(app, CarState.displayId) == true }
        Thread.sleep(3000)
        say(id, "display ${CarState.displayId} opened $opened night in the car ${ours.nightMode}")
        say(id, "holding")
        val end = System.currentTimeMillis() + 900_000
        while (ended.count > 0 && property() != "close" && System.currentTimeMillis() < end) Thread.sleep(100)
        if (ended.count > 0) CarSession.current?.stop()
        ended.await(10, TimeUnit.SECONDS)
        say(id, "goodbye in the car ${car.byeBye.count == 0L} ${car.byeByeReason}")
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
