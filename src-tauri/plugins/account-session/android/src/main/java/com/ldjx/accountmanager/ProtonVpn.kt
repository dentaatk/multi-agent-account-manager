package com.ldjx.accountmanager

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.BufferedReader
import java.io.StringReader

object ProtonVpn {
    private var backend: GoBackend? = null
    private val tunnel = object : Tunnel {
        override fun getName() = "musgosip-proton"
        override fun onStateChange(newState: Tunnel.State) {}
    }
    @Volatile var active = false

    fun start(activity: Activity, configText: String): String {
        // Simpan dulu, lalu buka layar izin dari Activity (UI thread).
        // startActivity(prepare) dari thread latar tidak memunculkan dialog di Android 11.
        activity.getSharedPreferences("musgosip_vpn", Context.MODE_PRIVATE)
            .edit().putString("config", configText).apply()
        if (VpnService.prepare(activity) != null) {
            activity.runOnUiThread {
                activity.startActivity(Intent(activity, VpnPermissionActivity::class.java))
            }
            return "Izinkan VPN di layar yang muncul"
        }
        return startNow(activity, configText)
    }

    fun startNow(activity: Activity, configText: String): String {
        val parsed = Config.parse(BufferedReader(StringReader(configText.trim())))
        // Khusus MusGosip saja: hanya aplikasi ini yang lewat VPN.
        val src = parsed.getInterface()
        val ib = com.wireguard.config.Interface.Builder()
            .addAddresses(src.getAddresses())
            .addDnsServers(src.getDnsServers())
            .includeApplication(activity.packageName)
        src.getKeyPair().let { ib.setKeyPair(it) }
        src.getMtu().ifPresent { ib.setMtu(it) }
        src.getListenPort().ifPresent { ib.setListenPort(it) }
        val iface = ib.build()
        val config = Config.Builder().setInterface(iface)
            .addPeers(parsed.getPeers()).build()
        val be = backend ?: GoBackend(activity.applicationContext).also { backend = it }
        be.setState(tunnel, Tunnel.State.UP, config)
        active = true
        activity.getSharedPreferences("musgosip_vpn", Context.MODE_PRIVATE)
            .edit().putString("config", configText).apply()
        return "VPN Proton nyala khusus MusGosip"
    }

    fun stop(activity: Activity): String {
        val be = backend ?: GoBackend(activity.applicationContext).also { backend = it }
        be.setState(tunnel, Tunnel.State.DOWN, null)
        active = false
        return "VPN Proton mati"
    }

    fun savedConfig(activity: Activity): String =
        activity.getSharedPreferences("musgosip_vpn", Context.MODE_PRIVATE)
            .getString("config", "") ?: ""
}
