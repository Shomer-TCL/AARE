package net.prototux.aare.transport

import android.app.Activity
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Bundle
import net.prototux.aare.service.ProjectionService

/**
 * Receives USB_ACCESSORY_ATTACHED when a head unit switches the phone to accessory mode, hands
 * the accessory to the projection service and goes away. (An activity, because Android only
 * delivers accessory attachment, with permission granted, to activities.)
 */
class UsbAccessoryActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // before any content, so TCL's MenuBar is never added
        net.prototux.aare.TclMenuBar.beforeContent(this)
        super.onCreate(savedInstanceState)
        forward(intent)
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        forward(intent)
        finish()
    }

    private fun forward(intent: Intent?) {
        val accessory = intent?.getParcelableExtra<android.hardware.usb.UsbAccessory>(UsbManager.EXTRA_ACCESSORY) ?: return
        ProjectionService.startUsb(this, accessory)
    }
}
