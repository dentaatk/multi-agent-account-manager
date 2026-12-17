package com.ldjx.accountmanager

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.jcraft.jsch.ChannelDirectTCPIP
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Properties
import java.util.concurrent.Executors

/** Tunnel SSH ke VPS: listener SOCKS5 lokal 127.0.0.1:<port acak>, tiap
 *  koneksi diteruskan lewat channel direct-tcpip JSch (setara ssh -D).
 *  JSch tidak punya dynamic forwarding bawaan, jadi SOCKS5-nya sendiri.
 *  Format: ssh://user:password@host[:port]  (port kosong = 22).
 *  Gagal = callback error, pemanggil wajib fail-closed (IP asli tidak bocor).
 *  Host key: pertama kali disimpan (TOFU), berubah = ditolak (anti MITM). */
object SshTunnel {
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var session: Session? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var activeKey: String? = null
    @Volatile private var localPort: Int = 0

    /** Normalisasi kunci tunnel: trim, buang '/' akhir, skema huruf kecil.
     *  Harus sama di semua pemanggil (pasang proxy + unduhan). */
    fun normalizeKey(url: String?): String {
        val trimmed = url?.trim()?.trimEnd('/').orEmpty()
        return if (trimmed.startsWith("ssh://", ignoreCase = true)) {
            "ssh://" + trimmed.substring(6)
        } else trimmed
    }

    fun currentLocalPort(url: String?): Int {
        val key = normalizeKey(url)
        return if (key.isNotEmpty() && key == activeKey &&
            session?.isConnected == true && serverSocket?.isClosed == false
        ) localPort else 0
    }

    fun stop() {
        executor.execute { stopLocked() }
    }

    private fun stopLocked() {
        runCatching { serverSocket?.close() }
        runCatching { session?.disconnect() }
        serverSocket = null; session = null; activeKey = null; localPort = 0
    }

    private class TofuHostKeyRepository(context: Context) : HostKeyRepository {
        private val prefs = context.getSharedPreferences("ssh_host_keys", Context.MODE_PRIVATE)

        override fun check(host: String, key: ByteArray): Int {
            val encoded = Base64.encodeToString(key, Base64.NO_WRAP)
            val stored = prefs.getString(host, null)
            return when {
                stored == null -> {
                    // Pertama kali: simpan, koneksi berikutnya wajib sama.
                    prefs.edit().putString(host, encoded).apply()
                    HostKeyRepository.OK
                }
                stored == encoded -> HostKeyRepository.OK
                else -> HostKeyRepository.CHANGED
            }
        }

        override fun add(hostkey: HostKey, ui: UserInfo?) {
            // HostKey.getKey() sudah base64.
            prefs.edit().putString(hostkey.host, hostkey.key).apply()
        }

        override fun remove(host: String, type: String) {
            prefs.edit().remove(host).apply()
        }

        override fun remove(host: String, type: String, key: ByteArray?) {
            prefs.edit().remove(host).apply()
        }

        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String, type: String): Array<HostKey> = emptyArray()
        override fun getKnownHostsRepositoryID(): String = "musgosip-tofu"
    }

    fun ensure(context: Context, url: String, onReady: (Int) -> Unit, onError: (String) -> Unit) {
        val key = normalizeKey(url)
        val cached = currentLocalPort(key)
        if (cached > 0) { onReady(cached); return }
        val appContext = context.applicationContext
        executor.execute {
            try {
                val uri = Uri.parse(key)
                val userInfo = uri.userInfo ?: throw IllegalArgumentException("Format VPS SSH harus ssh://user:password@ip-vps:22")
                val sep = userInfo.indexOf(':')
                if (sep <= 0) throw IllegalArgumentException("Format VPS SSH harus ssh://user:password@ip-vps:22")
                val user = Uri.decode(userInfo.substring(0, sep))
                val password = Uri.decode(userInfo.substring(sep + 1))
                if (password.isEmpty()) throw IllegalArgumentException("Password VPS SSH kosong")
                val host = uri.host ?: throw IllegalArgumentException("IP/host VPS kosong")
                val port = if (uri.port > 0) uri.port else 22
                stopLocked()
                val jsch = JSch()
                jsch.setHostKeyRepository(TofuHostKeyRepository(appContext))
                val s = jsch.getSession(user, host, port)
                s.setPassword(password)
                val cfg = Properties()
                cfg["StrictHostKeyChecking"] = "yes"
                cfg["PreferredAuthentications"] = "password,keyboard-interactive"
                s.setConfig(cfg)
                s.setServerAliveInterval(30_000)
                s.connect(20_000)
                val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
                session = s; serverSocket = server; activeKey = key; localPort = server.localPort
                startAcceptLoop(server, s)
                mainHandler.post { onReady(server.localPort) }
            } catch (t: Throwable) {
                stopLocked()
                val msg = (t.message ?: t.javaClass.simpleName).take(160)
                mainHandler.post { onError("VPS SSH gagal nyambung: $msg. Akun tidak dibuka agar IP asli tidak bocor.") }
            }
        }
    }

    private fun startAcceptLoop(server: ServerSocket, ssh: Session) {
        Thread {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: Throwable) {
                    break
                }
                Thread { handleSocksClient(client, ssh) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; name = "ssh-socks-accept" }.start()
    }

    /** SOCKS5 tanpa auth (listener hanya 127.0.0.1 port acak), CONNECT saja. */
    private fun handleSocksClient(client: Socket, ssh: Session) {
        var channel: ChannelDirectTCPIP? = null
        try {
            client.soTimeout = 30_000
            val input = client.getInputStream()
            val output = client.getOutputStream()
            // Greeting: VER, NMETHODS, METHODS...
            val ver = input.read()
            if (ver != 5) return
            val nMethods = input.read()
            if (nMethods <= 0) return
            val methods = ByteArray(nMethods)
            readFully(input, methods)
            if (!methods.contains(0)) {
                output.write(byteArrayOf(5, 0xFF.toByte())); output.flush(); return
            }
            output.write(byteArrayOf(5, 0)); output.flush()
            // Request: VER, CMD, RSV, ATYP, DST.ADDR, DST.PORT
            val header = ByteArray(4)
            readFully(input, header)
            if (header[0].toInt() != 5 || header[1].toInt() != 1) {
                reply(output, 7); return // command not supported
            }
            val destHost: String = when (header[3].toInt()) {
                1 -> {
                    val addr = ByteArray(4); readFully(input, addr)
                    InetAddress.getByAddress(addr).hostAddress ?: return
                }
                3 -> {
                    val len = input.read()
                    if (len <= 0) return
                    val name = ByteArray(len); readFully(input, name)
                    String(name, Charsets.UTF_8)
                }
                4 -> {
                    val addr = ByteArray(16); readFully(input, addr)
                    InetAddress.getByAddress(addr).hostAddress ?: return
                }
                else -> { reply(output, 8); return } // address type not supported
            }
            val portBytes = ByteArray(2); readFully(input, portBytes)
            val destPort = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
            if (destPort <= 0) { reply(output, 4); return }

            val ch = ssh.openChannel("direct-tcpip") as ChannelDirectTCPIP
            channel = ch
            ch.setHost(destHost)
            ch.setPort(destPort)
            ch.setOrgIPAddress(client.inetAddress?.hostAddress ?: "127.0.0.1")
            ch.setOrgPort(client.port)
            val channelIn = ch.inputStream
            val channelOut = ch.outputStream
            ch.connect(20_000)
            reply(output, 0)
            client.soTimeout = 0
            // Pipe dua arah; satu arah selesai = tutup keduanya.
            val up = Thread {
                runCatching { pipe(input, channelOut) }
                runCatching { ch.disconnect() }
                runCatching { client.close() }
            }.apply { isDaemon = true }
            up.start()
            runCatching { pipe(channelIn, output) }
            runCatching { client.close() }
            runCatching { ch.disconnect() }
        } catch (_: Throwable) {
            runCatching { reply(client.getOutputStream(), 5) }
        } finally {
            runCatching { channel?.disconnect() }
            runCatching { client.close() }
        }
    }

    private fun reply(output: OutputStream, code: Int) {
        // VER, REP, RSV, ATYP=IPv4, BND.ADDR 0.0.0.0, BND.PORT 0
        output.write(byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
        output.flush()
    }

    private fun readFully(input: InputStream, buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read < 0) throw IllegalStateException("Koneksi SOCKS terputus")
            offset += read
        }
    }

    private fun pipe(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = from.read(buffer)
            if (read < 0) break
            to.write(buffer, 0, read)
            to.flush()
        }
    }
}
