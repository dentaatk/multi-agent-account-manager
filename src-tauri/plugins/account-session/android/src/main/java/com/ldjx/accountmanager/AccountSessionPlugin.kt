package com.ldjx.accountmanager

import android.app.Activity
import android.content.ClipData
import android.content.ContentValues
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PersistableBundle
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.content.FileProvider
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewFeature
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Channel
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSArray
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

internal object AccountSessionLanguage {
    @Volatile
    var english = Locale.getDefault().language != "zh"

    fun text(indonesian: String, english: String): String = if (this.english) english else indonesian
}

@InvokeArg
class UiLanguageArgs {
    var english: Boolean = false
}

@InvokeArg
class SubscribeEventsArgs {
    lateinit var channel: Channel
}

@InvokeArg
class OpenSessionArgs {
    var providerId: String = ""
    var providerName: String = ""
    var uuid: String = ""
    var alias: String = ""
    var autoAlias: Boolean = false
    var entryUrl: String = ""
    var allowedHosts: Array<String> = emptyArray()
    var proxyUrl: String? = null
    var timezone: String? = null
    var timezoneInitScript: String? = null
    var switchSeq: Long = 0L
    var viewInstanceId: Long = 0L
    var isColdStart: Boolean = false
    var accounts: Array<AccountCardArg> = emptyArray()
}

@InvokeArg
class AccountCardArg { var providerId: String = ""; var uuid: String = ""; var alias: String = ""; var providerName: String = ""; var avatarUrl: String? = null }

@InvokeArg
class UpdateTitleArgs {
    var switchSeq: Long = 0L
    var title: String = ""
}

@InvokeArg
class CloseSessionArgs {
    var switchSeq: Long = 0L
}

@InvokeArg
class DeleteProfileArgs {
    var uuid: String = ""
}

@InvokeArg
class CopyProfileCookieArgs {
    var uuid: String = ""
    var url: String = ""
    var text: String? = null
}

@InvokeArg
class MobileCookieSpecArg {
    var name: String = ""
    var value: String = ""
    var domain: String = ""
    var path: String = "/"
    var secure: Boolean = true
    var httpOnly: Boolean = false
    var sameSite: String? = null
    var maxAgeSecs: Long? = null
}

@InvokeArg
class ImportProfileCookiesArgs {
    var uuid: String = ""
    var url: String = ""
    var cookies: Array<String> = emptyArray()
    var cookieSpecs: Array<MobileCookieSpecArg> = emptyArray()
}

@InvokeArg
class ExportProfileCookiesArgs {
    var uuid: String = ""
    var allowedHosts: Array<String> = emptyArray()
    var urls: Array<String> = emptyArray()
}

@InvokeArg
class OpenExternalUrlArgs {
    var url: String = ""
}

@InvokeArg
class FetchTextArgs {
    var url: String = ""
    var userAgent: String = ""
    var accept: String? = null
}

@InvokeArg
class HttpRequestArgs {
    var method: String = "GET"
    var url: String = ""
    var headers: Map<String, String>? = null
    var body: String? = null
}

@InvokeArg
class DownloadApkArgs {
    var url: String = ""
    var sha256: String? = null
    var filename: String = ""
    var userAgent: String = ""
}

@InvokeArg
class VpnArgs { var config: String = "" }

@InvokeArg
class SaveDownloadedFileArgs {
    var path: String = ""
    var filename: String = ""
    var mimeType: String = "application/octet-stream"
}

@TauriPlugin
class AccountSessionPlugin(private val activity: Activity) : Plugin(activity) {
    @Volatile
    private var lastDownloadedUrl: String? = null

    @Volatile
    private var lastDownloadedPath: String? = null

    override fun load(webView: WebView) {
        super.load(webView)
        val componentActivity = activity as? ComponentActivity ?: return
        componentActivity.onBackPressedDispatcher.addCallback(componentActivity, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("window.__musgosipBack ? window.__musgosipBack() : false") { result ->
                    if (result != "true") {
                        isEnabled = false
                        componentActivity.onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
    }

    @Command
    fun vpnSaveConfig(invoke: Invoke) {
        val cfg = invoke.parseArgs(VpnArgs::class.java).config
        thread { try { val msg = ProtonVpn.saveConfig(activity, cfg)
            invoke.resolve(JSObject().apply { put("active", ProtonVpn.realActive(activity)); put("verified", ProtonVpn.verified); put("hasConfig", ProtonVpn.savedConfig(activity).isNotBlank()); put("message", msg) })
        } catch (t: Throwable) { invoke.reject(t.message ?: "Config VPN gagal disimpan") } }
    }
    @Command
    fun vpnStart(invoke: Invoke) {
        val cfg = invoke.parseArgs(VpnArgs::class.java).config
        thread { try { val msg = ProtonVpn.start(activity, cfg)
            invoke.resolve(JSObject().apply { put("active", ProtonVpn.realActive(activity)); put("verified", ProtonVpn.verified); put("hasConfig", ProtonVpn.savedConfig(activity).isNotBlank()); put("message", msg) })
        } catch (t: Throwable) { invoke.reject(t.message ?: "VPN gagal nyala") } }
    }
    @Command
    fun vpnStop(invoke: Invoke) {
        thread { try { val msg = ProtonVpn.stop(activity)
            invoke.resolve(JSObject().apply { put("active", false); put("hasConfig", ProtonVpn.savedConfig(activity).isNotBlank()); put("message", msg) })
        } catch (t: Throwable) { invoke.reject(t.message ?: "VPN gagal mati") } }
    }
    @Command
    fun vpnStatus(invoke: Invoke) {
        invoke.resolve(JSObject().apply {
            put("active", ProtonVpn.realActive(activity))
            put("verified", ProtonVpn.rxBytes(activity) > 0)
            put("message", ProtonVpn.statusText(activity))
            put("hasConfig", ProtonVpn.savedConfig(activity).isNotBlank())
        })
    }

    @Command
    fun freeMemory(invoke: Invoke) {
        activity.runOnUiThread {
            try {
                WebView(activity).apply { clearCache(true); destroy() }
                System.gc()
                val am = activity.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                val mi = android.app.ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
                val availMb = mi.availMem / (1024 * 1024)
                invoke.resolve(JSObject().apply { put("message", "RAM dibebaskan: cache WebView dibersihkan, RAM bebas ${availMb} MB. Login tetap aman.") })
            } catch (t: Throwable) { invoke.reject(t.message ?: "Gagal bebaskan RAM") }
        }
    }

    @Command
    fun setUiLanguage(invoke: Invoke) {
        AccountSessionLanguage.english = invoke.parseArgs(UiLanguageArgs::class.java).english
        invoke.resolve(JSObject())
    }

    @Command
    fun subscribeEvents(invoke: Invoke) {
        val args = invoke.parseArgs(SubscribeEventsArgs::class.java)
        AccountSessionCoordinator.setEventChannel(args.channel)
        invoke.resolve(JSObject())
    }

    @Command
    fun checkCapabilities(invoke: Invoke) {
        activity.runOnUiThread {
            try {
                val supported = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
                val profiles = JSArray()
                if (supported) {
                    for (name in ProfileStore.getInstance().allProfileNames) {
                        profiles.put(name)
                    }
                }
                val ret = JSObject().apply {
                    put("multiProfileSupported", supported)
                    put("profileNames", profiles)
                }
                invoke.resolve(ret)
            } catch (t: Throwable) {
                invoke.reject(t.message ?: "Terjadi kesalahan saat memeriksa kemampuan Android WebView")
            }
        }
    }

    @Command
    fun openAccountSession(invoke: Invoke) {
        try {
            val args = invoke.parseArgs(OpenSessionArgs::class.java)
            activity.runOnUiThread {
                try {
                    if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                        invoke.reject("WebView sistem tidak mendukung MULTI_PROFILE")
                        return@runOnUiThread
                    }
                    if (args.isColdStart) {
                        val allNames = ProfileStore.getInstance().allProfileNames
                        if (!allNames.contains(args.uuid)) {
                            invoke.reject("Profile akun yang dikirim tidak ditemukan")
                            return@runOnUiThread
                        }
                    }

                    val spec = AndroidAccountSessionSpec(
                        providerId = args.providerId,
                        providerName = args.providerName,
                        uuid = args.uuid,
                        alias = args.alias,
                        autoAlias = args.autoAlias,
                        entryUrl = args.entryUrl,
                        allowedHosts = args.allowedHosts.toList(),
                        timezone = args.timezone,
                        timezoneInitScript = args.timezoneInitScript,
                        proxyUrl = args.proxyUrl,
                        switchSeq = args.switchSeq,
                        viewInstanceId = args.viewInstanceId,
                        isColdStart = args.isColdStart,
                        accounts = args.accounts.map { AccountCardSpec(it.providerId, it.uuid, it.alias, it.providerName, it.avatarUrl) },
                    )

                    val existing = AccountSessionCoordinator.beginSession(spec)
                    if (!AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                        invoke.reject("Permintaan beralih akun sudah kedaluwarsa")
                        return@runOnUiThread
                    }
                    if (existing != null && !existing.isFinishing && !existing.isDestroyed) {
                        existing.bindSessionSpec(spec)
                    } else {
                        val intent = Intent(activity, AccountWebActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                        activity.startActivity(intent)
                    }
                    invoke.resolve(JSObject())
                } catch (t: Throwable) {
                    invoke.reject("Gagal membuka sesi akun: ${t.message ?: t.javaClass.simpleName}")
                }
            }
        } catch (t: Throwable) {
            invoke.reject("Gagal membuka sesi akun: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    @Command
    fun updateAccountTitle(invoke: Invoke) {
        val args = invoke.parseArgs(UpdateTitleArgs::class.java)
        activity.runOnUiThread {
            AccountSessionCoordinator.markCommittedAndReveal(args.switchSeq, args.title)
            invoke.resolve(JSObject())
        }
    }

    @Command
    fun closeActiveSession(invoke: Invoke) {
        val args = invoke.parseArgs(CloseSessionArgs::class.java)
        activity.runOnUiThread {
            val previous = AccountSessionCoordinator.currentActiveSpec()
            val act = AccountSessionCoordinator.invalidateAndClose(args.switchSeq)
            act?.closeAndFinishFromManager(keepPage = previous != null && args.switchSeq > previous.switchSeq)
            invoke.resolve(JSObject())
        }
    }

    @Command
    fun deleteProfile(invoke: Invoke) {
        val args = invoke.parseArgs(DeleteProfileArgs::class.java)
        activity.runOnUiThread {
            try {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    invoke.resolve(JSObject())
                    return@runOnUiThread
                }
                if (AccountSessionCoordinator.isUuidActive(args.uuid)) {
                    invoke.reject("Tampilan Profile tujuan belum dihancurkan")
                    return@runOnUiThread
                }
                RecentAccountPages.discardProfile(args.uuid)
                val store = ProfileStore.getInstance()
                if (store.allProfileNames.contains(args.uuid)) {
                    val deleted = store.deleteProfile(args.uuid)
                    if (!deleted) {
                        invoke.reject("Profile sistem sedang digunakan, coba lagi saat aplikasi dibuka berikutnya")
                        return@runOnUiThread
                    }
                }
                invoke.resolve(JSObject())
            } catch (t: Throwable) {
                invoke.reject(t.message ?: "Gagal menghapus Profile Android")
            }
        }
    }

    @Command
    fun copyProfileCookie(invoke: Invoke) {
        val args = invoke.parseArgs(CopyProfileCookieArgs::class.java)
        activity.runOnUiThread {
            try {
                val cookies = if (!args.text.isNullOrEmpty()) {
                    args.text!!
                } else {
                    if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                        invoke.reject("WebView sistem tidak mendukung MULTI_PROFILE")
                        return@runOnUiThread
                    }
                    ProfileStore.getInstance().getProfile(args.uuid)
                        ?.cookieManager?.getCookie(args.url)
                }
                if (cookies.isNullOrEmpty()) {
                    invoke.reject("Akun ini belum memiliki Cookie yang bisa disalin, silakan login terlebih dahulu")
                    return@runOnUiThread
                }
                val clipboard = activity.getSystemService(ClipboardManager::class.java)
                if (clipboard == null) {
                    invoke.reject("Tidak dapat menulis ke papan klip sistem, silakan coba lagi")
                    return@runOnUiThread
                }
                val clip = ClipData.newPlainText("Cookie", cookies)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
                }
                clipboard.setPrimaryClip(clip)
                invoke.resolve(JSObject())
            } catch (error: Exception) {
                invoke.reject("Gagal menyalin Cookie, silakan coba lagi nanti")
            }
        }
    }

    @Command
    fun importProfileCookies(invoke: Invoke) {
        val args = invoke.parseArgs(ImportProfileCookiesArgs::class.java)
        activity.runOnUiThread {
            try {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    invoke.reject("WebView sistem tidak mendukung MULTI_PROFILE")
                    return@runOnUiThread
                }
                val cookieManager = ProfileStore.getInstance().getOrCreateProfile(args.uuid).cookieManager
                cookieManager.setAcceptCookie(true)
                val pairs = ArrayList<Pair<String, String>>()
                if (args.cookieSpecs.isNotEmpty()) {
                    for (spec in args.cookieSpecs) {
                        val name = spec.name.trim()
                        if (name.isEmpty()) continue
                        val rawDom = spec.domain.trim().lowercase()
                        val bareHost = rawDom.trimStart('.')
                        val targetUrl = if (bareHost.isNotEmpty() && !bareHost.contains('/') && !bareHost.contains(' ')) {
                            "https://$bareHost/"
                        } else {
                            args.url
                        }
                        val path = spec.path.ifBlank { "/" }
                        val maxAge = (spec.maxAgeSecs ?: 604800L).coerceIn(60L, 365L * 86400L)
                        val sb = StringBuilder()
                        sb.append(name).append('=').append(spec.value)
                        if (!name.startsWith("__Host-") && rawDom.startsWith(".")) {
                            sb.append("; Domain=").append(rawDom)
                        }
                        sb.append("; Path=").append(path)
                        sb.append("; Max-Age=").append(maxAge)
                        if (spec.secure) sb.append("; Secure")
                        if (spec.httpOnly) sb.append("; HttpOnly")
                        when (spec.sameSite?.trim()?.lowercase()) {
                            "lax" -> sb.append("; SameSite=Lax")
                            "strict" -> sb.append("; SameSite=Strict")
                            "none", "no_restriction" -> sb.append("; SameSite=None")
                        }
                        pairs.add(Pair(targetUrl, sb.toString()))
                    }
                } else {
                    for (header in args.cookies) {
                        if (header.isNotBlank()) {
                            val targetUrl = resolveCookieTargetUrl(header, args.url)
                            pairs.add(Pair(targetUrl, header))
                        }
                    }
                }
                if (pairs.isEmpty()) {
                    invoke.reject("Tidak ada Cookie yang dapat ditulis ke kontainer Android, periksa formatnya")
                    return@runOnUiThread
                }
                RecentAccountPages.discardProfile(args.uuid)
                val remaining = AtomicInteger(pairs.size)
                for ((targetUrl, header) in pairs) {
                    cookieManager.setCookie(targetUrl, header) {
                        if (remaining.decrementAndGet() == 0) {
                            cookieManager.flush()
                            invoke.resolve(JSObject())
                        }
                    }
                }
            } catch (error: Exception) {
                invoke.reject("Gagal mengimpor Cookie, periksa formatnya lalu coba lagi")
            }
        }
    }

    private fun resolveCookieTargetUrl(header: String, fallbackUrl: String): String {
        val parts = header.split(';')
        for (i in 1 until parts.size) {
            val kv = parts[i].trim()
            if (kv.startsWith("domain=", ignoreCase = true)) {
                val rawDomain = kv.substring(7).trim().trim('.', ' ', '"')
                if (rawDomain.isNotEmpty() && !rawDomain.contains('/') && !rawDomain.contains(' ')) {
                    return "https://$rawDomain/"
                }
            }
        }
        return fallbackUrl
    }

    @Command
    fun exportProfileCookies(invoke: Invoke) {
        val args = invoke.parseArgs(ExportProfileCookiesArgs::class.java)
        activity.runOnUiThread {
            try {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                    invoke.reject("WebView sistem tidak mendukung MULTI_PROFILE")
                    return@runOnUiThread
                }
                val cookieManager = ProfileStore.getInstance().getProfile(args.uuid)?.cookieManager
                val arr = JSArray()
                val allowedSet = args.allowedHosts
                    .map { it.trim().trimStart('.').lowercase() }
                    .filter { it.isNotEmpty() }
                    .toSet()
                if (cookieManager != null) {
                    val seen = HashSet<String>()
                    for (rawUrl in args.urls) {
                        val u = rawUrl.trim()
                        if (u.isEmpty()) continue
                        val host = try {
                            Uri.parse(u).host?.lowercase()?.trimStart('.') ?: ""
                        } catch (_: Exception) {
                            ""
                        }
                        if (host.isEmpty()) continue
                        val rawCookie = cookieManager.getCookie(u) ?: continue
                        for (pair in rawCookie.split(';')) {
                            val trimmed = pair.trim()
                            val eqIdx = trimmed.indexOf('=')
                            if (eqIdx <= 0) continue
                            val name = trimmed.substring(0, eqIdx).trim()
                            val value = trimmed.substring(eqIdx + 1).trim()
                            if (name.isEmpty()) continue
                            val dedupKey = "$host|$name"
                            if (!seen.add(dedupKey)) continue
                            val exportedDomain = if (!name.startsWith("__Host-") && allowedSet.contains(host)) {
                                ".$host"
                            } else {
                                host
                            }
                            val item = JSObject().apply {
                                put("name", name)
                                put("value", value)
                                put("domain", exportedDomain)
                                put("path", "/")
                                put("secure", u.startsWith("https://", ignoreCase = true))
                                put("httpOnly", false)
                                put("maxAgeSecs", 604800L)
                            }
                            arr.put(item)
                        }
                    }
                }
                val ret = JSObject().apply {
                    put("cookies", arr)
                }
                invoke.resolve(ret)
            } catch (error: Exception) {
                invoke.reject("Gagal mengekspor Cookie, silakan coba lagi nanti")
            }
        }
    }

    @Command
    fun openExternalUrl(invoke: Invoke) {
        val args = invoke.parseArgs(OpenExternalUrlArgs::class.java)
        activity.runOnUiThread {
            try {
                val uri = Uri.parse(args.url)
                val scheme = uri.scheme?.lowercase() ?: ""
                if (scheme != "http" && scheme != "https") {
                    invoke.reject("Hanya tautan eksternal http/https yang diizinkan")
                    return@runOnUiThread
                }
                val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.startActivity(intent)
                invoke.resolve(JSObject())
            } catch (t: Throwable) {
                invoke.reject(t.message ?: "Tidak dapat membuka tautan dengan browser sistem")
            }
        }
    }

    @Command
    fun openAuthTab(invoke: Invoke) {
        val args = invoke.parseArgs(OpenExternalUrlArgs::class.java)
        activity.runOnUiThread {
            try {
                val uri = Uri.parse(args.url)
                val scheme = uri.scheme?.lowercase() ?: ""
                if (scheme != "http" && scheme != "https") {
                    invoke.reject("Hanya tautan otorisasi http/https yang diizinkan")
                    return@runOnUiThread
                }
                val customTabPkg = runCatching {
                    CustomTabsClient.getPackageName(activity, null)
                }.getOrNull()
                val customTabsIntent = CustomTabsIntent.Builder()
                    .setShowTitle(true)
                    .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
                    .setInstantAppsEnabled(false)
                    .build()
                if (!customTabPkg.isNullOrBlank()) {
                    customTabsIntent.intent.`package` = customTabPkg
                }
                try {
                    customTabsIntent.launchUrl(activity, uri)
                } catch (_: Throwable) {
                    val fallback = Intent(Intent.ACTION_VIEW, uri).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                    }
                    activity.startActivity(fallback)
                }
                invoke.resolve(JSObject())
            } catch (t: Throwable) {
                invoke.reject(t.message ?: "Tidak dapat membuka jendela otorisasi")
            }
        }
    }

    @Command
    fun fetchText(invoke: Invoke) {
        val args = invoke.parseArgs(FetchTextArgs::class.java)
        thread(name = "maam-update-fetch") {
            var conn: HttpURLConnection? = null
            try {
                conn = openHttpConnection(args.url, args.userAgent, args.accept, 20_000)
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = if (stream != null) {
                    stream.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var totalRead = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            totalRead += n
                            if (totalRead > 2 * 1024 * 1024) {
                                throw IllegalStateException("Isi respons terlalu besar")
                            }
                            out.write(buf, 0, n)
                        }
                        out.toString(Charsets.UTF_8.name())
                    }
                } else {
                    ""
                }
                val ret = JSObject().apply {
                    put("status", status)
                    put("body", body)
                }
                invoke.resolve(ret)
            } catch (t: Throwable) {
                invoke.reject(t.message ?: "Permintaan jaringan gagal")
            } finally {
                conn?.disconnect()
            }
        }
    }

    @Command
    fun httpRequest(invoke: Invoke) {
        val args = invoke.parseArgs(HttpRequestArgs::class.java)
        thread(name = "maam-relay-http") {
            var conn: HttpURLConnection? = null
            try {
                val method = args.method.uppercase()
                if (method !in setOf("GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS")) {
                    throw IllegalArgumentException("Metode HTTP tidak didukung")
                }
                val parsed = URL(args.url)
                val allowLocalHttp =
                    parsed.protocol.equals("http", ignoreCase = true) && isPrivateOrLocalHost(parsed.host ?: "")
                if (!parsed.protocol.equals("https", ignoreCase = true) && !allowLocalHttp) {
                    throw IllegalArgumentException("Hanya alamat WebDAV HTTPS atau jaringan lokal (LAN) yang diizinkan")
                }
                conn = (parsed.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    requestMethod = method
                    useCaches = false
                    args.headers?.forEach { (k, v) ->
                        setRequestProperty(k, v)
                    }
                    if (args.body != null && (method == "POST" || method == "PUT")) {
                        doOutput = true
                        val bytes = args.body!!.toByteArray(Charsets.UTF_8)
                        setFixedLengthStreamingMode(bytes.size)
                        outputStream.use { it.write(bytes) }
                    }
                }
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = if (stream != null) {
                    stream.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var totalRead = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            totalRead += n
                            if (totalRead > 16 * 1024 * 1024) {
                                throw IllegalStateException("Isi respons terlalu besar")
                            }
                            out.write(buf, 0, n)
                        }
                        out.toString(Charsets.UTF_8.name())
                    }
                } else {
                    ""
                }
                val ret = JSObject().apply {
                    put("status", status)
                    put("body", body)
                }
                invoke.resolve(ret)
            } catch (t: Throwable) {
                invoke.reject(t.message ?: "Permintaan jaringan gagal")
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun isPrivateOrLocalHost(host: String): Boolean {
        val lower = host.trim().lowercase()
        if (lower == "localhost" || lower.endsWith(".local") || lower == "127.0.0.1" || lower == "::1" || lower == "[::1]") {
            return true
        }
        val parts = lower.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) {
            return false
        }
        if (parts[0] == 10 || parts[0] == 127) return true
        if (parts[0] == 192 && parts[1] == 168) return true
        if (parts[0] == 172 && parts[1] in 16..31) return true
        if (parts[0] == 169 && parts[1] == 254) return true
        return false
    }

    @Command
    fun downloadAndInstallApk(invoke: Invoke) {
        val args = invoke.parseArgs(DownloadApkArgs::class.java)
        thread(name = "maam-update-apk") {
            var conn: HttpURLConnection? = null
            val rawName = args.filename.substringAfterLast('/').substringAfterLast('\\').trim()
            val safeName = rawName
                .replace(Regex("""[^A-Za-z0-9._-]"""), "_")
                .trimStart('.')
                .ifEmpty { "update.apk" }
                .let { if (it.endsWith(".apk", ignoreCase = true)) it else "$it.apk" }
            val updatesDir = File(activity.cacheDir, "updates").apply { mkdirs() }
            val targetFile = File(updatesDir, safeName)
            val partFile = File(updatesDir, "$safeName.part")
            try {
                val expectedSha = args.sha256?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                    ?: throw IllegalStateException("Pembaruan ditolak: SHA-256 paket tidak ada, tidak aman dipasang. Unduh manual dari halaman rilis resmi.")
                val canReuse = targetFile.exists() && targetFile.length() > 0L &&
                    computeSha256Hex(targetFile) == expectedSha

                if (!canReuse) {
                    AccountSessionCoordinator.emitUpdateProgress(
                        stage = "downloading",
                        downloaded = 0L,
                        total = null,
                        percent = 0,
                        message = "Menghubungkan ke server unduhan...",
                    )
                    conn = openHttpConnection(args.url, args.userAgent, null, 60_000)
                    val status = conn.responseCode
                    if (status !in 200..299) {
                        throw IllegalStateException("Gagal mengunduh paket pembaruan (HTTP $status)")
                    }
                    val totalBytes = conn.contentLengthLong.takeIf { it > 0L }
                    val digest = MessageDigest.getInstance("SHA-256")
                    var downloaded = 0L
                    var lastEmitTime = 0L
                    var lastEmitPercent = -1

                    if (partFile.exists()) {
                        partFile.delete()
                    }
                    conn.inputStream.use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                digest.update(buf, 0, n)
                                downloaded += n
                                val pct = totalBytes?.let { ((downloaded * 100L) / it).toInt().coerceIn(0, 100) }
                                val now = System.currentTimeMillis()
                                if (now - lastEmitTime >= 150L || (pct != null && pct != lastEmitPercent)) {
                                    lastEmitTime = now
                                    if (pct != null) lastEmitPercent = pct
                                    AccountSessionCoordinator.emitUpdateProgress(
                                        stage = "downloading",
                                        downloaded = downloaded,
                                        total = totalBytes,
                                        percent = pct,
                                        message = "Mengunduh paket instalasi...",
                                    )
                                }
                            }
                            output.fd.sync()
                        }
                    }

                    AccountSessionCoordinator.emitUpdateProgress(
                        stage = "verifying",
                        downloaded = downloaded,
                        total = totalBytes,
                        percent = 100,
                        message = "Memeriksa integritas paket instalasi...",
                    )
                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (expectedSha != null && actualSha != expectedSha) {
                        partFile.delete()
                        throw IllegalStateException("Verifikasi SHA-256 paket instalasi gagal, silakan coba lagi")
                    }

                    if (targetFile.exists()) {
                        targetFile.delete()
                    }
                    if (!partFile.renameTo(targetFile)) {
                        FileInputStream(partFile).use { input ->
                            FileOutputStream(targetFile).use { output ->
                                input.copyTo(output)
                                output.fd.sync()
                            }
                        }
                        partFile.delete()
                    }

                    updatesDir.listFiles()?.forEach { f ->
                        if (f.name != targetFile.name) {
                            f.delete()
                        }
                    }
                    lastDownloadedUrl = args.url
                    lastDownloadedPath = targetFile.absolutePath
                }

                activity.runOnUiThread {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !activity.packageManager.canRequestPackageInstalls()) {
                            val permIntent = Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:${activity.packageName}"),
                            ).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            activity.startActivity(permIntent)
                            val msg = "Aktifkan dulu “Izinkan instalasi aplikasi dari sumber tidak dikenal”, lalu kembali dan ketuk Instal lagi"
                            AccountSessionCoordinator.emitUpdateProgress(
                                stage = "needs_permission",
                                downloaded = targetFile.length(),
                                total = targetFile.length(),
                                percent = 100,
                                message = msg,
                            )
                            val ret = JSObject().apply {
                                put("status", "needs_permission")
                                put("message", msg)
                            }
                            invoke.resolve(ret)
                            return@runOnUiThread
                        }

                        val apkUri = FileProvider.getUriForFile(
                            activity,
                            "${activity.packageName}.fileprovider",
                            targetFile,
                        )
                        val installIntent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(apkUri, "application/vnd.android.package-archive")
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        activity.startActivity(installIntent)
                        val msg = "Penginstal sistem sudah dibuka, ikuti petunjuk untuk menyelesaikan pembaruan"
                        AccountSessionCoordinator.emitUpdateProgress(
                            stage = "ready",
                            downloaded = targetFile.length(),
                            total = targetFile.length(),
                            percent = 100,
                            message = msg,
                        )
                        val ret = JSObject().apply {
                            put("status", "installer_launched")
                            put("message", msg)
                        }
                        invoke.resolve(ret)
                    } catch (t: Throwable) {
                        val err = t.message ?: "Gagal membuka penginstal sistem"
                        AccountSessionCoordinator.emitUpdateProgress("error", 0L, null, null, err)
                        invoke.reject(err)
                    }
                }
            } catch (t: Throwable) {
                if (partFile.exists()) {
                    partFile.delete()
                }
                val err = t.message ?: "Gagal mengunduh paket pembaruan"
                AccountSessionCoordinator.emitUpdateProgress("error", 0L, null, null, err)
                invoke.reject(err)
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun openHttpConnection(
        rawUrl: String,
        userAgent: String,
        accept: String?,
        readTimeoutMs: Int,
    ): HttpURLConnection {
        var currentUrl = URL(rawUrl)
        if (!currentUrl.protocol.equals("https", ignoreCase = true)) {
            throw IllegalArgumentException("Hanya alamat pembaruan HTTPS yang diizinkan")
        }
        for (hop in 0 until 10) {
            val conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = readTimeoutMs
                instanceFollowRedirects = false
                if (userAgent.isNotEmpty()) {
                    setRequestProperty("User-Agent", userAgent)
                }
                if (!accept.isNullOrEmpty()) {
                    setRequestProperty("Accept", accept)
                }
            }
            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 ||
                code == 308
            ) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrEmpty()) {
                    throw IllegalStateException("Pengalihan tidak memiliki header Location")
                }
                val nextUrl = URL(currentUrl, location)
                if (!nextUrl.protocol.equals("https", ignoreCase = true)) {
                    throw IllegalStateException("Pengalihan ke alamat non-HTTPS ditolak")
                }
                currentUrl = nextUrl
                continue
            }
            return conn
        }
        throw IllegalStateException("Terlalu banyak pengalihan jaringan")
    }


    // Mode Ringan: file sudah diunduh backend ke cache aplikasi. Salin
    // streaming ke koleksi publik yang benar agar video/gambar/audio
    // muncul di galeri dan file lain muncul di file manager.
    @Command
    fun saveDownloadedFile(invoke: Invoke) {
        val args = invoke.parseArgs(SaveDownloadedFileArgs::class.java)
        thread {
            try {
                val source = File(args.path).canonicalFile
                val allowedRoots = listOfNotNull(
                    activity.cacheDir,
                    activity.filesDir,
                    activity.getExternalFilesDir(null),
                    activity.externalCacheDir,
                ).map { it.canonicalFile }
                if (!source.isFile || allowedRoots.none { root ->
                        source.path == root.path || source.path.startsWith(root.path + File.separator)
                    }) {
                    throw IllegalArgumentException("File unduhan sementara tidak ditemukan")
                }
                val filename = args.filename
                    .substringAfterLast('/')
                    .substringAfterLast('\\')
                    .replace(Regex("[\\u0000-\\u001f<>:\"|?*]"), "_")
                    .trim()
                    .take(180)
                    .ifBlank { "unduhan" }
                val mimeType = args.mimeType.substringBefore(';').trim().lowercase()
                    .ifBlank { "application/octet-stream" }
                val result = copyToPublicDownloads(source, filename, mimeType)
                invoke.resolve(JSObject().apply {
                    put("filename", result.first)
                    put("locationLabel", result.second)
                })
            } catch (t: Throwable) {
                invoke.reject(t.message ?: "Gagal menyimpan unduhan ke file manager")
            }
        }
    }

    private fun copyToPublicDownloads(source: File, filename: String, mimeType: String): Pair<String, String> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = activity.contentResolver
            val (collectionUri, relativePath, locationLabel) = when {
                mimeType.startsWith("video/") -> Triple(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    "${Environment.DIRECTORY_MOVIES}/MusGosip",
                    "galeri (Movies/MusGosip)",
                )
                mimeType.startsWith("image/") -> Triple(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    "${Environment.DIRECTORY_PICTURES}/MusGosip",
                    "galeri (Pictures/MusGosip)",
                )
                mimeType.startsWith("audio/") -> Triple(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    "${Environment.DIRECTORY_MUSIC}/MusGosip",
                    "galeri (Music/MusGosip)",
                )
                else -> Triple(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    Environment.DIRECTORY_DOWNLOADS,
                    "folder Unduhan (file manager)",
                )
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val itemUri = resolver.insert(collectionUri, values)
                ?: throw IllegalStateException("Tidak dapat membuat file di file manager")
            try {
                resolver.openOutputStream(itemUri, "w")?.use { output ->
                    FileInputStream(source).use { input -> input.copyTo(output, 64 * 1024) }
                } ?: throw IllegalStateException("Tidak dapat menulis file unduhan")
                val updated = resolver.update(
                    itemUri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null,
                )
                if (updated <= 0) {
                    throw IllegalStateException("File tersimpan tapi tidak muncul di file manager")
                }
                val actualName = runCatching {
                    resolver.query(itemUri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: filename
                return actualName to locationLabel
            } catch (t: Throwable) {
                runCatching { resolver.delete(itemUri, null, null) }
                throw t
            }
        }

        val dirType = when {
            mimeType.startsWith("video/") -> Environment.DIRECTORY_MOVIES
            mimeType.startsWith("image/") -> Environment.DIRECTORY_PICTURES
            mimeType.startsWith("audio/") -> Environment.DIRECTORY_MUSIC
            else -> Environment.DIRECTORY_DOWNLOADS
        }
        val locationLabel = when (dirType) {
            Environment.DIRECTORY_MOVIES -> "galeri (Movies/MusGosip)"
            Environment.DIRECTORY_PICTURES -> "galeri (Pictures/MusGosip)"
            Environment.DIRECTORY_MUSIC -> "galeri (Music/MusGosip)"
            else -> "folder Unduhan (file manager)"
        }
        val publicBase = Environment.getExternalStoragePublicDirectory(dirType)
        val publicDir = if (dirType == Environment.DIRECTORY_DOWNLOADS) publicBase else File(publicBase, "MusGosip")
        if (!publicDir.exists() && !publicDir.mkdirs()) {
            throw IllegalStateException("Tidak dapat membuat folder unduhan publik")
        }
        var dest = File(publicDir, filename)
        if (dest.exists()) {
            val dot = filename.lastIndexOf('.')
            val stem = if (dot > 0) filename.substring(0, dot) else filename
            val ext = if (dot > 0) filename.substring(dot) else ""
            var i = 1
            while (dest.exists()) {
                dest = File(publicDir, "$stem ($i)$ext")
                i++
            }
        }
        try {
            FileInputStream(source).use { input ->
                FileOutputStream(dest).use { output -> input.copyTo(output, 64 * 1024) }
            }
        } catch (t: Throwable) {
            dest.delete()
            throw t
        }
        MediaScannerConnection.scanFile(activity, arrayOf(dest.absolutePath), arrayOf(mimeType), null)
        return dest.name to locationLabel
    }

    @Command
    fun scanQrCode(invoke: Invoke) {
        activity.runOnUiThread {
            try {
                QrScannerBridge.setCallback { content, cancelled, error ->
                    if (error != null) {
                        invoke.reject(error)
                    } else {
                        val ret = JSObject().apply {
                            put("content", content ?: "")
                            put("cancelled", cancelled)
                        }
                        invoke.resolve(ret)
                    }
                }
                val intent = Intent(activity, QrScannerActivity::class.java)
                activity.startActivity(intent)
            } catch (t: Throwable) {
                invoke.reject(t.message ?: "Tidak dapat membuka layar pemindaian QR")
            }
        }
    }

    private fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
