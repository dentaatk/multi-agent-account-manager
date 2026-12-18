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
import com.wireguard.config.BadConfigException
import com.wireguard.android.backend.BackendException
import java.io.BufferedReader
import java.io.StringReader

object ProtonVpn {
    private var backend: GoBackend? = null
    private const val NOTIF_ID = 4711
    private const val CHANNEL = "musgosip_vpn"

    // Status asli dari callback WireGuard, bukan bendera manual.
    @Volatile var active = false
    @Volatile var verified = false // true hanya kalau server sudah membalas (rx > 0)
    @Volatile var lastMessage: String? = null // error/izin terakhir, jangan ketimpa polling jadi "mati"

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
        try { be(ctx).getState(tunnel) == Tunnel.State.UP } catch (_: Throwable) { active }

    fun rxBytes(ctx: Context): Long =
        try { be(ctx).getStatistics(tunnel).totalRx() } catch (_: Throwable) { 0L }

    fun txBytes(ctx: Context): Long =
        try { be(ctx).getStatistics(tunnel).totalTx() } catch (_: Throwable) { 0L }

    /** Config lama Proton: buang BOM/komentar, betulkan [Interface] yang kepotong. */
    fun normalize(configText: String): String {
        var text = configText.replace("\uFEFF", "").replace("\r\n", "\n").trim()
        if (text.startsWith("Interface]")) text = "[$text"
        return text.lines().filterNot { it.trimStart().startsWith("#") }.joinToString("\n").trim()
    }

    private fun redact(text: String): String =
        text.replace(Regex("[A-Za-z0-9+/]{40,}={0,2}"), "[kunci disembunyikan]")
            .replace(Regex("(?i)(PrivateKey|PresharedKey)\\s*=\\s*\\S+"), "$1 = [disembunyikan]")

    /** Pesan error UTUH: kelas + sebab berantai + detail WireGuard, kunci tetap disembunyikan. */
    fun fullError(t: Throwable): String {
        val parts = mutableListOf<String>()
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 5) {
            val detail = when (cur) {
                is BadConfigException -> {
                    val loc = cur.location?.name ?: "?"
                    val txt = cur.text?.toString()?.takeIf { it.isNotBlank() && !loc.contains("KEY") }
                    "config ${cur.section?.name}/$loc/${cur.reason?.name}" + (txt?.let { ": ${redact(it)}" } ?: "")
                }
                is BackendException -> "backend ${cur.reason?.name}" +
                    (cur.format?.joinToString(", ") { redact(it.toString()) }?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
                else -> cur.message?.takeIf { it.isNotBlank() }?.let { redact(it) }
            }
            parts.add(cur.javaClass.simpleName + (detail?.let { " ($it)" } ?: ""))
            cur = cur.cause?.takeIf { it !== cur }
            depth++
        }
        return parts.joinToString(" <- ")
    }

    /** Cek config sebelum nyala: field kepotong/disamarkan ketahuan jelas, bukan error "du". */
    fun validate(configText: String) {
        fun field(name: String): String? =
            Regex("(?im)^\\s*$name\\s*=\\s*(\\S+)").find(configText)?.groupValues?.get(1)
        val keyRe = Regex("^[A-Za-z0-9+/]{43}=$")
        val priv = field("PrivateKey")
        if (priv == null) throw IllegalStateException("Config VPN tidak utuh: PrivateKey tidak ada. Tempel ulang config Proton yang utuh.")
        if (priv.contains("*") || !keyRe.matches(priv))
            throw IllegalStateException("PrivateKey config rusak/disamarkan (bukan kunci asli 44 karakter). Tempel config Proton asli yang utuh, jangan yang *****.")
        val pub = field("PublicKey")
        if (pub == null || pub.contains("*") || !keyRe.matches(pub))
            throw IllegalStateException("PublicKey config rusak/kepotong. Tempel ulang config Proton yang utuh.")
        if (field("Address") == null)
            throw IllegalStateException("Config VPN tidak utuh: Address tidak ada. Tempel ulang config Proton yang utuh.")
        if (field("AllowedIPs") == null)
            throw IllegalStateException("Config VPN tidak utuh: AllowedIPs tidak ada. Tempel ulang config Proton yang utuh.")
        val ep = field("Endpoint")
            ?: throw IllegalStateException("Config VPN tidak utuh: Endpoint tidak ada. Tempel ulang config Proton yang utuh.")
        val host = ep.substringBeforeLast(":", "")
        val port = ep.substringAfterLast(":", "").toIntOrNull()
        if (host.length < 4 || (!host.contains(".") && !host.contains(":")) || port == null || port !in 1..65535)
            throw IllegalStateException("Endpoint config kepotong/rusak: $ep — harus host:port utuh. Tempel ulang config Proton yang utuh.")
    }

    fun noteError(t: Throwable): String {
        val full = fullError(t)
        val msg = when {
            t is IllegalStateException && !t.message.isNullOrBlank() &&
                (t.message!!.contains("Config") || t.message!!.contains("PrivateKey") ||
                 t.message!!.contains("PublicKey") || t.message!!.contains("Endpoint")) -> t.message!!
            full.contains("INVALID_KEY", true) ->
                "Config VPN rusak: kunci tidak terbaca. Tempel ulang config Proton asli yang utuh. Detail: $full"
            full.contains("DNS_RESOLUTION", true) ->
                "Server VPN tidak ketemu (DNS gagal). Cek internet/Endpoint config, atau buat config Proton baru. Detail: $full"
            full.contains("VPN_NOT_AUTHORIZED", true) || full.contains("permission", true) ->
                "Izin VPN belum diberikan. Tekan Nyalakan VPN lalu izinkan. Detail: $full"
            else -> "VPN gagal nyala: $full"
        }
        lastMessage = msg
        return msg
    }

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("musgosip_vpn", Context.MODE_PRIVATE)

    /**
     * Simpan config permanen (commit, bukan apply) supaya tidak hilang walau
     * aplikasi ditutup/dibunuh Android. Config tidak valid tidak menimpa
     * config lama yang masih bagus.
     */
    fun saveConfig(activity: Activity, rawConfig: String): String {
        val configText = normalize(rawConfig)
        if (configText.isBlank()) {
            if (savedConfig(activity).isNotBlank())
                return "Config VPN sudah tersimpan. Tinggal tekan Nyalakan VPN, tidak perlu tempel lagi."
            throw IllegalStateException("Belum ada config tersimpan. Tempel config Proton sekali, lalu tekan Simpan config.")
        }
        if (!configText.contains("[Interface]") || !configText.contains("[Peer]")) {
            throw IllegalStateException(noteError(IllegalStateException("Config VPN tidak utuh: harus ada [Interface] dan [Peer]. Tempel config Proton yang utuh.")))
        }
        try { validate(configText) } catch (t: Throwable) { throw IllegalStateException(noteError(t), t) }
        val ok = prefs(activity).edit().putString("config", configText).commit()
        if (!ok) throw IllegalStateException("Config VPN gagal disimpan di HP. Coba tekan Simpan config lagi.")
        return "Config VPN tersimpan. Lain kali tinggal tekan Nyalakan VPN, tidak perlu tempel lagi."
    }

    fun start(activity: Activity, rawConfig: String): String {
        // Kotak kosong = pakai config tersimpan. Ini inti perbaikan: dulu kotak
        // kosong dikirim apa adanya, jadi pengguna disuruh tempel berulang kali
        // padahal config sebenarnya sudah tersimpan.
        val raw = if (normalize(rawConfig).isBlank()) savedConfig(activity) else rawConfig
        if (normalize(raw).isBlank()) {
            throw IllegalStateException("Belum ada config tersimpan. Tempel config Proton sekali, lalu tekan Simpan config.")
        }
        val configText = normalize(raw)
        if (!configText.contains("[Interface]") || !configText.contains("[Peer]")) {
            throw IllegalStateException(noteError(IllegalStateException("Config VPN tidak utuh: harus ada [Interface] dan [Peer]. Tempel ulang config Proton.")))
        }
        try { validate(configText) } catch (t: Throwable) { throw IllegalStateException(noteError(t), t) }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(activity, android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                activity, arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 4712
            )
        }
        // Simpan permanen sebelum izin/nyala, biar config baru tidak hilang
        // kalau layar izin VPN ditutup di tengah jalan.
        prefs(activity).edit().putString("config", configText).commit()
        if (VpnService.prepare(activity) != null) {
            activity.runOnUiThread {
                activity.startActivity(Intent(activity, VpnPermissionActivity::class.java))
            }
            lastMessage = "Izinkan VPN di layar yang muncul, lalu tunggu sebentar."
            return lastMessage!!
        }
        return startNow(activity, configText)
    }

    fun startNow(activity: Activity, rawConfig: String): String {
      try {
        val configText = normalize(rawConfig)
        validate(configText)
        val parsed = Config.parse(BufferedReader(StringReader(configText)))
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
        // Jalur sederhana seperti MusClone yang langsung bisa: sekali setState UP,
        // tanpa restart/retry/tunggu handshake yang bisa mengganggu tunnel.
        be(activity).setState(tunnel, Tunnel.State.UP, config)
        active = true
        verified = false
        prefs(activity).edit().putString("config", configText).commit()
        showNotification(activity)
        val msg = "VPN nyala — khusus MusGosip."
        lastMessage = msg
        return msg
      } catch (t: Throwable) {
        active = false; verified = false
        throw IllegalStateException(noteError(t), t)
      }
    }

    fun stop(activity: Activity): String {
        be(activity).setState(tunnel, Tunnel.State.DOWN, null)
        active = false; verified = false; lastMessage = null
        val nm = activity.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID)
        return "VPN mati"
    }

    fun statusText(ctx: Context): String {
        if (!realActive(ctx)) {
            // Notifikasi lama jangan bohong setelah VPN mati/dicabut sistem.
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
            return lastMessage ?: "VPN mati"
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

    fun savedConfig(ctx: Context): String =
        prefs(ctx).getString("config", "") ?: ""
}
