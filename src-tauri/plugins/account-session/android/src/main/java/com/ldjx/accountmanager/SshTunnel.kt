package com.ldjx.accountmanager

import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import java.util.Properties
import java.util.concurrent.Executors

/** Tunnel SSH ke VPS: dynamic forwarding -> SOCKS5 lokal 127.0.0.1:<port>.
 *  Format: ssh://user:password@host[:port]  (port kosong = 22).
 *  Gagal = callback error, pemanggil wajib fail-closed (IP asli tidak bocor). */
object SshTunnel {
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var session: Session? = null
    @Volatile private var activeKey: String? = null
    @Volatile private var localPort: Int = 0

    fun currentLocalPort(url: String?): Int {
        val key = url?.trim().orEmpty()
        return if (key.isNotEmpty() && key == activeKey && session?.isConnected == true) localPort else 0
    }

    fun ensure(url: String, onReady: (Int) -> Unit, onError: (String) -> Unit) {
        val key = url.trim()
        val cached = currentLocalPort(key)
        if (cached > 0) { onReady(cached); return }
        executor.execute {
            try {
                val uri = Uri.parse(key)
                val userInfo = uri.userInfo ?: throw IllegalArgumentException("Format VPS SSH harus ssh://user:password@ip-vps:22")
                val sep = userInfo.indexOf(':')
                if (sep <= 0) throw IllegalArgumentException("Format VPS SSH harus ssh://user:password@ip-vps:22")
                val user = Uri.decode(userInfo.substring(0, sep))
                val password = Uri.decode(userInfo.substring(sep + 1))
                val host = uri.host ?: throw IllegalArgumentException("IP/host VPS kosong")
                val port = if (uri.port > 0) uri.port else 22
                runCatching { session?.disconnect() }
                session = null; activeKey = null; localPort = 0
                val jsch = JSch()
                val s = jsch.getSession(user, host, port)
                s.setPassword(password)
                val cfg = Properties()
                cfg["StrictHostKeyChecking"] = "no"
                cfg["PreferredAuthentications"] = "password,keyboard-interactive"
                s.setConfig(cfg)
                s.setServerAliveInterval(30_000)
                s.connect(20_000)
                val assigned = s.setPortForwardingL("127.0.0.1", 0)
                if (assigned <= 0) { s.disconnect(); throw IllegalStateException("Tunnel SSH tidak dapat port lokal") }
                session = s; activeKey = key; localPort = assigned
                mainHandler.post { onReady(assigned) }
            } catch (t: Throwable) {
                runCatching { session?.disconnect() }
                session = null; activeKey = null; localPort = 0
                val msg = (t.message ?: t.javaClass.simpleName).take(160)
                mainHandler.post { onError("VPS SSH gagal nyambung: $msg. Akun tidak dibuka agar IP asli tidak bocor.") }
            }
        }
    }
}
