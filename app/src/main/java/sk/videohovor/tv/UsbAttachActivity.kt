package sk.videohovor.tv

import android.app.Activity
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle

/**
 * Neviditeľný príjemca USB_DEVICE_ATTACHED.
 *
 * Systém pri pripojení kamery (aj po každom štarte Shieldu) hľadá appku, ktorá ju obslúži.
 * Keď používateľ raz zvolí „Použiť predvolene pre toto USB zariadenie“, systém appke trvalo
 * udelí povolenie a pri ďalších pripojeniach už sa nepýta — spustí len túto aktivitu.
 * Tá nič nezobrazí a hneď sa zavrie, aby sa appka po reštarte Shieldu neotvárala cez TV.
 */
class UsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        val device = intent?.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
        DiagLog.i("SYSTEM", "usb_attach_intent", mapOf(
            "vid" to device?.let { "%04x".format(it.vendorId) },
            "pid" to device?.let { "%04x".format(it.productId) },
            "name" to device?.productName,
        ))
        finish()
    }
}
