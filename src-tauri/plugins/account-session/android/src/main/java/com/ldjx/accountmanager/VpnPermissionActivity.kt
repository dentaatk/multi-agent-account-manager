package com.ldjx.accountmanager

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.widget.Toast
import kotlin.concurrent.thread

class VpnPermissionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prepare = VpnService.prepare(this)
        if (prepare == null) {
            startVpn()
        } else {
            startActivityForResult(prepare, 1001)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001 && resultCode == RESULT_OK) {
            startVpn()
        } else {
            ProtonVpn.lastMessage = "Izin VPN ditolak. Tekan Nyalakan VPN lalu izinkan."
            Toast.makeText(this, ProtonVpn.lastMessage, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun startVpn() {
        val cfg = ProtonVpn.savedConfig(this)
        thread {
            val msg = try { ProtonVpn.startNow(this, cfg) }
                catch (t: Throwable) { t.message ?: "VPN gagal nyala" }
            runOnUiThread {
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }
}
