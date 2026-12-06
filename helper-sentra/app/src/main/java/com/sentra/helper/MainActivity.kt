package com.sentra.helper

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Status dashboard for the device-owner helper. Every control is a 15-second setup step
 * performed once; after that EnforcementJob silently repairs Pinardin forever.
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (18 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xFF0B1220.toInt())
        }
        fun addTitle(text: String) {
            val tv = TextView(this)
            tv.text = text
            tv.textSize = 22f
            tv.setTextColor(-1)
            tv.setPadding(0, pad / 2, 0, pad / 2)
            root.addView(tv)
        }
        fun addStatus(text: String, ok: Boolean) {
            val tv = TextView(this)
            tv.text = if (ok) "OK $text" else "X $text"
            tv.textSize = 16f
            tv.setTextColor(if (ok) -0xCB6721 else -0x99A5)
            root.addView(tv)
        }
        fun addButton(text: String, onTap: () -> Unit) {
            val b = Button(this)
            b.text = text
            b.setOnClickListener { onTap() }
            root.addView(b)
        }

        addTitle("Sentra Helper")
        val owner = Enforcer.isDeviceOwner(this)
        addStatus("Device owner granted", owner)
        addStatus("Pinardin accessibility ON", Enforcer.isPinardinEnabled(this))

        if (!owner) {
            val tv = TextView(this).apply {
                text = "Become device owner by connecting this phone over USB/WiFi adb and running:\n\n" +
                    "adb shell dpm set-device-owner com.sentra.helper/.DeviceOwnerReceiver\n\n" +
                    "Remove all Google accounts first, then plug in."
                textSize = 14f
                setTextColor(0xFFCBD5E1.toInt())
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, pad, 0, pad)
            }
            root.addView(tv)
        } else {
            EnforcementJob.schedule(this)
            addStatus("15-min auto-repair scheduled", true)
            addButton("Repair Pinardin NOW") {
                if (Enforcer.enforce(this@MainActivity))
                    android.widget.Toast.makeText(this@MainActivity, "Restored!", 1).show()
                recreate()
            }
            addButton("Open Pinardin accessibility page") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        addButton("Refresh status") { recreate() }
        setContentView(root)
    }
}
