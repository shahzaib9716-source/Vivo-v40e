package com.sentra.installer

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Pairing deep link target for `haven-setup://open?code=CODE&session=TOKEN`.
 *
 * (The equivalent of Pinardin's `pinardin-installer://open` scheme, rebranded
 * for Haven.) The parameters are stored in [PairingHandoff] with a 2-hour TTL,
 * then the installer is brought forward so the download / install flow can hand
 * them to the child app when it is launched.
 */
class PairingDeepLinkActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val data = intent?.data
        PairingHandoff.store(
            this,
            code = data?.getQueryParameter("code"),
            session = data?.getQueryParameter("session"),
        )

        val forward = Intent(this, MainInstallerActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(forward)
        finish()
    }
}