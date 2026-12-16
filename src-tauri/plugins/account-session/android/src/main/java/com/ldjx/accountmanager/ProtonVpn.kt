package com.ldjx.accountmanager

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.app.PendingIntent
import android.content.pm.PackageManager
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.BufferedReader
import java.io.StringReader

object ProtonVpn {
    private var backend: GoBackend? = null
    private const val NOTIF_ID = 4711
    private const val CHANNEL = "musgosip_vpn"

    // Status asli dari callback WireGuard, bukan bendera manual.
    @Volatile var active = false
    @Volatile var verified = false // true hanya kalau server sudah membalas (rx > 0)

    private val tunnel = object : Tunnel {
        override fun getName() = "musgosip-proton"
        override fun onStateChange(newState: Tunnel.State) {
            active = newState == Tunnel.State.UP
            if (!active) verified = false
        }
    }

    private fun be(ctx: Context): GoBackend =
        backend ?: GoBackend(ctx.applicationContext).also { backend = it }

    /** Keadaan tunnel menurut backend WireGuard sendiri. */
    fun realActive(ctx: Context): Boolean =
        backend?.getState(tunnel) == Tunnel.State.UP

    fun rxBytes(ctx: Context): Long =
        try { backend?.getStatistics(tunnel)?.totalRx() ?: 0L } catch (_: Throwable) { 0L }

    fun txBytes(ctx: Context): Long =
        try { backend?.getStatistics(tunnel)?.totalTx() ?: 0L } catch (_: Throwable) { 0L }

    fun start(activity: Activity, configText: String): String {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(activity, android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                activity, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4712
            )
        }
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
        val src = parsed.getInterface()
        val ib = com.wireguard.config.Interface.Builder()
            .addAddresses(src.getAddresses())
            .addDnsServers(src.getDnsServers())
            .includeApplication(activity.packageName)
        src.getKeyPair().let { ib.setKeyPair(it) }
        src.getMtu().ifPresent { ib.setMtu(it) }
        src.getListenPort().ifPresent { ib.setListenPort(it) }
        val config = Config.Builder().setInterface(ib.build())
            .addPeers(parsed.getPeers()).build()
        // setState melempar exception kalau izin belum ada / tunnel gagal dibuat,
        // jadi sampai sini tunnel benar-benar terdaftar di sistem Android.
        be(activity).setState(tunnel, Tunnel.State.UP, config)
        activity.getSharedPreferences("musgosip_vpn", Context.MODE_PRIVATE)
            .edit().putString("config", configText).apply()
        showNotification(activity)
        // Verifikasi jujur: tunggu balasan server (handshake) maks ~10 detik.
        verified = false
        var waited = 0
        while (waited < 10_000) {
            if (rxBytes(activity) > 0) { verified = true; break }
            Thread.sleep(500); waited += 500
        }
        return if (verified)
            "VPN Proton nyala beneran, server membalas (masuk ${rxBytes(activity)} B). Khusus MusGosip."
        else
            "VPN terdaftar di Android tapi server belum membalas (handshake belum masuk). Cek config/server Proton, atau tunggu lalu cek status lagi."
    }

    fun stop(activity: Activity): String {
        be(activity).setState(tunnel, Tunnel.State.DOWN, null)
        active = false; verified = false
        val nm = activity.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID)
        return "VPN Proton mati"
    }

    fun statusText(ctx: Context): String {
        if (!realActive(ctx)) {
            // Notifikasi lama jangan bohong setelah VPN mati/dicabut sistem.
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
            return "VPN mati"
        }
        val rx = rxBytes(ctx); val tx = txBytes(ctx)
        verified = rx > 0
        return if (verified)
            "VPN nyala beneran — masuk $rx B, keluar $tx B. Khusus MusGosip."
        else
            "VPN terdaftar di Android, server belum membalas (masuk 0 B, keluar $tx B)."
    }

    private fun showNotification(ctx: Context) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "VPN Proton MusGosip", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openIntent = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
        val pending = openIntent?.let {
            PendingIntent.getActivity(
                ctx, 0, it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        val notif = NotificationCompat.Builder(ctx, CHANNEL)
            .setContentIntent(pending)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("VPN Proton nyala")
            .setContentText("Khusus aplikasi MusGosip saja")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        nm.notify(NOTIF_ID, notif)
    }

    fun savedConfig(activity: Activity): String =
        activity.getSharedPreferences("musgosip_vpn", Context.MODE_PRIVATE)
            .getString("config", "") ?: ""
}
