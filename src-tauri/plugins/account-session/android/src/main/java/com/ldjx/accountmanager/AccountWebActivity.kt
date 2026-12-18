package com.ldjx.accountmanager

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.content.Context
import android.content.MutableContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.provider.MediaStore
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class AccountWebActivity : AppCompatActivity() {

    private lateinit var backBtn: FrameLayout
    private lateinit var refreshBtn: Button
    private lateinit var vpnBtn: FrameLayout
    private lateinit var vpnGlobe: GlobeView
    private lateinit var vpnLabel: TextView
    private lateinit var accountCardsRow: LinearLayout
    private lateinit var balloon: LinearLayout
    private lateinit var balloonAvatar: FrameLayout
    private lateinit var balloonName: TextView
    private var vpnPollRunnable: Runnable? = null
    private lateinit var closePopupBtn: Button
    private lateinit var mainWebContainer: FrameLayout
    private lateinit var loadingView: ProgressBar
    private lateinit var popupOverlayRoot: LinearLayout
    private lateinit var popupDomainLabel: TextView
    private lateinit var popupWebContainer: FrameLayout
    private lateinit var downloadBannerRoot: LinearLayout
    private lateinit var downloadBannerText: TextView
    private lateinit var downloadOpenBtn: Button
    private lateinit var downloadDirBtn: Button
    private lateinit var fullscreenContainer: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var currentSpec: AndroidAccountSessionSpec? = null
    private var mainWebView: WebView? = null
    private var committedAuthority: String? = null
    private var popupWebView: WebView? = null
    private var mainInputEnabled: Boolean = false
    private var popupInputEnabled: Boolean = false
    private var closingFromManager: Boolean = false
    private var capturedIdentityHint: String? = null
    private var pendingFilePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var pendingWebPermissionAllowedResources: Array<String>? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private var identityProbeRunnable: Runnable? = null
    private var probeAwaitingConfirm: Boolean = false
    // Paralel: satu unduhan lambat (VPN/4G) tidak boleh memblokir unduhan lain
    // di antrean satu jalur (banner terlihat macet padahal antre).
    private val downloadExecutor = Executors.newFixedThreadPool(3)
    private val activeDownloadKeys = java.util.Collections.synchronizedSet(HashSet<String>())
    private val activeSessionGeneration = AtomicLong(1L)
    private val blobLock = Any()
    private val pendingBlobTokens = HashMap<String, BlobInitMeta>()
    private val activeBlobSessions = HashMap<String, BlobTransferSession>()
    private val blobBridge = AndroidBlobDownloadBridge()
    private var downloadBannerHideRunnable: Runnable? = null
    private var lastDownloadedUri: Uri? = null
    private var lastDownloadedMime: String = "*/*"
    private var lastDownloadedFallbackDir: File? = null
    private var proxyOverrideApplied: Boolean = false

    private data class BlobInitMeta(
        val generation: Long,
        val defaultName: String,
        val fallbackMime: String,
        val dedupeKey: String? = null,
    )

    private data class BlobTransferSession(
        val token: String,
        val generation: Long,
        val defaultName: String,
        val tempFile: File,
        val stream: FileOutputStream,
        var mimeType: String,
        var hintName: String,
        var totalBytes: Long = 0L,
        var expectedBytes: Long = 0L,
        var lastChunkAt: Long = System.currentTimeMillis(),
        val dedupeKey: String? = null,
    )

    private data class SavedDownloadResult(
        val filename: String,
        val mimeType: String,
        val openUri: Uri?,
        val publicDownloads: Boolean,
        val fallbackDir: File?,
        val locationLabel: String = "Unduhan",
    )

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = pendingFilePathCallback ?: return@registerForActivityResult
        pendingFilePathCallback = null
        if (result.resultCode != RESULT_OK) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }
        val data = result.data
        val clip = data?.clipData
        val uris = if (clip != null && clip.itemCount > 0) {
            Array(clip.itemCount) { i -> clip.getItemAt(i).uri }
        } else {
            WebChromeClient.FileChooserParams.parseResult(result.resultCode, data)
        }
        callback.onReceiveValue(uris)
    }

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val req = pendingWebPermissionRequest ?: return@registerForActivityResult
        val targetResources = pendingWebPermissionAllowedResources ?: emptyArray()
        pendingWebPermissionRequest = null
        pendingWebPermissionAllowedResources = null
        val granted = targetResources.filter { res ->
            when (res) {
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> true
                PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                else -> false
            }
        }.toTypedArray()
        if (granted.isNotEmpty()) {
            runCatching { req.grant(granted) }.onFailure { runCatching { req.deny() } }
        } else {
            runCatching { req.deny() }
        }
    }

    companion object {
        private const val QUOTA_HOOK_INIT_SCRIPT = """
            (() => {
              try {
                if (location.protocol !== 'https:') return;
                if (window !== window.top) return;
                // Halaman login Cue ada captcha Turnstile Cloudflare:
                // jangan bungkus fetch/WebSocket/klik di sana, biarkan
                // halaman login berjalan persis seperti browser biasa.
                const __maamAuthHost = (location.hostname || '').toLowerCase();
                if ((__maamAuthHost === 'cue.im' || __maamAuthHost.endsWith('.cue.im') ||
                     __maamAuthHost === 'manus.im' || __maamAuthHost.endsWith('.manus.im')) &&
                    /^\/(login|signin|signup|auth_landing|auth|sso|verify-phone)(\/|$)/.test(location.pathname || '')) return;
                if (window.__maamNetHooked) return;
                window.__maamNetHooked = true;
                const initHost = (location.hostname || '').toLowerCase();
                const isPrimaryHost = initHost === 'muse.ai' || initHost.endsWith('.muse.ai') || initHost === 'app.hark.com' || initHost.endsWith('.hark.com') || initHost === 'cue.im' || initHost.endsWith('.cue.im') || initHost === 'manus.im' || initHost.endsWith('.manus.im') || initHost === 'doubao.com' || initHost.endsWith('.doubao.com');
                const setQuota = (text, pct) => {
                  if (!text) return;
                  const cleanPct = typeof pct === 'number' && Number.isFinite(pct)
                    ? Math.max(0, Math.min(100, Math.round(pct)))
                    : null;
                  const obj = { text: String(text).slice(0, 48), pct: cleanPct };
                  window.__maamQuota = obj;
                  try { localStorage.setItem('__maam_cached_quota__', JSON.stringify(obj)); } catch (_) {}
                };
                const saveDetail = (detail) => {
                  if (!detail || !detail.planLabel) return;
                  window.__maamQuotaDetail = detail;
                  try { localStorage.setItem('__maam_cached_quota_detail_v2__', JSON.stringify(detail)); } catch (_) {}
                  const rem = typeof detail.planUsedPercent === 'number'
                    ? Math.max(0, Math.min(100, 100 - detail.planUsedPercent))
                    : null;
                  setQuota(detail.planValue || detail.planLabel, rem);
                };
                const formatHarkReset = (iso) => {
                  if (!iso || typeof iso !== 'string') return null;
                  const d = new Date(iso);
                  if (Number.isNaN(d.getTime())) return null;
                  const pad = (n) => String(n).padStart(2, '0');
                  const hhmm = pad(d.getHours()) + ':' + pad(d.getMinutes());
                  const now = new Date();
                  const todayStart = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
                  const targetStart = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
                  const diffDays = Math.round((targetStart - todayStart) / 86400000);
                  if (diffDays === 0) return 'Reset hari ini pukul ' + hhmm;
                  if (diffDays === 1) return 'Reset besok pukul ' + hhmm;
                  if (d.getFullYear() === now.getFullYear()) {
                    return 'Reset ' + d.getDate() + '/' + (d.getMonth() + 1) + ' pukul ' + hhmm;
                  }
                  return 'Reset ' + d.getDate() + '/' + (d.getMonth() + 1) + '/' + d.getFullYear() + ' pukul ' + hhmm;
                };
                const mapHarkSub = (node) => {
                  if (!(location.hostname || '').toLowerCase().endsWith('hark.com')) return null;
                  if (!node || typeof node !== 'object') return null;
                  const meters = (node.meters && typeof node.meters === 'object' ? (node.meters.harkTokens || node.meters) : null)
                    || (node.harkTokens && typeof node.harkTokens === 'object' ? node.harkTokens : null)
                    || (('dailyLimit' in node || 'poolLimit' in node) ? node : null);
                  if (meters && typeof meters === 'object' && (typeof meters.dailyLimit === 'number' || typeof meters.poolLimit === 'number')) {
                    const rawPlan = (node.plan && typeof node.plan === 'object' && typeof node.plan.name === 'string' && node.plan.name.trim())
                      || (typeof node.planName === 'string' && node.planName.trim())
                      || (typeof node.plan === 'string' && node.plan.trim())
                      || '';
                    const shortPlan = rawPlan.replace(/^hark\s+/i, '').trim();
                    const hasDaily = typeof meters.dailyLimit === 'number' && meters.dailyLimit > 0 && typeof meters.dailyUsed === 'number';
                    const hasMonthly = typeof meters.poolLimit === 'number' && meters.poolLimit > 0 && typeof meters.poolUsed === 'number';
                    if (hasDaily || hasMonthly) {
                      const dailyPct = hasDaily ? Math.max(0, Math.min(100, Math.round((meters.dailyUsed / meters.dailyLimit) * 100))) : null;
                      const monthlyPct = hasMonthly ? Math.max(0, Math.min(100, Math.round((meters.poolUsed / meters.poolLimit) * 100))) : null;
                      if (hasDaily) {
                        return {
                          planLabel: shortPlan ? (shortPlan + ' · Harian') : 'Batas harian',
                          planValue: 'Terpakai ' + dailyPct + '%',
                          planSubtext: formatHarkReset(meters.dailyResetsAt),
                          planUsedPercent: dailyPct,
                          extraLabel: hasMonthly ? 'Batas bulanan' : null,
                          extraValue: hasMonthly ? ('Terpakai ' + monthlyPct + '%') : null,
                          extraSubtext: hasMonthly ? formatHarkReset(meters.poolResetsAt) : null,
                          extraUsedPercent: monthlyPct
                        };
                      }
                      return {
                        planLabel: shortPlan ? (shortPlan + ' · Bulanan') : 'Batas bulanan',
                        planValue: 'Terpakai ' + monthlyPct + '%',
                        planSubtext: formatHarkReset(meters.poolResetsAt),
                        planUsedPercent: monthlyPct,
                        extraLabel: null,
                        extraValue: null,
                        extraSubtext: null,
                        extraUsedPercent: null
                      };
                    }
                  }
                  const u = node.usage || node.billing || node.credits || node.subscription || node;
                  if (!u || typeof u !== 'object' || 'page' in u || 'items' in u || 'messages' in u) return null;
                  const rem = u.remaining ?? u.remaining_credits ?? u.remainingCredits ?? u.credits_remaining ?? u.creditsRemaining ?? u.balance ?? u.creditBalance ?? u.left;
                  const tot = u.total ?? u.limit ?? u.total_credits ?? u.totalCredits ?? u.max ?? u.allowance;
                  const used = u.used ?? u.used_credits ?? u.usedCredits ?? u.consumed;
                  const planName = u.plan_name || u.planName || u.plan || node.plan_name || node.planName || node.plan || (typeof node.tier === 'string' ? node.tier : null) || (typeof u.name === 'string' ? u.name : null) || 'Kuota Hark';
                  if (typeof rem === 'number' || typeof used === 'number') {
                    let usedPct = null;
                    let planVal = '';
                    if (typeof tot === 'number' && tot > 0) {
                      const actualUsed = typeof used === 'number' ? used : (tot - (typeof rem === 'number' ? rem : 0));
                      usedPct = Math.max(0, Math.min(100, Math.round((actualUsed / tot) * 100)));
                      planVal = 'Terpakai ' + usedPct + '%';
                    } else if (typeof rem === 'number') {
                      planVal = 'Sisa ' + rem;
                    }
                    const resetsAt = u.resets_at ?? u.resetsAt;
                    return {
                      planLabel: String(planName),
                      planValue: planVal,
                      planSubtext: resetsAt ? ('Reset pada ' + new Date(resetsAt).toLocaleDateString()) : (u.period ? ('Periode: ' + u.period) : null),
                      planUsedPercent: usedPct,
                      extraLabel: null,
                      extraValue: null,
                      extraSubtext: null,
                      extraUsedPercent: null
                    };
                  }
                  return null;
                };
                const mapSub = (node) => {
                  if (!node || typeof node !== 'object') return null;
                  const harkRes = mapHarkSub(node);
                  if (harkRes) return harkRes;
                  const s = (node.subscription && typeof node.subscription === 'object' && node.subscription.usage)
                    ? node.subscription
                    : node;
                  const u = s.usage;
                  if (!u || typeof u !== 'object') return null;
                  if (!('state' in u) && !('percentUsed' in u) && !('percent_used' in u) && !('quotaStatus' in u) && !('quota_status' in u)) {
                    return null;
                  }
                  const subType = s.subscriptionType || s.subscription_type || '';
                  const tierName = (s.tier && typeof s.tier.name === 'string' && s.tier.name.trim()) || '';
                  const planLabel = (typeof s.usageRowLabel === 'string' && s.usageRowLabel.trim())
                    || (typeof s.usage_row_label === 'string' && s.usage_row_label.trim())
                    || tierName
                    || (subType === 'PAID' ? 'Versi berlangganan' : subType === 'COMPLIMENTARY' ? 'Versi hadiah' : subType === 'FREE' ? 'Versi gratis' : 'Kuota dasar');
                  const rawPct = typeof u.percentUsed === 'number' ? u.percentUsed : u.percent_used;
                  const qStatus = u.quotaStatus || u.quota_status || '';
                  let planUsedPercent = null;
                  if (u.state !== 'UNLIMITED' && typeof rawPct === 'number' && Number.isFinite(rawPct)) {
                    planUsedPercent = Math.max(0, Math.min(100, Math.round(rawPct)));
                  } else if (qStatus === 'DEPLETED') {
                    planUsedPercent = 100;
                  }
                  const rawVal = (typeof s.usageRowValueLabel === 'string' && s.usageRowValueLabel.trim())
                    || (typeof s.usage_row_value_label === 'string' && s.usage_row_value_label.trim())
                    || '';
                  const planValue = rawVal
                    || (u.state === 'UNLIMITED' ? 'Kuota tanpa batas'
                      : planUsedPercent !== null ? ('Terpakai ' + planUsedPercent + '%')
                      : qStatus === 'DEPLETED' ? 'Habis'
                      : qStatus === 'LOW' ? 'Kuota menipis'
                      : 'Kuota mencukupi');
                  let planSubtext = (typeof s.statusSubtitle === 'string' && s.statusSubtitle.trim())
                    || (typeof s.status_subtitle === 'string' && s.status_subtitle.trim())
                    || (typeof s.usageRowFooter === 'string' && s.usageRowFooter.trim())
                    || (typeof s.usage_row_footer === 'string' && s.usage_row_footer.trim())
                    || null;
                  if (!planSubtext) {
                    const rawReset = u.resetsAt ?? u.resets_at;
                    if (typeof rawReset === 'number' && rawReset > 1000000000) {
                      const ms = rawReset > 100000000000 ? rawReset : rawReset * 1000;
                      const d = new Date(ms);
                      if (!Number.isNaN(d.getTime())) {
                        planSubtext = 'Reset pada ' + d.getDate() + '/' + (d.getMonth() + 1);
                      }
                    }
                  }
                  const topupVal = (typeof s.topupRowValueLabel === 'string' && s.topupRowValueLabel.trim())
                    || (typeof s.topup_row_value_label === 'string' && s.topup_row_value_label.trim())
                    || '';
                  const topupBal = typeof s.topupBalance === 'number' ? s.topupBalance : s.topup_balance;
                  const topupTot = typeof s.topupTotal === 'number' ? s.topupTotal : s.topup_total;
                  let extraLabel = null;
                  let extraValue = null;
                  let extraSubtext = null;
                  let extraUsedPercent = null;
                  if (topupVal || (typeof topupTot === 'number' && topupTot > 0)) {
                    extraLabel = (typeof s.topupRowLabel === 'string' && s.topupRowLabel.trim())
                      || (typeof s.topup_row_label === 'string' && s.topup_row_label.trim())
                      || 'Kuota penggunaan tambahan';
                    if (typeof topupTot === 'number' && topupTot > 0 && typeof topupBal === 'number') {
                      extraUsedPercent = Math.max(0, Math.min(100, Math.round(((topupTot - topupBal) / topupTot) * 100)));
                    }
                    extraValue = topupVal || (extraUsedPercent !== null ? ('Terpakai ' + extraUsedPercent + '%') : null);
                    extraSubtext = 'Tidak pernah kedaluwarsa';
                  }
                  return {
                    planLabel,
                    planValue,
                    planSubtext,
                    planUsedPercent,
                    extraLabel,
                    extraValue,
                    extraSubtext,
                    extraUsedPercent
                  };
                };
                window.__maamMapSub = mapSub;
                window.__maamSaveDetail = saveDetail;
                window.__maamRefreshHarkQuota = async (force) => {
                  if (window.__maamQuotaInflight) return;
                  const now = Date.now();
                  if (!force && window.__maamQuotaFetchedAt && now - window.__maamQuotaFetchedAt < 90000) return;
                  const curHost = (location.hostname || '').toLowerCase();
                  if (curHost !== 'app.hark.com' && !curHost.endsWith('.hark.com')) return;
                  window.__maamQuotaInflight = true;
                  try {
                    const fetchFn = window.__maamOrigFetch || window.fetch;
                    const res = await fetchFn.call(window, '/api/billing/summary', {
                      credentials: 'include',
                      headers: { Accept: 'application/json' }
                    });
                    if (res && res.ok) {
                      const data = await res.json();
                      const mapped = mapHarkSub(data);
                      if (mapped) {
                        window.__maamQuotaFetchedAt = Date.now();
                        saveDetail(mapped);
                      }
                    }
                    if (!window.__maamApiEmail) {
                      try {
                        const profRes = await fetchFn.call(window, '/api/profile', {
                          credentials: 'include',
                          headers: { Accept: 'application/json' }
                        });
                        if (profRes && profRes.ok) {
                          const prof = await profRes.json();
                          if (prof && typeof prof.email === 'string' && prof.email.includes('@')) {
                            window.__maamApiEmail = prof.email.trim().toLowerCase();
                          }
                        }
                      } catch (_) {}
                    }
                  } catch (_) {
                  } finally {
                    window.__maamQuotaInflight = false;
                  }
                };
                const inspectNode = (node, depth, skipSub) => {
                  if (!node || typeof node !== 'object' || depth > 6) return;
                  if (Array.isArray(node)) {
                    for (let i = 0; i < node.length && i < 15; i++) inspectNode(node[i], depth + 1, skipSub);
                    return;
                  }
                  if (typeof node.email === 'string' && /^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}$/.test(node.email.trim())) {
                    window.__maamApiEmail = node.email.trim().toLowerCase();
                  }
                  let nextSkipSub = Boolean(skipSub);
                  if (!nextSkipSub) {
                    const mapped = mapSub(node);
                    if (mapped) {
                      saveDetail(mapped);
                      nextSkipSub = true;
                    }
                  }
                  const remCredits = node.remaining_credits ?? node.credits_remaining ?? node.credit_balance ?? node.quota_remaining;
                  if (typeof remCredits === 'number' && Number.isFinite(remCredits)) {
                    const total = node.total_credits ?? node.monthly_limit ?? node.quota_limit;
                    if (typeof total === 'number' && total > 0) {
                      const pct = Math.max(0, Math.min(100, Math.round((remCredits / total) * 100)));
                      setQuota('Sisa ' + remCredits + '/' + total, pct);
                    } else {
                      setQuota('Sisa kuota ' + remCredits, null);
                    }
                  }
                  if (node.code === 'out_of_credits' || node.error === 'rate_limit_exceeded') {
                    setQuota('Kuota habis', 0);
                  }
                  const keys = Object.keys(node);
                  for (let i = 0; i < keys.length && i < 24; i++) {
                    const v = node[keys[i]];
                    if (v && typeof v === 'object') inspectNode(v, depth + 1, nextSkipSub);
                  }
                };
                const inspectText = (txt) => {
                  if (typeof txt !== 'string' || txt.length < 2 || txt.length > 600000) return;
                  if (!/percent_used|percentUsed|quota_status|quotaStatus|usage_row_value_label|usageRowValueLabel|topup_balance|topupBalance|remaining_credits|credit_balance|out_of_credits|UNLIMITED|email|credits|allowance|balance|usage|tokens|billing|subscription|harkTokens|dailyLimit|dailyUsed|poolLimit|poolUsed|dailyResetsAt|poolResetsAt|meters/i.test(txt)) return;
                  try {
                    inspectNode(JSON.parse(txt), 0, false);
                    return;
                  } catch (_) {}
                  const lines = txt.split('\n');
                  for (let i = 0; i < lines.length && i < 80; i++) {
                    const idx = lines[i].indexOf(':');
                    if (idx > 0 && idx < 12) {
                      const rest = lines[i].slice(idx + 1).trim();
                      if (rest.startsWith('{') || rest.startsWith('[')) {
                        try { inspectNode(JSON.parse(rest), 0, false); } catch (_) {}
                      }
                    }
                  }
                };
                if (isPrimaryHost) {
                  const origFetch = window.fetch;
                  if (typeof origFetch === 'function') {
                    window.__maamOrigFetch = origFetch;
                    window.fetch = function(...args) {
                      const reqUrl = typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url) || '';
                      const p = origFetch.apply(this, args);
                      p.then((res) => {
                        try {
                          const ct = (res.headers && res.headers.get('content-type')) || '';
                          if (!ct.includes('event-stream') && !ct.includes('ndjson') && !ct.includes('stream') && (ct.includes('json') || ct.includes('text'))) {
                            res.clone().text().then(inspectText).catch(() => {});
                          }
                          if (reqUrl.includes('/api/messages') && initHost.endsWith('hark.com')) {
                            clearTimeout(window.__maamPostHarkChatTimer);
                            window.__maamPostHarkChatTimer = setTimeout(() => {
                              if (typeof window.__maamRefreshHarkQuota === 'function') {
                                window.__maamRefreshHarkQuota(true);
                              }
                            }, 6000);
                          }
                        } catch (_) {}
                      }).catch(() => {});
                      return p;
                    };
                  }
                  const OrigWS = window.WebSocket;
                  const skipWsHook = initHost === 'muse.ai' || initHost.endsWith('.muse.ai');
                  if (!skipWsHook && typeof OrigWS === 'function') {
                    window.WebSocket = new Proxy(OrigWS, {
                      construct(target, args, newTarget) {
                        const ws = Reflect.construct(target, args, newTarget);
                        ws.addEventListener('message', (ev) => {
                          if (typeof ev.data === 'string') inspectText(ev.data);
                        });
                        return ws;
                      }
                    });
                  }
                }
                if (!window.__maamDownloadNameHooked) {
                  window.__maamDownloadNameHooked = true;
                  // Banyak situs (ChatGPT dll) langsung revokeObjectURL setelah
                  // klik unduh. Unduhan blob kita dibaca async lewat bridge,
                  // jadi tunda revoke blob yang baru diklik agar tidak hilang
                  // sebelum sempat dibaca (banner macet/gagal diam-diam).
                  try {
                    const origRevoke = URL.revokeObjectURL.bind(URL);
                    URL.revokeObjectURL = function(u) {
                      try {
                        const last = window.__maamLastDownload;
                        if (last && last.url === u && Date.now() - last.ts < 120000) {
                          setTimeout(() => { try { origRevoke(u); } catch (_) {} }, 120000);
                          return;
                        }
                      } catch (_) {}
                      return origRevoke(u);
                    };
                  } catch (_) {}
                  document.addEventListener('click', (ev) => {
                    try {
                      const a = ev.target && ev.target.closest ? ev.target.closest('a[href]') : null;
                      if (!a) return;
                      const dl = a.getAttribute('download');
                      const href = a.href || a.getAttribute('href') || '';
                      if (!/^(https?:|blob:|data:)/i.test(href)) return;
                      let path = '';
                      try { path = new URL(href).pathname.toLowerCase(); } catch (_) {}
                      const ext = path.includes('.') ? path.split('.').pop() : '';
                      const fileExts = ['pdf','zip','rar','7z','tar','gz','tgz','png','jpg','jpeg','gif','webp','svg','bmp','mp4','mov','webm','mkv','avi','mp3','wav','m4a','ogg','flac','csv','tsv','json','txt','md','xml','doc','docx','xls','xlsx','ppt','pptx','apk'];
                      const label = ((a.getAttribute('aria-label') || '') + ' ' + (a.title || '') + ' ' + (a.textContent || '')).toLowerCase();
                      const wantsDownload = /unduh|download|simpan file|save file/.test(label);
                      const isFile = fileExts.includes(ext);
                      if (dl !== null || href.startsWith('blob:') || href.startsWith('data:') || (isFile && wantsDownload)) {
                        window.__maamLastDownload = { url: href, name: (dl || '').trim(), ts: Date.now() };
                        // Jalur sendiri: jangan serahkan ke navigasi WebView
                        // (blob a[download] sering tidak memicu DownloadListener,
                        // URL file bertanda tangan cuma diputar/diblokir host).
                        // Bridge native yang mengunduh ke file manager/galeri.
                        const bridge = window.__maamAndroidDownload;
                        if (bridge && typeof bridge.downloadUrl === 'function') {
                          ev.preventDefault();
                          ev.stopPropagation();
                          bridge.downloadUrl(href, (dl || '').trim());
                        }
                      } else if (isFile) {
                        window.__maamLastDownload = { url: href, name: '', ts: Date.now() };
                      }
                    } catch (_) {}
                  }, true);
                }
              } catch (_) {}
            })();
        """

        private const val ANDROID_DOWNLOAD_BRIDGE_NAME = "__maamAndroidDownload"
        private const val MAX_BLOB_DOWNLOAD_BYTES = 2L * 1024L * 1024L * 1024L

        private val DOWNLOAD_HINT_EXTENSIONS = setOf(
            "pdf", "zip", "rar", "7z", "tar", "gz", "tgz",
            "png", "jpg", "jpeg", "gif", "webp", "svg", "bmp", "ico",
            "mp4", "mov", "webm", "mkv", "avi", "mp3", "wav", "m4a", "ogg", "flac",
            "csv", "tsv", "json", "txt", "md", "xml", "yaml", "yml",
            "doc", "docx", "xls", "xlsx", "ppt", "pptx", "apk",
        )

        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"

        // Akal desktop untuk Cue/Manus di Android: UA desktop saja tidak
        // cukup, situs masih membaca viewport HP, sentuh, dan platform
        // Android lalu membuang ke landing "Unduh untuk Android".
        // Skrip document-start ini membuat halaman non-login terlihat
        // seperti Chrome desktop: viewport layout 1280 (di-zoom-out
        // WebView, bisa pinch-zoom), platform MacIntel, userAgentData
        // macOS non-mobile, maxTouchPoints 0, layar 1440x900, dan
        // matchMedia pointer/hover desktop. Halaman login SENGAJA tidak
        // disentuh: di sana UA Android asli + sinyal asli supaya captcha
        // Turnstile tetap lolos.
        private const val CUE_DESKTOP_EMULATION_SCRIPT = """
            (() => {
              try {
                const host = (location.hostname || '').toLowerCase();
                if (host !== 'cue.im' && !host.endsWith('.cue.im') &&
                    host !== 'manus.im' && !host.endsWith('.manus.im')) return;
                if (/^\/(login|signin|signup|auth_landing|auth|sso|verify-phone)(\/|$)/.test(location.pathname || '')) return;
                if (window.__maamCueDesktop) return;
                window.__maamCueDesktop = true;
                const def = (obj, key, value) => {
                  try { Object.defineProperty(obj, key, { get: () => value, configurable: true }); } catch (_) {}
                };
                def(navigator, 'platform', 'MacIntel');
                def(navigator, 'vendor', 'Google Inc.');
                def(navigator, 'maxTouchPoints', 0);
                def(navigator, 'hardwareConcurrency', 8);
                def(navigator, 'deviceMemory', 8);
                const brands = [
                  { brand: 'Chromium', version: '136' },
                  { brand: 'Google Chrome', version: '136' },
                  { brand: 'Not.A/Brand', version: '99' }
                ];
                def(navigator, 'userAgentData', {
                  brands,
                  mobile: false,
                  platform: 'macOS',
                  getHighEntropyValues: async () => ({
                    architecture: 'arm',
                    bitness: '64',
                    brands,
                    fullVersionList: brands.map((b) => ({ brand: b.brand, version: b.version + '.0.0.0' })),
                    mobile: false,
                    model: '',
                    platform: 'macOS',
                    platformVersion: '15.0.0',
                    uaFullVersion: '136.0.0.0',
                    wow64: false
                  }),
                  toJSON: () => ({ brands, mobile: false, platform: 'macOS' })
                });
                def(screen, 'width', 1440);
                def(screen, 'height', 900);
                def(screen, 'availWidth', 1440);
                def(screen, 'availHeight', 900);
                def(screen, 'colorDepth', 24);
                def(screen, 'pixelDepth', 24);
                try { delete window.ontouchstart; } catch (_) {}
                const origMatchMedia = window.matchMedia.bind(window);
                window.matchMedia = (query) => {
                  const q = String(query || '').toLowerCase();
                  if (/pointer:\s*coarse|any-pointer:\s*coarse|hover:\s*none|any-hover:\s*none/.test(q)) {
                    return { matches: false, media: query, onchange: null, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {}, dispatchEvent: () => false };
                  }
                  if (/pointer:\s*fine|any-pointer:\s*fine|hover:\s*hover|any-hover:\s*hover/.test(q)) {
                    return { matches: true, media: query, onchange: null, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {}, dispatchEvent: () => false };
                  }
                  return origMatchMedia(query);
                };
                const DESKTOP_VIEWPORT = 'width=1280, minimum-scale=0.25, maximum-scale=5, user-scalable=yes';
                const applyViewport = () => {
                  try {
                    let meta = document.querySelector('meta[name="viewport"]');
                    if (!meta && document.head) {
                      meta = document.createElement('meta');
                      meta.setAttribute('name', 'viewport');
                      document.head.appendChild(meta);
                    }
                    if (meta && meta.getAttribute('content') !== DESKTOP_VIEWPORT) {
                      meta.setAttribute('content', DESKTOP_VIEWPORT);
                    }
                  } catch (_) {}
                };
                applyViewport();
                document.addEventListener('DOMContentLoaded', applyViewport, { once: true });
                try {
                  new MutationObserver(applyViewport).observe(document.documentElement, {
                    childList: true, subtree: true, attributes: true, attributeFilter: ['content']
                  });
                } catch (_) {}
              } catch (_) {}
            })();
        """

        private fun sanitizeAndroidUserAgent(raw: String): String {
            return raw
                .replace("; wv)", ")")
                .replace(Regex("""Version/\d+(?:\.\d+)*\s+"""), "")
        }

        private fun parseContentDispositionFilename(header: String?): String? {
            if (header.isNullOrBlank()) return null
            val extMatch = Regex("""filename\*\s*=\s*(?:UTF-8|utf-8)''([^;\r\n]+)""").find(header)
            if (extMatch != null) {
                val decoded = runCatching {
                    URLDecoder.decode(extMatch.groupValues[1].trim().trim('"', '\''), "UTF-8")
                }.getOrNull()?.trim()
                if (!decoded.isNullOrEmpty()) return decoded
            }
            val plainMatch = Regex("""filename\s*=\s*(?:"([^"\r\n]+)"|([^;\r\n]+))""", RegexOption.IGNORE_CASE).find(header)
            val raw = plainMatch?.groupValues?.get(1)?.ifEmpty { plainMatch.groupValues[2] }?.trim()
            return raw?.trim('"', '\'')?.takeIf { it.isNotEmpty() }
        }

        private fun sanitizeDownloadFilename(rawName: String?, mimeType: String?): String {
            val cleaned = (rawName ?: "")
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .replace(Regex("""[\r\n\t\u0000-\u001F]"""), "")
                .replace(Regex("""[:*?"<>|]"""), "_")
                .trim()
                .trimStart('.')
            var base = if (cleaned.isEmpty()) "download_${System.currentTimeMillis()}" else cleaned
            if (base.length > 180) {
                val dotIdx = base.lastIndexOf('.')
                val extPart = if (dotIdx > 0 && base.length - dotIdx <= 10) base.substring(dotIdx) else ""
                base = base.substring(0, 180 - extPart.length).trimEnd() + extPart
            }
            val cleanMime = mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            val hasExt = base.contains('.') && base.substringAfterLast('.').length in 1..8
            if (!hasExt && cleanMime.isNotEmpty() && cleanMime != "application/octet-stream") {
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(cleanMime)
                if (!ext.isNullOrEmpty()) {
                    return "$base.$ext"
                }
            }
            return base
        }

        private fun resolveMimeType(filename: String, declaredMime: String?): String {
            val trimmed = declaredMime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            val ext = filename.substringAfterLast('.', "").lowercase()
            val extMime = if (ext.isNotEmpty()) {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            } else null
            // Ekstensi media menentukan galeri: .mp4 bermime octet-stream/
            // salah keluarga tetap harus jadi video/* agar masuk galeri.
            if (extMime != null && (extMime.startsWith("video/") ||
                    extMime.startsWith("image/") || extMime.startsWith("audio/")) &&
                !trimmed.startsWith(extMime.substringBefore('/'))
            ) {
                return extMime
            }
            if (trimmed.isNotEmpty() && trimmed != "application/octet-stream") {
                return trimmed
            }
            if (extMime != null) return extMime
            return trimmed.ifEmpty { "application/octet-stream" }
        }

        private val NON_MEDIA_FILE_EXTENSIONS = setOf(
            "pdf", "zip", "rar", "7z", "tar", "gz", "tgz",
            "csv", "tsv", "json", "txt", "md", "xml", "yaml", "yml",
            "doc", "docx", "xls", "xlsx", "ppt", "pptx", "apk",
        )

        private fun shouldInterceptUrlAsDownload(
            uri: Uri?,
            isRedirect: Boolean,
            isPopup: Boolean = false,
        ): Boolean {
            if (uri == null) return false
            val scheme = uri.scheme?.lowercase().orEmpty()
            if (scheme == "data") return true
            if (scheme != "https" && scheme != "http") return false
            val queryNames = runCatching { uri.queryParameterNames }.getOrDefault(emptySet())
            if (queryNames.any {
                    it.equals("response-content-disposition", ignoreCase = true) ||
                        it.equals("rscd", ignoreCase = true) ||
                        it.equals("download", ignoreCase = true)
                }
            ) {
                return true
            }
            val disp = runCatching { uri.getQueryParameter("response-content-disposition") }.getOrNull().orEmpty()
            if (disp.contains("attachment", ignoreCase = true)) {
                return true
            }
            val lastSeg = uri.lastPathSegment.orEmpty().lowercase()
            val ext = lastSeg.substringAfterLast('.', "")
            // File non-media: klik = unduh, jangan navigasi/diblokir host.
            if (ext in NON_MEDIA_FILE_EXTENSIONS) {
                return true
            }
            // Media: redirect/popup (target=_blank tombol unduh Muse dll)
            // = unduh ke galeri. Klik media di frame utama tetap pratinjau.
            if ((isRedirect || isPopup) && ext in DOWNLOAD_HINT_EXTENSIONS) {
                return true
            }
            return false
        }

        private fun isSameSiteOrAllowedHost(initialHost: String?, targetHost: String?, allowedHosts: List<String>): Boolean {
            if (initialHost.isNullOrBlank() || targetHost.isNullOrBlank()) return false
            val a = initialHost.lowercase()
            val b = targetHost.lowercase()
            if (a == b) return true
            for (allowed in allowedHosts) {
                if (allowed == "*") continue
                val clean = allowed.lowercase()
                val aMatch = a == clean || a.endsWith(".$clean")
                val bMatch = b == clean || b.endsWith(".$clean")
                if (aMatch && bMatch) return true
            }
            return false
        }

        private const val IDENTITY_PROBE_SCRIPT = QUOTA_HOOK_INIT_SCRIPT + """
            (() => {
              try {
                if (!window.__maamHooked) {
                  window.__maamHooked = true;
                  const saveVal = (el) => {
                    if (!el || typeof el.value !== 'string') return;
                    const v = el.value.trim();
                    if (/^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}$/.test(v)) {
                      window.__maamTyped = v.toLowerCase();
                      try { sessionStorage.setItem('__maam_typed_identity__', window.__maamTyped); } catch (_) {}
                    }
                  };
                  document.addEventListener('input', (e) => saveVal(e.target), true);
                  document.addEventListener('change', (e) => saveVal(e.target), true);
                }
                document.querySelectorAll('input').forEach((el) => {
                  const v = (el.value || '').trim();
                  if (/^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}$/.test(v)) {
                    window.__maamTyped = v.toLowerCase();
                    try { sessionStorage.setItem('__maam_typed_identity__', window.__maamTyped); } catch (_) {}
                  }
                });
                let typed = window.__maamTyped || '';
                try { typed = typed || sessionStorage.getItem('__maam_typed_identity__') || ''; } catch (_) {}
                const host = (location.hostname || '').toLowerCase();
                const path = (location.pathname || '').toLowerCase();
                const isCustom = Boolean(window.__maamIsCustom);
                const customHost = (window.__maamCustomHost || '').toLowerCase();
                const matchesDomain = (h, d) => Boolean(d) && (h === d || h.endsWith('.' + d));
                const baseDomain = (h) => {
                  const parts = (h || '').split('.').filter(Boolean);
                  return parts.length >= 2 ? parts.slice(-2).join('.') : h;
                };
                const customBase = isCustom ? baseDomain(customHost) : '';
                const isPrimary = isCustom
                  ? (matchesDomain(host, customHost) || matchesDomain(host, customBase))
                  : (host === 'muse.ai' || host.endsWith('.muse.ai') || host === 'app.hark.com' || host.endsWith('.hark.com') || host === 'cue.im' || host.endsWith('.cue.im') || host === 'manus.im' || host.endsWith('.manus.im') || host === 'doubao.com' || host.endsWith('.doubao.com'));
                const isExternalLoginHost =
                  host === 'meta.com' || host.endsWith('.meta.com') ||
                  host === 'facebook.com' || host.endsWith('.facebook.com') ||
                  host === 'appleid.apple.com' ||
                  (isCustom && (
                    matchesDomain(host, 'auth.openai.com') ||
                    matchesDomain(host, 'auth0.openai.com') ||
                    matchesDomain(host, 'accounts.anthropic.com') ||
                    matchesDomain(host, 'accounts.x.ai') ||
                    matchesDomain(host, 'login.microsoftonline.com') ||
                    matchesDomain(host, 'login.live.com') ||
                    matchesDomain(host, 'accounts.google.com')
                  ));
                const makeLoggedOut = () => {
                  window.__maamQuota = null;
                  window.__maamQuotaDetail = null;
                  try {
                    localStorage.removeItem('__maam_cached_quota__');
                    localStorage.removeItem('__maam_cached_quota_detail_v2__');
                  } catch (_) {}
                  return JSON.stringify({ auth: false, loggedOut: true, typed, email: '' });
                };
                const makeLoading = () => JSON.stringify({ auth: false, loggedOut: false, typed, email: '' });
                if (document.readyState === 'loading') {
                  return makeLoading();
                }
                const loginInputs = document.querySelectorAll('input[type="email"], input[type="password"], input[autocomplete="one-time-code"], input[placeholder*="邮箱"], input[placeholder*="手机"], input[placeholder*="email" i], input[placeholder*="phone" i]');
                const hasVisibleLoginInput = () => {
                  for (const inp of loginInputs) {
                    if (inp.disabled || inp.readOnly) continue;
                    const r = inp.getBoundingClientRect();
                    if (r.width > 20 && r.height > 15) return true;
                  }
                  return false;
                };
                const hasChatComposer = Array.from(document.querySelectorAll('textarea, [contenteditable="true"]')).some((el) => {
                  if (el.disabled || el.readOnly) return false;
                  const r = el.getBoundingClientRect();
                  return r.width > 120 && r.height > 20;
                });
                if (isExternalLoginHost) {
                  if (/^\/(login|signin|signup|auth)\b/.test(path) || hasVisibleLoginInput()) {
                    return makeLoggedOut();
                  }
                  return makeLoading();
                }
                if (!isPrimary) {
                  return makeLoading();
                }
                if (host === 'cue.im' || host.endsWith('.cue.im') || host === 'manus.im' || host.endsWith('.manus.im')) {
                  const hasCueTok = /(?:^|;\s*)(?:cue_session_id|session_id)=[^;]+/.test(document.cookie || '');
                  const isCueLanding = (host === 'cue.im' || host.endsWith('.cue.im')) && (path === '' || path === '/login-success' || /^\/(?:[a-z]{2}(?:-[a-z]{2})?)?\/?$/.test(path));
                  if (isCueLanding) {
                    // Mode desktop Cue: root cue.im dibuka dengan UA +
                    // viewport desktop (lihat CUE_DESKTOP_EMULATION_SCRIPT)
                    // supaya tidak dibuang ke landing unduh Android.
                    // Locale (/id, /en) dan /login-success dinormalkan ke
                    // root desktop; belum login -> pintu login (UA Android
                    // asli, captcha aman); sudah login tetap di root.
                    const mTok = (document.cookie || '').match(/(?:^|;\s*)(?:cue_session_id|session_id)=([^;]+)/);
                    const tok = mTok ? decodeURIComponent(mTok[1]).trim() : '';
                    if (!tok) {
                      location.replace('/login');
                      return makeLoading();
                    }
                    if (path !== '' && path !== '/') {
                      location.replace('https://cue.im/');
                      return makeLoading();
                    }
                    return JSON.stringify({ auth: true, loggedOut: false, typed, email: window.__maamApiEmail || typed || '', avatar: '', quotaText: '', quotaPct: null, quotaDetail: '' });
                  }
                  if (hasCueTok && /^\/(login|signin|signup|auth_landing|auth|sso|verify-phone)(?:\/|$)/.test(path)) {
                    return makeLoading();
                  }
                }
                if (/^\/(login|signin|signup|auth_landing|auth|sso|verify-phone)(?:\/|$)/.test(path)) {
                  return makeLoggedOut();
                }
                const bodyText = (document.body && document.body.innerText) || '';
                const isDomLoginSuspected =
                  (!hasChatComposer && !/^\/(settings|profile|account)\b/.test(path) && hasVisibleLoginInput()) ||
                  (!hasChatComposer && /登录或创建账户|Log in or sign up|Sign in to|登录以继续|通过 Google 继续|Continue with Google|通过 Apple 继续|Continue with Apple/i.test(bodyText));
                if (isDomLoginSuspected) {
                  if (host.endsWith('muse.ai')) {
                    const mState = window.__maamMuseAuth || (window.__maamMuseAuth = { status: 'unknown', checkedAt: 0, inflight: false });
                    const nowMuseTs = Date.now();
                    if (!mState.inflight && (!mState.checkedAt || nowMuseTs - mState.checkedAt > 8000)) {
                      mState.inflight = true;
                      const fetchFn = window.__maamOrigFetch || window.fetch;
                      fetchFn.call(window, '/api/auth/check', {
                        method: 'POST',
                        credentials: 'include',
                        cache: 'no-store'
                      }).then(r => {
                        mState.checkedAt = Date.now();
                        if (r && (r.status === 401 || r.status === 403)) {
                          mState.status = 'invalid';
                        } else if (r && r.ok) {
                          mState.status = 'ok';
                        }
                      }).catch(() => {
                        mState.checkedAt = Date.now();
                      }).finally(() => {
                        mState.inflight = false;
                      });
                    }
                    if (mState.status === 'invalid') {
                      return makeLoggedOut();
                    }
                    if (mState.status !== 'ok') {
                      return makeLoading();
                    }
                  } else {
                    return makeLoggedOut();
                  }
                }
                if (document.readyState !== 'complete') {
                  return makeLoading();
                }
                if (host === 'doubao.com' || host.endsWith('.doubao.com')) {
                  const dbState = window.__maamDoubaoAuth || (window.__maamDoubaoAuth = { status: 'unknown', checkedAt: 0, inflight: false, name: '', avatar: '' });
                  const nowTs = Date.now();
                  if (!dbState.inflight && (!dbState.checkedAt || nowTs - dbState.checkedAt > 8000)) {
                    dbState.inflight = true;
                    const fetchFn = window.__maamOrigFetch || window.fetch;
                    fetchFn.call(window, 'https://www.doubao.com/passport/account/info/v2/?aid=1068172', {
                      credentials: 'include',
                      cache: 'no-store'
                    }).then(r => (r && r.ok ? r.json() : null)).then(j => {
                      dbState.checkedAt = Date.now();
                      const uid = j && j.data && j.data.user_id_str ? String(j.data.user_id_str).trim() : '';
                      if (j && j.message === 'success' && uid) {
                        dbState.status = 'ok';
                        dbState.name = String(j.data.screen_name || j.data.name || j.data.mobile || '').trim();
                        dbState.avatar = String(j.data.avatar_url || '').trim();
                      } else {
                        dbState.status = 'invalid';
                      }
                    }).catch(() => {
                      dbState.checkedAt = Date.now();
                    }).finally(() => {
                      dbState.inflight = false;
                    });
                  }
                  if (dbState.status === 'invalid') {
                    return makeLoggedOut();
                  }
                  if (dbState.status !== 'ok') {
                    return makeLoading();
                  }
                  return JSON.stringify({ auth: true, loggedOut: false, typed: dbState.name || typed, email: '', avatar: dbState.avatar || '', quotaText: '', quotaPct: null, quotaDetail: '' });
                }
                const bad = /^(support|privacy|help|legal|press|noreply|no-reply|info|security|contact|abuse|feedback|sales|terms)@/i;
                const re = /[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}/g;
                const candidates = [];
                if (window.__maamApiEmail) candidates.push(window.__maamApiEmail);
                document.querySelectorAll('[data-email],[aria-label*="@"],[title*="@"],a[href^="mailto:"]').forEach((el) => {
                  const raw = (el.getAttribute('data-email') || el.getAttribute('aria-label') || el.getAttribute('title') || el.getAttribute('href') || '').replace(/^mailto:/i, '');
                  const m = raw.match(re);
                  if (m) candidates.push(...m);
                });
                try {
                  for (let i = 0; i < localStorage.length; i++) {
                    const k = localStorage.key(i);
                    const val = k ? localStorage.getItem(k) : '';
                    if (val && val.includes('@') && val.length < 4000) {
                      const m = val.match(re);
                      if (m) candidates.push(...m);
                    }
                  }
                } catch (_) {}
                const textMatches = bodyText.match(re);
                if (textMatches) candidates.push(...textMatches);
                const extractAvatar = () => {
                  const list = document.querySelectorAll('[data-hatch-media-owner="avatar-layer"], [data-hatch-avatar-host] img, [data-hatch-avatar-host] video, [class*="hatch-avatar"] img, [class*="avatar" i] img');
                  for (const el of list) {
                    if (el.closest && el.closest('.landing-rebus-avatar-slot')) continue;
                    const r = el.getBoundingClientRect();
                    if (r.width < 16 || r.height < 16 || r.width > 520) continue;
                    try {
                      const sw = el.tagName === 'VIDEO' ? el.videoWidth : el.naturalWidth;
                      const sh = el.tagName === 'VIDEO' ? el.videoHeight : el.naturalHeight;
                      if (!sw || !sh) continue;
                      const c = document.createElement('canvas');
                      c.width = 72; c.height = 72;
                      const ctx = c.getContext('2d');
                      if (!ctx) continue;
                      const side = Math.min(sw, sh);
                      ctx.drawImage(el, (sw - side) / 2, (sh - side) / 2, side, side, 0, 0, 72, 72);
                      const px = ctx.getImageData(0, 0, 72, 72).data;
                      let vis = 0;
                      for (let i = 3; i < px.length; i += 64) { if (px[i] > 12 && ++vis >= 4) break; }
                      if (vis < 4) continue;
                      const d = c.toDataURL('image/webp', 0.85);
                      if (d && d.startsWith('data:image/')) return d;
                    } catch (_) {}
                  }
                  return '';
                };
                if ((host === 'cue.im' || host.endsWith('.cue.im') || host === 'manus.im' || host.endsWith('.manus.im')) && !window.__maamApiEmail && !window.__maamCueIdInflight) {
                  window.__maamCueIdInflight = true;
                  const fetchFn = window.__maamOrigFetch || window.fetch;
                  const mTok = (document.cookie || '').match(/(?:^|;\s*)(?:cue_session_id|session_id)=([^;]+)/);
                  const tok = mTok ? decodeURIComponent(mTok[1]).trim() : '';
                  Promise.resolve(tok ? fetchFn.call(window, 'https://api.manus.im/user.v1.UserService/UserInfo', {
                    method: 'POST',
                    credentials: 'include',
                    cache: 'no-store',
                    headers: {
                      'Content-Type': 'application/json',
                      'Connect-Protocol-Version': '1',
                      'x-product-name': 'manus-agents',
                      'x-client-type': 'web',
                      authorization: 'Bearer ' + tok
                    },
                    body: '{}'
                  }) : null).then(r => (r && r.ok ? r.json() : null)).then(j => {
                    if (j && typeof j.email === 'string' && j.email.includes('@')) {
                      window.__maamApiEmail = j.email.trim().toLowerCase();
                    }
                  }).catch(() => {}).finally(() => {
                    window.__maamCueIdInflight = false;
                  });
                }
                if ((host === 'muse.ai' || host.endsWith('.muse.ai')) && !window.__maamQuotaInflight && (!window.__maamQuotaFetchedAt || Date.now() - window.__maamQuotaFetchedAt > 90000)) {
                  const tpGlobal = globalThis.TURBOPACK;
                  if (tpGlobal && !Array.isArray(tpGlobal) && typeof tpGlobal.push === 'function') {
                    window.__maamQuotaInflight = true;
                    (async () => {
                      try {
                        if (!window.__maamTp) {
                          tpGlobal.push(['__maam_init__', 999999991, (ctx) => { window.__maamTp = ctx; }]);
                          tpGlobal.push(['__maam_run__', { otherChunks: [], runtimeModuleIds: [999999991] }]);
                        }
                        const tp = window.__maamTp;
                        if (!tp) return;
                        if (!window.__maamSubActionId && !window.__maamScriptsScanned) {
                          window.__maamScriptsScanned = true;
                          const fetchFn = window.__maamOrigFetch || window.fetch;
                          for (const sc of document.querySelectorAll('script[src*="/_next/static/"]')) {
                            if (!sc.src) continue;
                            try {
                              const txt = await fetchFn.call(window, sc.src, { cache: 'force-cache' }).then((r) => r.text());
                              const mPre = txt.match(/\.A\((\d+)\)\.then\(\(\{preloadHatchSettingsData\b/);
                              if (mPre) window.__maamPreloadModId = parseInt(mPre[1], 10);
                              const mAct = txt.match(/createServerReference\)\("([0-9a-f]{32,64})"[^)]*"fetchSubscriptionAction"\)/);
                              if (mAct) window.__maamSubActionId = mAct[1];
                            } catch (_) {}
                          }
                        }
                        if (window.__maamPreloadModId && !window.__maamSubActionId && typeof tp.A === 'function') {
                          const origPush = tpGlobal.push.bind(tpGlobal);
                          tpGlobal.push = (...items) => {
                            for (const ch of items) {
                              if (!Array.isArray(ch)) continue;
                              for (let i = 0; i < ch.length; i++) {
                                if (typeof ch[i] === 'function') {
                                  const src = String(ch[i]);
                                  const m = src.match(/createServerReference\)\("([0-9a-f]{32,64})"[^)]*"fetchSubscriptionAction"\)/);
                                  if (m) window.__maamSubActionId = m[1];
                                }
                              }
                            }
                            return origPush(...items);
                          };
                          await tp.A(window.__maamPreloadModId).catch(() => {});
                        }
                        let callServerFn = null;
                        if (tp.c && typeof tp.c.values === 'function') {
                          for (const m of tp.c.values()) {
                            if (m && m.exports && typeof m.exports.callServer === 'function') {
                              callServerFn = m.exports.callServer;
                              break;
                            }
                          }
                        }
                        const aid = window.__maamSubActionId || '40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63';
                        if (callServerFn && aid && typeof window.__maamMapSub === 'function') {
                          const res = await callServerFn(aid, [{ includeAgreement: true }]);
                          const mapped = window.__maamMapSub(res);
                          if (mapped) {
                            window.__maamQuotaFetchedAt = Date.now();
                            if (typeof window.__maamSaveDetail === 'function') {
                              window.__maamSaveDetail(mapped);
                            } else {
                              window.__maamQuotaDetail = mapped;
                              try { localStorage.setItem('__maam_cached_quota_detail_v2__', JSON.stringify(mapped)); } catch (_) {}
                            }
                          }
                        }
                      } catch (_) {
                      } finally {
                        window.__maamQuotaInflight = false;
                      }
                    })();
                  }
                }
                if ((host === 'app.hark.com' || host.endsWith('.hark.com')) && typeof window.__maamRefreshHarkQuota === 'function') {
                  window.__maamRefreshHarkQuota(false);
                }
                let qText = isCustom ? '' : 'Menyinkronkan kuota…';
                let qPct = -1;
                let qDetailStr = '';
                let dObj = isCustom ? null : (window.__maamQuotaDetail || null);
                if (!isCustom && !dObj) {
                  try {
                    const cached = localStorage.getItem('__maam_cached_quota_detail_v2__');
                    if (cached) dObj = JSON.parse(cached);
                  } catch (_) {}
                }
                if ((!dObj || !dObj.planLabel) && host.endsWith('hark.com')) {
                  const mDaily = bodyText.match(/(?:已使用每日上限的\s*(\d+(?:\.\d+)?)\s*%|(\d+(?:\.\d+)?)\s*%\s*of\s*daily\s*limit\s*used)/i);
                  const mMonthly = bodyText.match(/(?:已使用每月上限的\s*(\d+(?:\.\d+)?)\s*%|(\d+(?:\.\d+)?)\s*%\s*of\s*monthly\s*limit\s*used)/i);
                  if (mDaily || mMonthly) {
                    const dPct = mDaily ? Math.max(0, Math.min(100, Math.round(parseFloat(mDaily[1] || mDaily[2])))) : null;
                    const mPct = mMonthly ? Math.max(0, Math.min(100, Math.round(parseFloat(mMonthly[1] || mMonthly[2])))) : null;
                    const mDailyReset = bodyText.match(/(?:每日重置|Daily reset)[\s:：·]*([^\n\r]{2,28})/i);
                    const mMonthlyReset = bodyText.match(/(?:每月重置|Monthly reset)[\s:：·]*([^\n\r]{2,28})/i);
                    const fmtDomReset = (m) => {
                      if (!m || !m[1]) return null;
                      const s = m[1].trim();
                      return s ? (s.endsWith('重置') ? s : (s + ' reset')) : null;
                    };
                    dObj = dPct !== null
                      ? {
                          planLabel: 'Batas harian',
                          planValue: 'Terpakai ' + dPct + '%',
                          planSubtext: fmtDomReset(mDailyReset),
                          planUsedPercent: dPct,
                          extraLabel: mPct !== null ? 'Batas bulanan' : null,
                          extraValue: mPct !== null ? ('Terpakai ' + mPct + '%') : null,
                          extraSubtext: mPct !== null ? fmtDomReset(mMonthlyReset) : null,
                          extraUsedPercent: mPct
                        }
                      : {
                          planLabel: 'Batas bulanan',
                          planValue: 'Terpakai ' + mPct + '%',
                          planSubtext: fmtDomReset(mMonthlyReset),
                          planUsedPercent: mPct,
                          extraLabel: null,
                          extraValue: null,
                          extraSubtext: null,
                          extraUsedPercent: null
                        };
                    if (typeof window.__maamSaveDetail === 'function') window.__maamSaveDetail(dObj);
                  }
                }
                if ((!dObj || !dObj.planLabel) && host.endsWith('hark.com')) {
                  const creditEls = document.querySelectorAll('[class*="credit" i], [class*="usage" i], [data-testid*="credit"], [data-testid*="usage"]');
                  for (const el of creditEls) {
                    const txt = (el.innerText || '').trim();
                    const m = txt.match(/(\d+(?:\.\d+)?)\s*\/\s*(\d+(?:\.\d+)?)/);
                    if (m) {
                      const cur = parseFloat(m[1]);
                      const max = parseFloat(m[2]);
                      if (max > 0) {
                        const pct = Math.max(0, Math.min(100, Math.round((cur / max) * 100)));
                        dObj = {
                          planLabel: 'Penggunaan Hark',
                          planValue: 'Terpakai ' + pct + '%',
                          planSubtext: 'Saat ini ' + cur + ' / ' + max,
                          planUsedPercent: pct,
                          extraLabel: null,
                          extraValue: null,
                          extraSubtext: null,
                          extraUsedPercent: null
                        };
                        if (typeof window.__maamSaveDetail === 'function') window.__maamSaveDetail(dObj);
                        break;
                      }
                    }
                  }
                }
                if (!isCustom && dObj && dObj.planLabel) {
                  window.__maamQuotaDetail = dObj;
                  qText = dObj.planValue || dObj.planLabel;
                  if (typeof dObj.planUsedPercent === 'number') qPct = Math.max(0, 100 - dObj.planUsedPercent);
                  qDetailStr = JSON.stringify(dObj);
                } else if (!isCustom) {
                  let qObj = window.__maamQuota || null;
                  if (!qObj) {
                    try {
                      const cachedQ = localStorage.getItem('__maam_cached_quota__');
                      if (cachedQ) qObj = JSON.parse(cachedQ);
                    } catch (_) {}
                  }
                  if (qObj && qObj.text) {
                    window.__maamQuota = qObj;
                    qText = qObj.text;
                    if (typeof qObj.pct === 'number') qPct = qObj.pct;
                  }
                }
                const av = extractAvatar();
                for (const c of candidates) {
                  const clean = c.toLowerCase();
                  if (!bad.test(clean) && !clean.endsWith('@example.com') && !clean.endsWith('@sentry.io')) {
                    return JSON.stringify({ auth: true, loggedOut: false, typed, email: clean, avatar: av, quotaText: qText, quotaPct: qPct, quotaDetail: qDetailStr });
                  }
                }
                return JSON.stringify({ auth: true, loggedOut: false, typed, email: '', avatar: av, quotaText: qText, quotaPct: qPct, quotaDetail: qDetailStr });
              } catch (_) {
                return JSON.stringify({ auth: false, loggedOut: false, typed: '', email: '' });
              }
            })()
        """
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        AccountSessionCoordinator.attachActivity(this)
        buildNativeHierarchy()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = true
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (customView != null) {
                        hideFullscreenCustomView()
                        return
                    }
                    if (popupWebView != null) {
                        destroyPopupWebView()
                        return
                    }
                    val wv = mainWebView
                    if (wv != null && wv.canGoBack()) {
                        wv.goBack()
                        return
                    }
                    returnToAccountList()
                }
            },
        )

        val resolvedSpec = if (savedInstanceState != null) {
            AccountSessionCoordinator.recoverSpecOnActivityRecreate()
        } else {
            AccountSessionCoordinator.currentActiveSpec()
        }

        if (resolvedSpec == null) {
            closingFromManager = true
            finish()
            return
        }

        bindSessionSpec(resolvedSpec)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(Bundle())
    }

    override fun onResume() {
        super.onResume()
        val proxyRaw = currentSpec?.proxyUrl?.trim().orEmpty()
        startVpnPoll()
        if (proxyRaw.isNotEmpty() && !proxyOverrideApplied) {
            // Fail-closed: WebView tetap pause sampai proxy terpasang,
            // jangan jalan direct selama proxy belum siap.
            mainWebView?.onPause()
            popupWebView?.onPause()
            applyAndroidProxyIfNeeded(
                proxyRaw,
                onError = { msg ->
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    closingFromManager = true
                    finish()
                },
            ) {
                if (isDestroyed || isFinishing) return@applyAndroidProxyIfNeeded
                mainWebView?.onResume()
                popupWebView?.onResume()
                if (mainInputEnabled) currentSpec?.let(::startIdentityProbeLoop)
            }
            return
        }
        mainWebView?.onResume()
        popupWebView?.onResume()
        if (mainInputEnabled) currentSpec?.let(::startIdentityProbeLoop)
    }

    override fun onPause() {
        stopVpnPoll()
        stopIdentityProbeLoop()
        mainWebView?.onPause()
        popupWebView?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        stopVpnPoll()
        val spec = currentSpec
        cancelDownloadBannerTimer()
        cancelPendingWebPermissionRequest()
        releaseSessionViews()
        clearAndroidProxyOverride()
        // Jangan shutdownNow: unduhan internal harus selesai masuk folder
        // Download walau layar akun ditutup/pindah akun.
        downloadExecutor.shutdown()
        AccountSessionCoordinator.detachActivity(this)
        if (!closingFromManager && isFinishing && spec != null) {
            AccountSessionCoordinator.emitActivityClosed(spec.switchSeq, spec.viewInstanceId)
        }
        super.onDestroy()
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()
    }


    private fun updateVpnButton() {
        if (!::vpnBtn.isInitialized) return
        val on = ProtonVpn.realActive(this)
        val bg = Color.parseColor(if (on) "#22C55E" else "#1F2937")
        vpnBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(bg)
            setStroke(dp(1), Color.parseColor(if (on) "#4ADE80" else "#374151"))
        }
        vpnGlobe.strokeColor = Color.parseColor(if (on) "#052E16" else "#9CA3AF")
        vpnGlobe.invalidate()
        vpnLabel.setTextColor(if (on) Color.parseColor("#052E16") else Color.WHITE)
        vpnLabel.background = GradientDrawable().apply {
            setColor(bg)
            cornerRadius = dp(4).toFloat()
        }
        vpnBtn.contentDescription = if (on) "VPN nyala, ketuk untuk matikan" else "VPN mati, ketuk untuk nyalakan"
    }

    private fun startVpnPoll() {
        stopVpnPoll()
        val task = object : Runnable {
            override fun run() {
                updateVpnButton()
                uiHandler.postDelayed(this, 2000L)
            }
        }
        vpnPollRunnable = task
        uiHandler.post(task)
    }

    private fun stopVpnPoll() {
        vpnPollRunnable?.let { uiHandler.removeCallbacks(it) }
        vpnPollRunnable = null
    }

    private fun toggleVpnFromTopBar() {
        vpnBtn.isEnabled = false
        vpnLabel.text = "…"
        Thread {
            val msg = try {
                if (ProtonVpn.realActive(this)) ProtonVpn.stop(this)
                else {
                    val cfg = ProtonVpn.savedConfig(this)
                    if (cfg.isBlank()) "Isi config VPN dulu di menu Saya."
                    else ProtonVpn.start(this, cfg)
                }
            } catch (t: Throwable) { t.message ?: "VPN gagal" }
            runOnUiThread {
                vpnBtn.isEnabled = true
                vpnLabel.text = "VPN"
                updateVpnButton()
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    private fun renderAccountCards(spec: AndroidAccountSessionSpec) {
        if (!::accountCardsRow.isInitialized) return
        accountCardsRow.removeAllViews()
        for (acc in spec.accounts) {
            val active = acc.uuid == spec.uuid && acc.providerId == spec.providerId
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(4), dp(4), dp(4))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (active) "#14532D" else "#1F2937"))
                    cornerRadius = dp(12).toFloat()
                    if (active) setStroke(dp(1), Color.parseColor("#4ADE80"))
                }
                layoutParams = LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(8) }
                isClickable = true
                contentDescription = "Pindah ke " + acc.alias
                setOnClickListener {
                    if (!active) AccountSessionCoordinator.emitSwitchAccountRequested(acc.providerId, acc.uuid)
                }
            }
            card.addView(avatarView(acc.avatarUrl, acc.alias, 24))
            card.addView(TextView(this).apply {
                text = acc.alias; setTextColor(Color.WHITE); textSize = 11f; maxLines = 1
                ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER
            })
            card.addView(TextView(this).apply {
                text = if (active) "AKTIF" else acc.providerName
                setTextColor(Color.parseColor(if (active) "#4ADE80" else "#9CA3AF")); textSize = 9f; maxLines = 1
                ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER
            })
            accountCardsRow.addView(card)
            if (active) {
                val target = card
                accountCardsRow.post {
                    (accountCardsRow.parent as? android.widget.HorizontalScrollView)
                        ?.smoothScrollTo(maxOf(0, target.left - dp(16)), 0)
                }
            }
        }
        updateBalloon(spec)
    }

    private val avatarCache = HashMap<String, Bitmap?>()
    private fun avatarBitmap(url: String?): Bitmap? {
        if (url.isNullOrBlank() || !url.startsWith("data:image/")) return null
        val key = url.hashCode().toString() + ":" + url.length
        if (avatarCache.containsKey(key)) return avatarCache[key]
        val bmp = try {
            val b64 = url.substringAfter(",", "")
            if (b64.length > 2_000_000) null else {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                var sample = 1
                while (bounds.outWidth / sample > 128 || bounds.outHeight / sample > 128) sample *= 2
                BitmapFactory.decodeByteArray(
                    bytes, 0, bytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                )
            }
        } catch (t: Throwable) { null }
        if (avatarCache.size > 32) avatarCache.clear()
        avatarCache[key] = bmp
        return bmp
    }

    private fun avatarView(url: String?, alias: String, sizeDp: Int): View {
        val bmp = avatarBitmap(url)
        if (bmp != null) {
            return ImageView(this).apply {
                setImageBitmap(bmp); scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#374151")) }
                clipToOutline = true
            }
        }
        return TextView(this).apply {
            text = alias.trim().take(1).uppercase().ifEmpty { "?" }
            setTextColor(Color.WHITE); textSize = 13f; gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.parseColor("#374151")) }
            layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        }
    }

    private fun updateBalloon(spec: AndroidAccountSessionSpec) {
        if (!::balloon.isInitialized) return
        balloon.visibility = View.VISIBLE
        balloonName.text = spec.alias
        balloonAvatar.removeAllViews()
        val active = spec.accounts.firstOrNull { it.uuid == spec.uuid && it.providerId == spec.providerId }
        balloonAvatar.addView(avatarView(active?.avatarUrl, spec.alias, 30),
            FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
        balloon.contentDescription = "Akun " + spec.alias + ", ketuk untuk pindah akun, tahan untuk sembunyikan"
    }

    private fun showAccountSwitcher() {
        val spec = currentSpec ?: return
        if (spec.accounts.isEmpty()) return
        val canRingan = spec.providerId in listOf("muse", "hark", "cue", "xiaodou", "dot")
        val names = (if (canRingan) listOf("⚡ Mode Ringan") else emptyList()) + spec.accounts.map {
            (if (it.uuid == spec.uuid && it.providerId == spec.providerId) "● " else "○ ") + it.alias + " · " + it.providerName
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Pindah akun")
            .setItems(names.toTypedArray()) { _, which ->
                if (canRingan && which == 0) {
                    AccountSessionCoordinator.emitChatModeRequested(spec.providerId, spec.uuid, true)
                } else {
                    val acc = spec.accounts[which - if (canRingan) 1 else 0]
                    if (!(acc.uuid == spec.uuid && acc.providerId == spec.providerId)) {
                        AccountSessionCoordinator.emitSwitchAccountRequested(acc.providerId, acc.uuid)
                    }
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun buildNativeHierarchy() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#F7F7F7"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val topBarWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111827"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#111827"))
            setPadding(dp(10), dp(6), dp(12), dp(6))
            minimumHeight = dp(52)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        backBtn = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#1F2937"))
                setStroke(dp(1), Color.parseColor("#374151"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            addView(ChevronView(this@AccountWebActivity), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            setOnClickListener {
                if (popupWebView != null) {
                    destroyPopupWebView()
                } else {
                    returnToAccountList()
                }
            }
        }

        vpnGlobe = GlobeView(this)
        vpnLabel = TextView(this).apply {
            text = "VPN"
            textSize = 9f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(3), 0, dp(3), 0)
            includeFontPadding = false
        }
        vpnBtn = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(6) }
            addView(vpnGlobe, FrameLayout.LayoutParams(dp(38), dp(38), Gravity.CENTER))
            addView(vpnLabel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            setOnClickListener { toggleVpnFromTopBar() }
        }
        refreshBtn = Button(this).apply {
            textSize = 16f
            isAllCaps = false
            minWidth = 0; minimumWidth = 0
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#1F2937"))
                setStroke(dp(1), Color.parseColor("#374151"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(6) }
            setPadding(0, 0, 0, 0)
            setOnClickListener {
                val target = popupWebView ?: mainWebView
                if (target != null) {
                    if (target.url.isNullOrBlank()) {
                        currentSpec?.let { target.loadUrl(it.entryUrl) }
                    } else {
                        target.reload()
                    }
                }
            }
        }

        accountCardsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(8), 0)
        }
        val cardsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(accountCardsRow)
        }
        topBar.addView(backBtn)
        topBar.addView(cardsScroll)
        topBar.addView(vpnBtn)
        topBar.addView(refreshBtn)
        topBarWrap.addView(topBar)

        val contentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        loadingView = ProgressBar(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                dp(36),
                dp(36),
                Gravity.CENTER,
            )
        }

        mainWebContainer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        contentFrame.addView(loadingView)
        contentFrame.addView(mainWebContainer)
        column.addView(topBarWrap)
        column.addView(contentFrame)

        popupOverlayRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val popupHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#F2F5FA"))
            setPadding(dp(12), dp(6), dp(10), dp(6))
            minimumHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        popupDomainLabel = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#111827"))
            textSize = 13f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        closePopupBtn = Button(this).apply {
            textSize = 12f
            isAllCaps = false
            setOnClickListener {
                destroyPopupWebView()
            }
        }

        popupHeader.addView(popupDomainLabel)
        popupHeader.addView(closePopupBtn)

        popupWebContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        popupOverlayRoot.addView(popupHeader)
        popupOverlayRoot.addView(popupWebContainer)

        downloadBannerRoot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(8), dp(8))
            elevation = dp(6).toFloat()
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#CBD5E1"))
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ).apply {
                setMargins(dp(10), 0, dp(10), dp(10))
            }
        }

        downloadBannerText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#111827"))
            textSize = 12.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        downloadOpenBtn = Button(this).apply {
            textSize = 12f
            isAllCaps = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { openLastDownloadedFile() }
        }

        downloadDirBtn = Button(this).apply {
            textSize = 12f
            isAllCaps = false
            visibility = View.GONE
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { openDownloadsFolder() }
        }

        val closeBannerBtn = Button(this).apply {
            text = "✕"
            textSize = 12f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(6), dp(4), dp(6), dp(4))
            setOnClickListener { hideDownloadBanner() }
        }

        downloadBannerRoot.addView(downloadBannerText)
        downloadBannerRoot.addView(downloadOpenBtn)
        downloadBannerRoot.addView(downloadDirBtn)
        downloadBannerRoot.addView(closeBannerBtn)

        fullscreenContainer = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }


        balloonAvatar = FrameLayout(this)
        balloonName = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 12f; maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(120)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(7) }
        }
        balloon = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(5), dp(12), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6111827")); cornerRadius = dp(99).toFloat()
                setStroke(dp(1), Color.parseColor("#4ADE80"))
            }
            elevation = dp(6).toFloat()
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = dp(14); bottomMargin = dp(96)
            }
            addView(balloonAvatar, LinearLayout.LayoutParams(dp(30), dp(30)))
            addView(balloonName)
            var downX = 0f; var downY = 0f; var startX = 0f; var startY = 0f; var moved = false
            var downAt = 0L
            setOnTouchListener { v, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; startX = v.x; startY = v.y; moved = false; downAt = System.currentTimeMillis(); true }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downX; val dy = ev.rawY - downY
                        if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(10)) moved = true
                        if (moved) {
                            val parentW = (v.parent as? View)?.width ?: v.width
                            val parentH = (v.parent as? View)?.height ?: v.height
                            v.x = (startX + dx).coerceIn(0f, maxOf(0f, (parentW - v.width).toFloat()))
                            v.y = (startY + dy).coerceIn(0f, maxOf(0f, (parentH - v.height).toFloat()))
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            if (System.currentTimeMillis() - downAt >= 600) {
                                visibility = View.GONE
                                Toast.makeText(this@AccountWebActivity, "Balloon disembunyikan. Buka ulang akun untuk memunculkan lagi.", Toast.LENGTH_LONG).show()
                            } else showAccountSwitcher()
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> true
                    else -> false
                }
            }
        }
        root.addView(column)
        root.addView(balloon)
        root.addView(popupOverlayRoot)
        root.addView(downloadBannerRoot)
        root.addView(fullscreenContainer)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomInset = maxOf(sysBars.bottom, ime.bottom)
            topBar.minimumHeight = dp(52) + sysBars.top
            topBar.setPadding(
                dp(10) + sysBars.left,
                dp(6) + sysBars.top,
                dp(12) + sysBars.right,
                dp(6),
            )
            popupHeader.minimumHeight = dp(48) + sysBars.top
            popupHeader.setPadding(
                dp(12) + sysBars.left,
                dp(6) + sysBars.top,
                dp(10) + sysBars.right,
                dp(6),
            )
            contentFrame.setPadding(sysBars.left, 0, sysBars.right, bottomInset)
            popupWebContainer.setPadding(sysBars.left, 0, sysBars.right, bottomInset)
            val lp = downloadBannerRoot.layoutParams as FrameLayout.LayoutParams
            lp.setMargins(sysBars.left + dp(10), 0, sysBars.right + dp(10), bottomInset + dp(10))
            downloadBannerRoot.layoutParams = lp
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun bindSessionSpec(spec: AndroidAccountSessionSpec) {
        releaseSessionViews(keepPage = true)

        currentSpec = spec
        activeSessionGeneration.incrementAndGet()
        mainInputEnabled = false
        backBtn.contentDescription = AccountSessionLanguage.text("Pindah akun", "Switch account")
        refreshBtn.text = "↻"
        refreshBtn.contentDescription = AccountSessionLanguage.text("Muat ulang", "Refresh")
        updateVpnButton()
        closePopupBtn.text = AccountSessionLanguage.text("Tutup otorisasi", "Close")
        downloadOpenBtn.text = AccountSessionLanguage.text("Buka", "Open")
        downloadDirBtn.text = AccountSessionLanguage.text("Folder unduhan", "Downloads")
        renderAccountCards(spec)
        loadingView.visibility = View.VISIBLE

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            AccountSessionCoordinator.emitSessionFailed(
                spec.switchSeq,
                spec.viewInstanceId,
                "WebView sistem perangkat tidak mendukung MULTI_PROFILE",
            )
            closingFromManager = true
            finish()
            return
        }

        val cached = RecentAccountPages.take(this, spec)
        var wv: WebView? = cached
        try {
            val created = wv ?: WebView(MutableContextWrapper(applicationContext))
            wv = created
            if (cached == null) WebViewCompat.setProfile(created, spec.uuid)
            val actualProfile = WebViewCompat.getProfile(created).name
            if (actualProfile != spec.uuid) {
                created.destroy()
                AccountSessionCoordinator.emitSessionFailed(
                    spec.switchSeq,
                    spec.viewInstanceId,
                    "Profile Android WebView tidak cocok, pemuatan diblokir",
                )
                closingFromManager = true
                finish()
                return
            }

            (created.context as MutableContextWrapper).baseContext = this
            created.visibility = View.INVISIBLE
            created.isFocusable = false
            created.isFocusableInTouchMode = false
            created.setOnTouchListener { _, _ -> !mainInputEnabled }

            val userAgentChanged = configureAccountWebView(
                wv = created,
                spec = spec,
                supportMultipleWindows = true,
                applyInitialSettings = cached == null,
                isPopup = false,
            )

            var mainLoadFailed = false
            created.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    if (view !== mainWebView || currentSpec !== spec) return
                    mainLoadFailed = false
                    committedAuthority = null
                    spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                        view.evaluateJavascript(tzScript, null)
                    }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (view === mainWebView && currentSpec === spec && request.isForMainFrame) {
                        mainLoadFailed = true
                        committedAuthority = null
                    }
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                    if (view === mainWebView && currentSpec === spec && request.isForMainFrame) {
                        mainLoadFailed = true
                        committedAuthority = null
                    }
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    val scheme = request.url?.scheme?.lowercase() ?: ""
                    if (scheme !in setOf("http", "https", "about", "blob", "data")) {
                        return true
                    }
                    if (!request.isForMainFrame) {
                        return false
                    }
                    if (!ownsMainView(view, spec)) return true
                    val isRedirect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) request.isRedirect else false
                    return decideMainFrameOverride(view, spec, request.url, isRedirect, isPopup = false)
                }

                override fun onPageCommitVisible(view: WebView, url: String) {
                    if (!ownsMainView(view, spec)) return
                    val boundName = try {
                        WebViewCompat.getProfile(view).name
                    } catch (ignored: Throwable) {
                        ""
                    }
                    val uri = Uri.parse(url)
                    if (boundName != spec.uuid ||
                        !AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)
                    ) {
                        AccountSessionCoordinator.emitSessionFailed(
                            spec.switchSeq,
                            spec.viewInstanceId,
                            "Verifikasi asal halaman utama atau kepemilikan profil gagal, kembali ke halaman pengelolaan",
                        )
                        closeAndFinishFromManager()
                        return
                    }

                    committedAuthority = if (mainLoadFailed) null else uri.encodedAuthority
                    AccountSessionCoordinator.emitPageCommitVisible(spec, url)
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (!ownsMainView(view, spec)) return
                    // Nyangkut di landing locale / halaman 404 /chat lama:
                    // langsung ke root Cue mode desktop. Root sendiri
                    // dibiarkan tampil (itu pintu desktopnya).
                    if (spec.providerId == "cue" && (isCueLandingRedirectPage(url) || isCueDeadChatPage(url))) {
                        view.settings.userAgentString = DESKTOP_USER_AGENT
                        view.loadUrl("https://cue.im/")
                        return
                    }
                    if (spec.providerId == "cue" && ensureCueUserAgent(view)) return
                    val runnable = identityProbeRunnable
                    if (runnable != null && mainInputEnabled &&
                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        !probeAwaitingConfirm
                    ) {
                        uiHandler.removeCallbacks(runnable)
                        uiHandler.post(runnable)
                    }
                }

                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    if (view === mainWebView && currentSpec === spec) {
                        AccountSessionCoordinator.emitSessionFailed(spec.switchSeq, spec.viewInstanceId, "Halaman akun telah ditutup oleh sistem, silakan buka kembali")
                        closeAndFinishFromManager()
                    }
                    return true
                }
            }

            created.webChromeClient = object : WebChromeClient() {
                override fun onCreateWindow(
                    view: WebView,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message?,
                ): Boolean {
                    if (!isUserGesture || resultMsg == null || popupWebView != null) {
                        return false
                    }
                    if (!ownsMainView(view, spec)) return false
                    return createBoundAuthPopup(spec, resultMsg)
                }

                override fun onPermissionRequest(request: PermissionRequest) {
                    uiHandler.post { handleWebPermissionRequest(request) }
                }

                override fun onPermissionRequestCanceled(request: PermissionRequest) {
                    if (pendingWebPermissionRequest === request) {
                        pendingWebPermissionRequest = null
                        pendingWebPermissionAllowedResources = null
                    }
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    hideFullscreenCustomView()
                    customView = view
                    customViewCallback = callback
                    fullscreenContainer.removeAllViews()
                    fullscreenContainer.addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    fullscreenContainer.visibility = View.VISIBLE
                }

                override fun onHideCustomView() {
                    hideFullscreenCustomView()
                }

                override fun onShowFileChooser(
                    webView: WebView,
                    filePathCallback: ValueCallback<Array<Uri>>,
                    fileChooserParams: FileChooserParams?,
                ): Boolean {
                    if (!ownsMainView(webView, spec)) {
                        filePathCallback.onReceiveValue(null)
                        return true
                    }
                    cancelPendingFileChooser()
                    pendingFilePathCallback = filePathCallback
                    val allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                    // Sebagian situs (Cue) memberi accept berupa ekstensi
                    // (".pdf") bukan MIME; createIntent lalu menghasilkan
                    // type tidak valid dan picker kosong/gagal. Saring ke
                    // MIME valid saja, sisanya buka semua tipe.
                    val acceptMimes = (fileChooserParams?.acceptTypes ?: emptyArray())
                        .map { it.trim().lowercase() }
                        .filter { it.contains('/') && !it.startsWith(".") }
                        .distinct()
                    val primaryIntent = runCatching {
                        fileChooserParams?.createIntent()?.apply {
                            if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                            val rawType = type.orEmpty()
                            if (rawType.isNotBlank() && !rawType.contains('/')) {
                                type = "*/*"
                                if (acceptMimes.isNotEmpty()) {
                                    putExtra(Intent.EXTRA_MIME_TYPES, acceptMimes.toTypedArray())
                                }
                            }
                        }
                    }.getOrNull()
                    if (primaryIntent != null && runCatching { fileChooserLauncher.launch(primaryIntent) }.isSuccess) {
                        return true
                    }
                    val fallbackIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    if (runCatching { fileChooserLauncher.launch(fallbackIntent) }.isSuccess) {
                        return true
                    }
                    cancelPendingFileChooser()
                    return false
                }
            }

            mainWebView = created
            mainWebContainer.addView(
                created,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            // UA berubah (mis. Cue lama UA desktop Mac -> Android asli):
            // halaman parkir lama jangan dipulihkan, muat ulang dari pintu
            // masuk supaya captcha dinilai dengan UA yang benar.
            // Halaman parkir landing locale Cue jangan dipulihkan: muat
            // ulang dari pintu masuk (root desktop / login).
            val restoredUrl = if (userAgentChanged ||
                (spec.providerId == "cue" && (isCueLandingRedirectPage(cached?.url) || isCueDeadChatPage(cached?.url)))
            ) null else cached?.url
            applyAndroidProxyIfNeeded(spec.proxyUrl, onError = { msg ->
                AccountSessionCoordinator.emitSessionFailed(spec.switchSeq, spec.viewInstanceId, msg)
                closingFromManager = true
                finish()
            }) {
                if (isDestroyed || isFinishing || currentSpec !== spec) return@applyAndroidProxyIfNeeded
                if (restoredUrl == null) {
                    created.loadUrl(spec.entryUrl)
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        created.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                    }
                    created.onResume()
                    committedAuthority = Uri.parse(restoredUrl).encodedAuthority
                    AccountSessionCoordinator.emitPageCommitVisible(spec, restoredUrl)
                }
            }
        } catch (t: Throwable) {
            mainWebView = null
            mainWebContainer.removeAllViews()
            runCatching { wv?.destroy() }
            AccountSessionCoordinator.emitSessionFailed(
                spec.switchSeq,
                spec.viewInstanceId,
                "Gagal membuka sesi Android WebView: ${t.message ?: t.javaClass.simpleName}",
            )
            closingFromManager = true
            finish()
            return
        }
    }

    private fun isSupportedAndroidProxyRule(rule: String): Boolean {
        if (rule.isEmpty() || rule.any { it.isWhitespace() } || rule.contains('@')) {
            return false
        }
        val lower = rule.lowercase()
        return lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("socks://") ||
            lower.startsWith("socks4://") ||
            lower.startsWith("socks5://")
    }

    private fun applyAndroidProxyIfNeeded(
        proxyUrl: String?,
        onError: (String) -> Unit = { msg -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show() },
        onReady: () -> Unit,
    ) {
        val cleaned = proxyUrl?.trim()?.trimEnd('/').orEmpty()
        if (cleaned.isNotEmpty() && !isSupportedAndroidProxyRule(cleaned)) {
            onError("Proxy akun tidak didukung Android (mis. pakai username/password). Pemuatan diblokir agar IP asli tidak bocor.")
            return
        }
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            if (cleaned.isNotEmpty()) {
                onError("WebView perangkat tidak mendukung proxy. Pemuatan diblokir agar IP asli tidak bocor.")
            } else onReady()
            return
        }
        val executor = java.util.concurrent.Executor { r -> uiHandler.post(r) }
        try {
            if (isSupportedAndroidProxyRule(cleaned)) {
                val cfg = ProxyConfig.Builder()
                    .addProxyRule(cleaned)
                    .addBypassRule("localhost")
                    .addBypassRule("127.0.0.1")
                    .addBypassRule("[::1]")
                    .addBypassRule("tauri.localhost")
                    .addBypassRule("*.localhost")
                    .build()
                proxyOverrideApplied = true
                ProxyController.getInstance().setProxyOverride(cfg, executor) { onReady() }
            } else if (proxyOverrideApplied) {
                proxyOverrideApplied = false
                ProxyController.getInstance().clearProxyOverride(executor) { onReady() }
            } else {
                onReady()
            }
        } catch (t: Throwable) {
            proxyOverrideApplied = false
            if (cleaned.isNotEmpty()) {
                onError("Proxy gagal dipasang: ${t.message ?: t.javaClass.simpleName}. Pemuatan diblokir agar IP asli tidak bocor.")
            } else onReady()
        }
    }

    private fun clearAndroidProxyOverride() {
        if (!proxyOverrideApplied || !WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            return
        }
        proxyOverrideApplied = false
        try {
            ProxyController.getInstance().clearProxyOverride({ it.run() }, {})
        } catch (_: Throwable) {
        }
    }

    private fun ownsMainView(view: WebView, spec: AndroidAccountSessionSpec) =
        view === mainWebView && currentSpec === spec &&
            AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun createBoundAuthPopup(
        spec: AndroidAccountSessionSpec,
        resultMsg: Message,
    ): Boolean {
        val popup = WebView(this)
        try {
            WebViewCompat.setProfile(popup, spec.uuid)
            if (WebViewCompat.getProfile(popup).name != spec.uuid) {
                popup.destroy()
                return false
            }
        } catch (ignored: Throwable) {
            popup.destroy()
            return false
        }

        popupInputEnabled = false
        popup.visibility = View.INVISIBLE
        popup.isFocusable = false
        popup.isFocusableInTouchMode = false
        popup.setOnTouchListener { _, _ -> !popupInputEnabled }

        configureAccountWebView(
            wv = popup,
            spec = spec,
            supportMultipleWindows = false,
            applyInitialSettings = true,
            isPopup = true,
        )

        popup.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val scheme = request.url?.scheme?.lowercase() ?: ""
                if (scheme !in setOf("http", "https", "about", "blob", "data")) {
                    return true
                }
                if (!request.isForMainFrame) {
                    return false
                }
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return true
                }
                val isRedirect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) request.isRedirect else false
                return decideMainFrameOverride(view, spec, request.url, isRedirect, isPopup = true)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return
                }
                spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                    view.evaluateJavascript(tzScript, null)
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return
                }
                if (spec.providerId == "cue") ensureCueUserAgent(view)
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return
                }
                if (url == "about:blank") {
                    return
                }
                val boundName = try {
                    WebViewCompat.getProfile(view).name
                } catch (ignored: Throwable) {
                    ""
                }
                val uri = Uri.parse(url)
                if (boundName != spec.uuid ||
                    !AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)
                ) {
                    destroyPopupWebView()
                    return
                }
                val host = uri.host ?: ""
                popupDomainLabel.text = AccountSessionLanguage.text("Domain otorisasi · $host", "Sign-in domain · $host")
                popupOverlayRoot.visibility = View.VISIBLE
                view.visibility = View.VISIBLE
                view.isFocusable = true
                view.isFocusableInTouchMode = true
                popupInputEnabled = true
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view === popupWebView) destroyPopupWebView()
                return true
            }
        }

        popup.webChromeClient = object : WebChromeClient() {
            override fun onCloseWindow(window: WebView?) {
                if (window === popupWebView) destroyPopupWebView()
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                uiHandler.post { handleWebPermissionRequest(request) }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingWebPermissionRequest === request) {
                    pendingWebPermissionRequest = null
                    pendingWebPermissionAllowedResources = null
                }
            }
        }

        popupWebView = popup
        popupDomainLabel.text = ""
        popupOverlayRoot.visibility = View.GONE
        popupWebContainer.removeAllViews()
        popupWebContainer.addView(
            popup,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        val transport = resultMsg.obj as? WebView.WebViewTransport ?: run {
            destroyPopupWebView()
            return false
        }
        transport.webView = popup
        resultMsg.sendToTarget()
        return true
    }

    fun revealCommittedSession(switchSeq: Long, viewInstanceId: Long, title: String) {
        val spec = currentSpec ?: return
        if (spec.switchSeq != switchSeq || spec.viewInstanceId != viewInstanceId) {
            return
        }
        val wv = mainWebView ?: return
        loadingView.visibility = View.GONE
        wv.visibility = View.VISIBLE
        wv.isFocusable = true
        wv.isFocusableInTouchMode = true
        mainInputEnabled = true
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) startIdentityProbeLoop(spec)
    }

    private fun stopIdentityProbeLoop() {
        identityProbeRunnable?.let { uiHandler.removeCallbacks(it) }
        identityProbeRunnable = null
        probeAwaitingConfirm = false
    }

    private data class ProbeData(
        val auth: Boolean,
        val loggedOut: Boolean,
        val typed: String,
        val email: String,
        val avatar: String,
        val quotaText: String,
        val quotaPct: Int?,
        val quotaDetailJson: String,
    )

    private fun buildProbeScript(spec: AndroidAccountSessionSpec): String {
        val isCustom = spec.providerId != "muse" && spec.providerId != "hark"
        if (!isCustom) return IDENTITY_PROBE_SCRIPT
        val customHost = runCatching { Uri.parse(spec.entryUrl).host?.lowercase().orEmpty() }.getOrDefault("")
        return "window.__maamIsCustom = true; window.__maamCustomHost = ${JSONObject.quote(customHost)};\n$IDENTITY_PROBE_SCRIPT"
    }

    private fun isCueAuthPage(url: String?): Boolean {
        val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return false
        val host = uri.host?.lowercase().orEmpty()
        if (host != "cue.im" && !host.endsWith(".cue.im") &&
            host != "manus.im" && !host.endsWith(".manus.im")
        ) return false
        val path = uri.path.orEmpty()
        return Regex("^/(login|signin|signup|auth_landing|auth|sso|verify-phone)(/|$)").containsMatchIn(path)
    }

    // Landing marketing Cue: /, /id, /en (locale), /login-success.
    // Bukan web app; jangan dipulihkan/ditinggal di sana.
    private fun isCueLandingPage(url: String?): Boolean {
        val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return false
        val host = uri.host?.lowercase().orEmpty()
        if (host != "cue.im" && !host.endsWith(".cue.im")) return false
        val path = (uri.path ?: "").lowercase()
        return path == "/login-success" ||
            Regex("^/(?:[a-z]{2}(?:-[a-z]{2})?)?/?$").matches(path)
    }

    // Landing yang harus dinormalkan ke root desktop: locale (/id, /en)
    // dan /login-success. Root / sendiri adalah pintu desktop Cue.
    private fun isCueLandingRedirectPage(url: String?): Boolean {
        if (!isCueLandingPage(url)) return false
        val path = url?.let { runCatching { Uri.parse(it).path }.getOrNull() }.orEmpty()
        return path.isNotEmpty() && path != "/"
    }

    // Rute /chat/<uid> di cue.im tidak ada (404): halaman parkir lama
    // dari build sebelumnya jangan dipulihkan.
    private fun isCueDeadChatPage(url: String?): Boolean {
        val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return false
        val host = uri.host?.lowercase().orEmpty()
        if (host != "cue.im" && !host.endsWith(".cue.im")) return false
        return (uri.path ?: "").startsWith("/chat/")
    }

    private fun cueMobileUserAgent(wv: WebView): String =
        sanitizeAndroidUserAgent(
            runCatching { WebSettings.getDefaultUserAgent(wv.context) }
                .getOrDefault(wv.settings.userAgentString),
        )

    // Jaga UA Cue sesuai jenis halaman: login = Android asli supaya
    // captcha Turnstile lolos normal, aplikasi = desktop supaya web
    // aslinya terbuka (bukan landing unduh). SPA tidak memicu
    // onPageFinished, jadi ini juga dipanggil dari loop probe.
    // Mengembalikan true kalau UA diganti + halaman dimuat ulang.
    private fun ensureCueUserAgent(view: WebView): Boolean {
        val url = view.url ?: return false
        val host = runCatching { Uri.parse(url).host?.lowercase().orEmpty() }.getOrDefault("")
        if (host != "cue.im" && !host.endsWith(".cue.im") &&
            host != "manus.im" && !host.endsWith(".manus.im")
        ) return false
        val desired = if (isCueAuthPage(url)) cueMobileUserAgent(view) else DESKTOP_USER_AGENT
        if (view.settings.userAgentString == desired) return false
        view.settings.userAgentString = desired
        view.loadUrl(url)
        return true
    }

    private fun startIdentityProbeLoop(spec: AndroidAccountSessionSpec) {
        stopIdentityProbeLoop()
        val probeScript = buildProbeScript(spec)
        var consecutiveLoggedOut = 0
        var loggedOutReported = false
        val task = object : Runnable {
            override fun run() {
                if (!AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    stopIdentityProbeLoop()
                    return
                }
                val popup = popupWebView
                popup?.takeUnless { spec.providerId == "cue" && isCueAuthPage(it.url) }
                    ?.evaluateJavascript(probeScript) { raw ->
                    if (identityProbeRunnable !== this || popup !== popupWebView ||
                        !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) return@evaluateJavascript
                    parseProbeOutput(raw)?.let { parsed ->
                        if (parsed.typed.isNotEmpty()) {
                            capturedIdentityHint = parsed.typed
                        }
                    }
                }
                if (spec.providerId == "cue") {
                    mainWebView?.let { ensureCueUserAgent(it) }
                }
                // Di halaman login Cue jangan suntik JS berkala: captcha
                // Turnstile sedang menilai halaman, biarkan bersih.
                // Probe jalan lagi sendiri setelah pindah dari /login.
                mainWebView?.takeUnless { spec.providerId == "cue" && isCueAuthPage(it.url) }
                    ?.evaluateJavascript(probeScript) { raw ->
                    if (identityProbeRunnable !== this ||
                        !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) return@evaluateJavascript
                    val parsed = parseProbeOutput(raw)
                    if (parsed != null) {
                        if (parsed.typed.isNotEmpty()) {
                            capturedIdentityHint = parsed.typed
                        }
                        if (parsed.auth) {
                            consecutiveLoggedOut = 0
                            probeAwaitingConfirm = false
                            loggedOutReported = false
                            val resolved = parsed.email.ifEmpty { capturedIdentityHint.orEmpty() }
                            AccountSessionCoordinator.emitIdentityDetected(
                                spec,
                                resolved,
                                parsed.avatar.ifEmpty { null },
                                parsed.quotaText.ifEmpty { null },
                                parsed.quotaPct,
                                parsed.quotaDetailJson.ifEmpty { null },
                            )
                        } else if (parsed.loggedOut) {
                            consecutiveLoggedOut += 1
                            if (consecutiveLoggedOut == 1) {
                                probeAwaitingConfirm = true
                                uiHandler.removeCallbacks(this)
                                uiHandler.postDelayed(this, 350L)
                            } else if (consecutiveLoggedOut >= 2 && !loggedOutReported) {
                                probeAwaitingConfirm = false
                                loggedOutReported = true
                                AccountSessionCoordinator.emitSessionLoggedOut(spec)
                            } else {
                                probeAwaitingConfirm = false
                            }
                        } else {
                            consecutiveLoggedOut = 0
                            probeAwaitingConfirm = false
                        }
                    }
                }
                uiHandler.postDelayed(this, 4500L)
            }
        }
        identityProbeRunnable = task
        uiHandler.postDelayed(task, 250L)
    }

    private fun parseProbeOutput(raw: String?): ProbeData? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return try {
            val decoded = org.json.JSONTokener(raw).nextValue() as? String ?: return null
            val obj = JSONObject(decoded)
            val pctRaw = obj.optInt("quotaPct", -1)
            ProbeData(
                auth = obj.optBoolean("auth", false),
                loggedOut = obj.optBoolean("loggedOut", false),
                typed = obj.optString("typed", ""),
                email = obj.optString("email", ""),
                avatar = obj.optString("avatar", ""),
                quotaText = obj.optString("quotaText", ""),
                quotaPct = if (pctRaw in 0..100) pctRaw else null,
                quotaDetailJson = obj.optString("quotaDetail", ""),
            )
        } catch (ignored: Throwable) {
            null
        }
    }

    fun closeAndFinishFromManager(keepPage: Boolean = false) {
        closingFromManager = true
        clearAndroidProxyOverride()
        releaseSessionViews(keepPage)
        if (!isFinishing) {
            finish()
        }
    }

    private fun returnToAccountList() {
        val spec = currentSpec
        closingFromManager = true
        clearAndroidProxyOverride()
        releaseSessionViews(keepPage = true)
        if (spec != null) {
            AccountSessionCoordinator.emitActivityClosed(spec.switchSeq, spec.viewInstanceId)
        }
        finish()
    }

    private fun cancelPendingFileChooser() {
        pendingFilePathCallback?.onReceiveValue(null)
        pendingFilePathCallback = null
    }

    private fun cancelPendingWebPermissionRequest() {
        pendingWebPermissionRequest?.let { req ->
            runCatching { req.deny() }
        }
        pendingWebPermissionRequest = null
        pendingWebPermissionAllowedResources = null
    }

    private fun hideFullscreenCustomView() {
        val view = customView ?: return
        val cb = customViewCallback
        customView = null
        customViewCallback = null
        fullscreenContainer.removeView(view)
        fullscreenContainer.visibility = View.GONE
        runCatching { cb?.onCustomViewHidden() }
    }

    private fun destroyPopupWebView() {
        val popup = popupWebView
        popupWebView = null
        popupInputEnabled = false
        popupOverlayRoot.visibility = View.GONE
        popupDomainLabel.text = ""
        popupWebContainer.removeAllViews()
        popup?.setDownloadListener(null)
        popup?.removeJavascriptInterface(ANDROID_DOWNLOAD_BRIDGE_NAME)
        popup?.destroy()
    }

    private fun releaseSessionViews(keepPage: Boolean = false) {
        val spec = currentSpec
        val view = mainWebView
        val retain = keepPage && mainInputEnabled && popupWebView == null && committedAuthority != null &&
            view?.url?.let(Uri::parse)?.encodedAuthority == committedAuthority
        activeSessionGeneration.incrementAndGet()
        // Blob transfer SENGAJA tidak dibatalkan: file harus tetap turun
        // ke HP walau pindah akun/tutup layar (watchdog membereskan yang macet).
        mainWebView = null
        currentSpec = null
        committedAuthority = null
        stopIdentityProbeLoop()
        cancelPendingFileChooser()
        cancelPendingWebPermissionRequest()
        hideFullscreenCustomView()
        capturedIdentityHint = null
        mainInputEnabled = false
        destroyPopupWebView()
        mainWebContainer.removeAllViews()
        if (view == null) return
        view.setDownloadListener(null)
        view.removeJavascriptInterface(ANDROID_DOWNLOAD_BRIDGE_NAME)
        if (retain && spec != null) {
            view.visibility = View.INVISIBLE
            view.clearFocus()
            view.setOnTouchListener(null)
            view.webChromeClient = null
            RecentAccountPages.park(view, spec)
        } else {
            view.destroy()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureAccountWebView(
        wv: WebView,
        spec: AndroidAccountSessionSpec,
        supportMultipleWindows: Boolean,
        applyInitialSettings: Boolean,
        isPopup: Boolean,
    ): Boolean {
        runCatching {
            val cm = WebViewCompat.getProfile(wv).cookieManager
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, true)
        }
        // UA dipaksakan tiap bind (termasuk halaman parkir lama):
        // - Dot: desktop, chatgpt.com tidak mendukung browser HP.
        // - Cue: UA Android ASLI. UA desktop Mac palsu di HP Android
        //   membuat sinyal captcha Turnstile Cloudflare tidak konsisten
        //   (platform/sentuh/layar) -> "Verifikasi gagal" di cue.im/login.
        //   Pintu masuk Cue memang /login, halaman itu disajikan normal
        //   ke UA mobile (landing unduh hanya di root cue.im/).
        val desiredUserAgent = when (spec.providerId) {
            "dot" -> DESKTOP_USER_AGENT
            // Cue hibrida: halaman login UA Android asli (captcha),
            // halaman aplikasi UA desktop (web aslinya). Perpindahan
            // di tengah jalan dijaga ensureCueUserAgent().
            "cue" -> if (isCueAuthPage(spec.entryUrl)) {
                cueMobileUserAgent(wv)
            } else {
                DESKTOP_USER_AGENT
            }
            else -> sanitizeAndroidUserAgent(wv.settings.userAgentString)
        }
        val userAgentChanged = wv.settings.userAgentString != desiredUserAgent
        if (userAgentChanged) {
            wv.settings.userAgentString = desiredUserAgent
        }
        if (applyInitialSettings) {
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                setSupportMultipleWindows(supportMultipleWindows)
                javaScriptCanOpenWindowsAutomatically = false
                allowFileAccess = false
                // Wajib true: file pilihan picker unggahan (mis. Cue) datang
                // sebagai content:// URI; false bikin halaman gagal membaca
                // file-nya sehingga unggahan diam-diam gagal.
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                if (spec.providerId == "cue") {
                    // Layout desktop 1280 di layar HP: izinkan pinch-zoom
                    // supaya teks kecilnya tetap bisa dibaca/diketuk.
                    setSupportZoom(true)
                    builtInZoomControls = true
                    displayZoomControls = false
                }
            }
            if (spec.providerId == "cue" &&
                WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
            ) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        wv,
                        CUE_DESKTOP_EMULATION_SCRIPT,
                        setOf(
                            "https://cue.im",
                            "https://*.cue.im",
                            "https://manus.im",
                            "https://*.manus.im",
                        ),
                    )
                }
            }
            if (!isPopup && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        wv,
                        QUOTA_HOOK_INIT_SCRIPT,
                        setOf(
                            "https://muse.ai",
                            "https://*.muse.ai",
                            "https://app.hark.com",
                            "https://*.hark.com",
                            "https://cue.im",
                            "https://*.cue.im",
                            "https://manus.im",
                            "https://*.manus.im",
                            "https://chatgpt.com",
                            "https://*.chatgpt.com",
                            "https://*.openai.com",
                            "https://doubao.com",
                            "https://*.doubao.com",
                        ),
                    )
                }
            }
            spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(
                            wv,
                            tzScript,
                            setOf("*"),
                        )
                    }
                }
            }
        }
        wv.addJavascriptInterface(blobBridge, ANDROID_DOWNLOAD_BRIDGE_NAME)
        wv.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            handleDownloadRequest(wv, spec, url, userAgent, contentDisposition, mimeType, isPopup)
        })
        // Tekan lama gambar/tautan file: unduh jalur sendiri ke
        // file manager/galeri, tidak cuma pratinjau dari server.
        wv.setOnCreateContextMenuListener { menu, _, _ ->
            val hit = wv.hitTestResult
            val extra = hit.extra
            val downloadableType = hit.type == WebView.HitTestResult.IMAGE_TYPE ||
                hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE ||
                hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE
            if (downloadableType && !extra.isNullOrBlank() &&
                (extra.startsWith("https://", ignoreCase = true) ||
                    extra.startsWith("blob:", ignoreCase = true) ||
                    extra.startsWith("data:", ignoreCase = true))
            ) {
                menu.add(
                    AccountSessionLanguage.text("Unduh ke file manager", "Download to file manager"),
                ).setOnMenuItemClickListener {
                    handleDownloadRequest(
                        view = wv,
                        spec = spec,
                        url = extra,
                        userAgent = wv.settings.userAgentString,
                        contentDisposition = null,
                        mimeType = null,
                        isPopup = isPopup,
                    )
                    true
                }
            }
        }
        return userAgentChanged
    }

    private fun handleWebPermissionRequest(request: PermissionRequest) {
        val spec = currentSpec
        if (spec == null || isFinishing || isDestroyed) {
            runCatching { request.deny() }
            return
        }
        val originTrusted = AccountSessionCoordinator.hostMatchesAllowed(request.origin, spec.allowedHosts)
        val requested = request.resources ?: emptyArray()
        val targetResources = ArrayList<String>()
        for (res in requested) {
            when (res) {
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> targetResources.add(res)
                PermissionRequest.RESOURCE_AUDIO_CAPTURE,
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> {
                    if (originTrusted) targetResources.add(res)
                }
            }
        }
        if (targetResources.isEmpty()) {
            runCatching { request.deny() }
            return
        }
        val missingPerms = ArrayList<String>()
        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in targetResources &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPerms.add(Manifest.permission.RECORD_AUDIO)
        }
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in targetResources &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPerms.add(Manifest.permission.CAMERA)
        }
        if (missingPerms.isEmpty()) {
            runCatching { request.grant(targetResources.toTypedArray()) }
                .onFailure { runCatching { request.deny() } }
            return
        }
        cancelPendingWebPermissionRequest()
        pendingWebPermissionRequest = request
        pendingWebPermissionAllowedResources = targetResources.toTypedArray()
        mediaPermissionLauncher.launch(missingPerms.toTypedArray())
    }

    private fun decideMainFrameOverride(
        view: WebView,
        spec: AndroidAccountSessionSpec,
        uri: Uri,
        isRedirect: Boolean,
        isPopup: Boolean,
    ): Boolean {
        val raw = uri.toString()
        if (isPopup && raw == "about:blank") {
            return false
        }
        if (raw == "about:srcdoc") {
            return false
        }
        if (raw.startsWith("blob:https://", ignoreCase = true)) {
            val innerUri = runCatching { Uri.parse(raw.substring(5)) }.getOrNull()
            val allowed = AccountSessionCoordinator.hostMatchesAllowed(innerUri, spec.allowedHosts)
            if (!allowed && isPopup) destroyPopupWebView()
            return !allowed
        }
        if (AccountSessionCoordinator.isGoogleOAuthHost(uri) && !spec.allowedHosts.any { it == "*" }) {
            if (isPopup) destroyPopupWebView()
            AccountSessionCoordinator.emitExternalAuthUnavailable(
                spec.switchSeq,
                spec.viewInstanceId,
                "Sesuai kebijakan, Google OAuth harus menggunakan browser sistem. Silakan login dengan email/nomor ponsel, atau muat status login melalui “Impor Cookie” di pengaturan akun",
                raw,
            )
            return true
        }
        // Cue mode desktop: cegat navigasi SEBELUM halaman sempat
        // membuang ke landing unduh Android. Landing locale dan rute
        // /chat lama dinormalkan ke root desktop; halaman login memakai
        // UA Android asli (captcha), halaman lain UA desktop.
        if (spec.providerId == "cue") {
            val host = uri.host?.lowercase().orEmpty()
            if (host == "cue.im" || host.endsWith(".cue.im") ||
                host == "manus.im" || host.endsWith(".manus.im")
            ) {
                val target = if (isCueLandingRedirectPage(raw) || isCueDeadChatPage(raw)) {
                    "https://cue.im/"
                } else {
                    raw
                }
                val desired = if (isCueAuthPage(target)) {
                    cueMobileUserAgent(view)
                } else {
                    DESKTOP_USER_AGENT
                }
                if (target != raw || view.settings.userAgentString != desired) {
                    view.settings.userAgentString = desired
                    view.loadUrl(target)
                    return true
                }
            }
        }
        val allowed = AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)
        val navExt = uri.lastPathSegment.orEmpty().lowercase().substringAfterLast('.', "")
        // URL file di host luar (CDN bertanda tangan Muse dll) sebelumnya
        // diblokir/dihancurkan diam-diam: file tetap di server. Sekarang
        // jalur sendiri: unduh internal (cookie/proxy/VPN ikut) ke HP.
        if (shouldInterceptUrlAsDownload(uri, isRedirect, isPopup) ||
            (!allowed && navExt in DOWNLOAD_HINT_EXTENSIONS)
        ) {
            handleDownloadRequest(
                view = view,
                spec = spec,
                url = raw,
                userAgent = view.settings.userAgentString,
                contentDisposition = null,
                mimeType = null,
                isPopup = isPopup,
            )
            return true
        }
        if (!allowed && isPopup) {
            destroyPopupWebView()
        }
        return !allowed
    }

    private fun handleDownloadRequest(
        view: WebView,
        spec: AndroidAccountSessionSpec,
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        isPopup: Boolean,
        hintName: String? = null,
    ) {
        if (url.isNullOrBlank()) return
        if (currentSpec !== spec || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
            return
        }
        val gen = activeSessionGeneration.get()
        // Ketuk berulang saat unduhan sama masih jalan: jangan antre dobel,
        // beri tahu masih mengunduh (bukan macet).
        val dedupeKey = when {
            url.startsWith("blob:", ignoreCase = true) -> "blob:$url"
            url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true) -> "http:$url"
            else -> null
        }
        if (dedupeKey != null && !activeDownloadKeys.add(dedupeKey)) {
            showDownloadStatus(
                AccountSessionLanguage.text(
                    "Masih mengunduh, tunggu sampai selesai ya bro",
                    "Still downloading, please wait",
                ),
                canOpen = false, showDir = false, isError = false, autoHide = true,
            )
            return
        }
        if (isPopup && popupOverlayRoot.visibility != View.VISIBLE && !url.startsWith("blob:", ignoreCase = true)) {
            destroyPopupWebView()
        }
        when {
            url.startsWith("blob:", ignoreCase = true) -> {
                val defaultName = sanitizeDownloadFilename(
                    hintName?.takeIf { it.isNotBlank() }
                        ?: parseContentDispositionFilename(contentDisposition),
                    mimeType,
                )
                startBlobDownload(view, gen, url, defaultName, mimeType, isPopup, dedupeKey)
            }
            url.startsWith("data:", ignoreCase = true) -> {
                startDataDownload(gen, url, contentDisposition, mimeType, hintName)
            }
            url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true) -> {
                val guessed = hintName?.takeIf { it.isNotBlank() }
                    ?: parseContentDispositionFilename(contentDisposition)
                    ?: runCatching { URLUtil.guessFileName(url, contentDisposition, mimeType) }.getOrNull()
                val initialName = sanitizeDownloadFilename(guessed, mimeType)
                val profileCookies = runCatching {
                    WebViewCompat.getProfile(view).cookieManager
                }.getOrNull()
                val refererUrl = view.url
                val effectiveUa = userAgent?.takeIf { it.isNotBlank() } ?: view.settings.userAgentString
                // Unduhan publik dialihkan ke Chrome (jalan di latar belakang).
                // Tapi unduhan yang butuh cookie login akun / proxy TIDAK boleh
                // ke Chrome: cookie & proxy tidak ikut, hasilnya halaman login
                // atau IP salah. Yang begitu diunduh internal (cookie+proxy ikut).
                // Blob/data juga internal, Chrome tidak bisa mengakses blob WebView.
                // Video/media di Chrome cuma diputar, tidak jadi file.
                // Pakai DownloadManager sistem: masuk folder Download,
                // terlihat di notifikasi, jalan terus walau pindah aplikasi.
                // Kalau proxy/VPN aktif, unduh internal agar rute tidak bocor.
                val cookieHeader = runCatching { profileCookies?.getCookie(url) }.getOrNull()
                if (url.startsWith("http://", ignoreCase = true) && !cookieHeader.isNullOrBlank()) {
                    showDownloadStatus(
                        AccountSessionLanguage.text(
                            "Unduhan HTTP tidak aman diblokir agar cookie login tidak bocor",
                            "Insecure HTTP download blocked to protect login cookies",
                        ),
                        canOpen = false, showDir = false, isError = true, autoHide = true,
                    )
                    dedupeKey?.let { activeDownloadKeys.remove(it) }
                    return
                }
                // DownloadManager = proses sistem di luar VPN per-app dan cookie
                // akan tersimpan di database sistem: hanya untuk unduhan publik
                // HTTPS tanpa cookie, tanpa proxy, VPN mati.
                if (url.startsWith("https://", ignoreCase = true) && cookieHeader.isNullOrBlank() &&
                    spec.proxyUrl.isNullOrBlank() && !ProtonVpn.realActive(this) &&
                    enqueueSystemDownload(url, initialName, mimeType, effectiveUa, refererUrl, cookieHeader)
                ) {
                    showDownloadStatus(
                        AccountSessionLanguage.text(
                            "Mengunduh: $initialName (media masuk galeri)",
                            "Downloading: $initialName (media goes to gallery)",
                        ),
                        canOpen = false, showDir = true, isError = false, autoHide = true,
                    )
                    dedupeKey?.let { activeDownloadKeys.remove(it) }
                    return
                }
                startHttpDownload(
                    dedupeKey = dedupeKey,
                    sessionGen = gen,
                    spec = spec,
                    rawUrl = url,
                    initialName = initialName,
                    declaredMime = mimeType,
                    userAgent = effectiveUa,
                    refererUrl = refererUrl,
                    profileCookieManager = profileCookies,
                )
            }
            else -> {
                showDownloadStatus(
                    AccountSessionLanguage.text("Protokol tautan unduhan ini belum didukung", "Unsupported download link protocol"),
                    canOpen = false, showDir = false, isError = true, autoHide = true,
                )
                dedupeKey?.let { activeDownloadKeys.remove(it) }
            }
        }
    }

    private fun enqueueSystemDownload(
        rawUrl: String,
        fileName: String,
        mimeType: String?,
        userAgent: String,
        refererUrl: String?,
        cookieHeader: String?,
    ): Boolean {
        return runCatching {
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val request = DownloadManager.Request(Uri.parse(rawUrl)).apply {
                setTitle(fileName)
                setDescription(AccountSessionLanguage.text("MusGosip", "MusGosip"))
                setMimeType(resolveMimeType(fileName, mimeType))
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                // Media masuk folder galeri (Movies/Pictures/Music/MusGosip),
                // file lain tetap folder Download.
                val sysMime = resolveMimeType(fileName, mimeType).lowercase()
                val sysDir = when {
                    sysMime.startsWith("video/") -> Environment.DIRECTORY_MOVIES
                    sysMime.startsWith("image/") -> Environment.DIRECTORY_PICTURES
                    sysMime.startsWith("audio/") -> Environment.DIRECTORY_MUSIC
                    else -> Environment.DIRECTORY_DOWNLOADS
                }
                val sysSub = if (sysDir == Environment.DIRECTORY_DOWNLOADS) fileName else "MusGosip/$fileName"
                setDestinationInExternalPublicDir(sysDir, sysSub)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
                if (userAgent.isNotBlank()) addRequestHeader("User-Agent", userAgent)
                if (!cookieHeader.isNullOrBlank()) addRequestHeader("Cookie", cookieHeader)
            }
            dm.enqueue(request)
            true
        }.getOrDefault(false)
    }

    private fun openDownloadInChrome(rawUrl: String): Boolean {
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase()
        if (scheme != "https" && scheme != "http") return false
        val chromeIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.android.chrome")
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { startActivity(chromeIntent) }.isSuccess) return true
        // Chrome tidak ada: browser bawaan tetap lebih aman dari unduhan
        // internal yang putus saat aplikasi ditinggal.
        val fallbackIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { startActivity(fallbackIntent) }.isSuccess
    }

    private fun resolveJavaNetProxy(proxyUrl: String?): Proxy? {
        val cleaned = proxyUrl?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        // Fail-closed: proxy diset tapi tidak valid = unduhan gagal,
        // JANGAN diam-diam direct (IP asli bocor).
        val u = Uri.parse(cleaned)
        if (!u.userInfo.isNullOrBlank()) {
            throw IllegalArgumentException("Proxy ber-username/password belum didukung unduhan internal; unduhan dibatalkan agar IP asli tidak bocor")
        }
        val scheme = u.scheme?.lowercase().orEmpty()
        val host = u.host?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Alamat proxy akun tidak valid; unduhan dibatalkan agar IP asli tidak bocor")
        val port = if (u.port > 0) u.port
            else throw IllegalArgumentException("Port proxy akun tidak valid; unduhan dibatalkan agar IP asli tidak bocor")
        return when (scheme) {
            "http", "https" -> Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
            "socks", "socks4", "socks5" -> Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
            else -> throw IllegalArgumentException("Jenis proxy akun tidak didukung; unduhan dibatalkan agar IP asli tidak bocor")
        }
    }

    private fun startHttpDownload(
        dedupeKey: String?,
        sessionGen: Long,
        spec: AndroidAccountSessionSpec,
        rawUrl: String,
        initialName: String,
        declaredMime: String?,
        userAgent: String,
        refererUrl: String?,
        profileCookieManager: android.webkit.CookieManager?,
    ) {
        val downloadProxy = try {
            resolveJavaNetProxy(spec.proxyUrl)
        } catch (t: Throwable) {
            dedupeKey?.let { activeDownloadKeys.remove(it) }
            showDownloadStatus(
                AccountSessionLanguage.text("Unduhan gagal: ${t.message}", "Download failed: ${t.message}"),
                canOpen = false, showDir = false, isError = true, autoHide = true,
            )
            return
        }
        showDownloadStatus(
            AccountSessionLanguage.text("Mengunduh: $initialName…", "Downloading $initialName…"),
            canOpen = false, showDir = false, isError = false, autoHide = false,
        )
        downloadExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                val initialParsed = URL(rawUrl)
                var currentUrl = initialParsed
                var activeConn: HttpURLConnection? = null
                for (hop in 0 until 10) {
                    val scheme = currentUrl.protocol.lowercase()
                    if (scheme != "https" && scheme != "http") {
                        throw IllegalArgumentException("Protokol alamat unduhan tidak didukung")
                    }
                    val rawConn = if (downloadProxy != null) {
                        currentUrl.openConnection(downloadProxy)
                    } else {
                        currentUrl.openConnection()
                    }
                    val c = (rawConn as HttpURLConnection).apply {
                        connectTimeout = 20_000
                        readTimeout = 60_000
                        instanceFollowRedirects = false
                        if (userAgent.isNotEmpty()) setRequestProperty("User-Agent", userAgent)
                        if (isSameSiteOrAllowedHost(initialParsed.host, currentUrl.host, spec.allowedHosts)) {
                            profileCookieManager?.getCookie(currentUrl.toString())
                                ?.takeIf { it.isNotEmpty() }
                                ?.let { setRequestProperty("Cookie", it) }
                            if (!refererUrl.isNullOrBlank() &&
                                isSameSiteOrAllowedHost(initialParsed.host, Uri.parse(refererUrl).host, spec.allowedHosts)
                            ) {
                                setRequestProperty("Referer", refererUrl)
                            }
                        }
                    }
                    val code = c.responseCode
                    if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                        code == HttpURLConnection.HTTP_MOVED_TEMP ||
                        code == HttpURLConnection.HTTP_SEE_OTHER ||
                        code == 307 ||
                        code == 308
                    ) {
                        val loc = c.getHeaderField("Location")
                        c.disconnect()
                        if (loc.isNullOrBlank()) throw IllegalStateException("Pengalihan unduhan tidak memiliki alamat tujuan")
                        currentUrl = URL(currentUrl, loc)
                        continue
                    }
                    activeConn = c
                    break
                }
                conn = activeConn ?: throw IllegalStateException("Terlalu banyak pengalihan unduhan")
                val status = conn.responseCode
                if (status !in 200..299) {
                    throw IllegalStateException("Server mengembalikan status kesalahan (HTTP $status)")
                }
                val contentDisp = conn.getHeaderField("Content-Disposition")
                val serverMime = conn.contentType ?: declaredMime
                val rawName = parseContentDispositionFilename(contentDisp)
                    ?: runCatching { URLUtil.guessFileName(currentUrl.toString(), contentDisp, serverMime) }.getOrNull()
                    ?: initialName
                val finalName = sanitizeDownloadFilename(rawName, serverMime)
                val finalMime = resolveMimeType(finalName, serverMime)
                val expectedBytes = conn.contentLengthLong
                var copiedBytes = 0L
                val contentEncoding = conn.contentEncoding?.lowercase().orEmpty()
                val saved = conn.inputStream.use { input ->
                    saveStreamToPublicDownloads(finalName, finalMime) { out ->
                        copiedBytes = copyStreamWithCheck(input, out, sessionGen, finalName, expectedBytes)
                        // Cek SEBELUM file dipublikasi ke galeri/Downloads:
                        // file terpotong tidak boleh tertinggal sebagai file rusak.
                        if (expectedBytes > 0 && copiedBytes != expectedBytes &&
                            (contentEncoding.isEmpty() || contentEncoding == "identity")
                        ) {
                            throw IllegalStateException("Unduhan terpotong ($copiedBytes dari $expectedBytes byte), coba lagi")
                        }
                    }
                }
                onDownloadCompleted(sessionGen, saved)
            } catch (t: Throwable) {
                onDownloadFailed(sessionGen, t.message ?: "Unduhan jaringan gagal")
            } finally {
                dedupeKey?.let { activeDownloadKeys.remove(it) }
                conn?.disconnect()
            }
        }
    }

    private fun startDataDownload(
        sessionGen: Long,
        dataUrl: String,
        contentDisposition: String?,
        declaredMime: String?,
        hintName: String? = null,
    ) {
        val commaIdx = dataUrl.indexOf(',')
        if (commaIdx <= 5) {
            showDownloadStatus(
                AccountSessionLanguage.text("Tautan unduhan data tidak valid", "Invalid data download link"),
                canOpen = false, showDir = false, isError = true, autoHide = true,
            )
            return
        }
        val meta = dataUrl.substring(5, commaIdx)
        val payload = dataUrl.substring(commaIdx + 1)
        val isBase64 = meta.split(';').any { it.trim().equals("base64", ignoreCase = true) }
        val dataMime = meta.substringBefore(';').trim().ifEmpty { declaredMime ?: "application/octet-stream" }
        val fileName = sanitizeDownloadFilename(hintName?.takeIf { it.isNotBlank() } ?: parseContentDispositionFilename(contentDisposition), dataMime)
        showDownloadStatus(
            AccountSessionLanguage.text("Menyimpan: $fileName…", "Saving $fileName…"),
            canOpen = false, showDir = false, isError = false, autoHide = false,
        )
        downloadExecutor.execute {
            try {
                val bytes = if (isBase64) {
                    Base64.decode(payload, Base64.DEFAULT)
                } else {
                    URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8)
                }
                val finalMime = resolveMimeType(fileName, dataMime)
                val saved = saveStreamToPublicDownloads(fileName, finalMime) { out ->
                    out.write(bytes)
                }
                onDownloadCompleted(sessionGen, saved)
            } catch (t: Throwable) {
                onDownloadFailed(sessionGen, t.message ?: "Gagal menyimpan data")
            }
        }
    }

    private fun startBlobDownload(
        view: WebView,
        sessionGen: Long,
        blobUrl: String,
        defaultName: String,
        mimeType: String?,
        isPopup: Boolean,
        dedupeKey: String?,
    ) {
        val token = UUID.randomUUID().toString()
        synchronized(blobLock) {
            pendingBlobTokens[token] = BlobInitMeta(
                generation = sessionGen,
                defaultName = defaultName,
                fallbackMime = mimeType?.trim().orEmpty(),
                dedupeKey = dedupeKey,
            )
        }
        showDownloadStatus(
            AccountSessionLanguage.text("Mengunduh: $defaultName…", "Downloading $defaultName…"),
            canOpen = false, showDir = false, isError = false, autoHide = false,
        )
        val quotedToken = JSONObject.quote(token)
        val quotedUrl = JSONObject.quote(blobUrl)
        val js = """
            (() => {
              const token = $quotedToken;
              const blobUrl = $quotedUrl;
              const bridge = window.$ANDROID_DOWNLOAD_BRIDGE_NAME;
              if (!bridge) return;
              (async () => {
                try {
                  const last = window.__maamLastDownload;
                  const hintName = (last && Date.now() - last.ts < 15000 && (!last.url || last.url === blobUrl))
                    ? (last.name || '')
                    : '';
                  const res = await fetch(blobUrl);
                  if (!res.ok) throw new Error('HTTP ' + res.status);
                  const blob = await res.blob();
                  if (blob.size > 2 * 1024 * 1024 * 1024) throw new Error('File melebihi batas ukuran 2GB');
                  const mime = blob.type || '';
                  bridge.beginBlobDownload(token, hintName, mime, blob.size);
                  const chunkSize = 384 * 1024;
                  let offset = 0;
                  while (offset < blob.size) {
                    const slice = blob.slice(offset, offset + chunkSize);
                    const buf = await slice.arrayBuffer();
                    const bytes = new Uint8Array(buf);
                    let binary = '';
                    const step = 0x8000;
                    for (let i = 0; i < bytes.length; i += step) {
                      binary += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
                    }
                    bridge.appendBlobChunk(token, btoa(binary));
                    offset += chunkSize;
                  }
                  bridge.finishBlobDownload(token, ${if (isPopup) "true" else "false"});
                } catch (e) {
                  try {
                    bridge.failBlobDownload(token, (e && e.message) ? String(e.message) : 'Gagal membaca file Blob', ${if (isPopup) "true" else "false"});
                  } catch (_) {}
                }
              })();
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
        // Watchdog: kalau bridge tidak pernah mulai (blob keburu hilang,
        // halaman pindah), jangan biarkan banner "Mengunduh…" selamanya.
        uiHandler.postDelayed({
            val stuck = synchronized(blobLock) { pendingBlobTokens.remove(token) }
            if (stuck != null) {
                stuck.dedupeKey?.let { activeDownloadKeys.remove(it) }
                onDownloadFailed(
                    stuck.generation,
                    "File tidak terbaca dari halaman, coba ketuk unduh lagi",
                )
            }
        }, 45_000L)
    }

    private inner class AndroidBlobDownloadBridge {
        // Jalur unduhan sendiri dari klik halaman (a[download]/blob/data/
        // tombol Unduh): native yang mengunduh ke file manager/galeri,
        // tidak menunggu DownloadListener/navigasi WebView yang sering
        // tidak terjadi untuk blob atau URL file bertanda tangan.
        @JavascriptInterface
        fun downloadUrl(url: String, hintName: String) {
            uiHandler.post {
                val spec = currentSpec ?: return@post
                val popupVisible = popupWebView != null &&
                    popupOverlayRoot.visibility == View.VISIBLE
                val view = if (popupVisible) popupWebView else mainWebView
                view ?: return@post
                handleDownloadRequest(
                    view = view,
                    spec = spec,
                    url = url,
                    userAgent = view.settings.userAgentString,
                    contentDisposition = null,
                    mimeType = null,
                    isPopup = popupVisible,
                    hintName = hintName.takeIf { it.isNotBlank() },
                )
            }
        }

        @JavascriptInterface
        fun beginBlobDownload(token: String, hintName: String, mimeType: String, expectedBytes: Long) {
            val meta = synchronized(blobLock) {
                val m = pendingBlobTokens.remove(token) ?: return
                m
            }
            val effectiveMime = mimeType.trim().ifEmpty { meta.fallbackMime }
            val resolvedName = sanitizeDownloadFilename(
                hintName.trim().ifEmpty { meta.defaultName },
                effectiveMime,
            )
            val tmpDir = File(applicationContext.cacheDir, "dl_tmp").apply { mkdirs() }
            val tempFile = File(tmpDir, "blob_${UUID.randomUUID()}.part")
            try {
                val fos = FileOutputStream(tempFile)
                val session = BlobTransferSession(
                    token = token,
                    generation = meta.generation,
                    defaultName = resolvedName,
                    tempFile = tempFile,
                    stream = fos,
                    mimeType = effectiveMime,
                    hintName = hintName.trim(),
                    expectedBytes = expectedBytes,
                    dedupeKey = meta.dedupeKey,
                )
                synchronized(blobLock) {
                    activeBlobSessions[token] = session
                }
                scheduleBlobStallWatchdog(token)
                uiHandler.post {
                    run {
                        showDownloadStatus(
                            AccountSessionLanguage.text("Mengunduh: $resolvedName…", "Downloading $resolvedName…"),
                            canOpen = false, showDir = false, isError = false, autoHide = false,
                        )
                    }
                }
            } catch (t: Throwable) {
                tempFile.delete()
                meta.dedupeKey?.let { activeDownloadKeys.remove(it) }
                onDownloadFailed(meta.generation, t.message ?: "Tidak dapat membuat file unduhan sementara")
            }
        }

        @JavascriptInterface
        fun appendBlobChunk(token: String, base64Chunk: String) {
            val session = synchronized(blobLock) { activeBlobSessions[token] } ?: return
            try {
                val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
                synchronized(blobLock) {
                    val active = activeBlobSessions[token] ?: return
                    active.lastChunkAt = System.currentTimeMillis()
                    if (active.totalBytes + bytes.size > MAX_BLOB_DOWNLOAD_BYTES) {
                        activeBlobSessions.remove(token)
                        runCatching { active.stream.close() }
                        active.tempFile.delete()
                        active.dedupeKey?.let { activeDownloadKeys.remove(it) }
                        onDownloadFailed(active.generation, "File melebihi batas ukuran 2GB")
                        return
                    }
                    active.stream.write(bytes)
                    active.totalBytes += bytes.size
                    if (active.totalBytes % (512L * 1024L) < bytes.size) {
                        showDownloadProgress(
                            active.hintName.ifEmpty { active.defaultName },
                            active.totalBytes,
                            active.expectedBytes,
                        )
                    }
                }
            } catch (t: Throwable) {
                abortBlobSession(token)
                onDownloadFailed(session.generation, t.message ?: "Gagal menulis bagian unduhan")
            }
        }

        @JavascriptInterface
        fun finishBlobDownload(token: String, closeHiddenPopup: Boolean) {
            val session = synchronized(blobLock) { activeBlobSessions.remove(token) } ?: return
            runCatching {
                session.stream.flush()
                session.stream.close()
            }
            if (closeHiddenPopup) {
                uiHandler.post {
                    if (popupOverlayRoot.visibility != View.VISIBLE) {
                        destroyPopupWebView()
                    }
                }
            }
            val finalName = sanitizeDownloadFilename(
                session.hintName.ifEmpty { session.defaultName },
                session.mimeType,
            )
            val finalMime = resolveMimeType(finalName, session.mimeType)
            downloadExecutor.execute {
                try {
                    if (session.expectedBytes > 0 && session.totalBytes != session.expectedBytes) {
                        throw IllegalStateException(
                            "Unduhan terpotong (${session.totalBytes} dari ${session.expectedBytes} byte), coba lagi",
                        )
                    }
                    val saved = FileInputStream(session.tempFile).use { input ->
                        saveStreamToPublicDownloads(finalName, finalMime) { out ->
                            copyStreamWithCheck(input, out, session.generation, finalName, session.tempFile.length())
                        }
                    }
                    onDownloadCompleted(session.generation, saved)
                } catch (t: Throwable) {
                    onDownloadFailed(session.generation, t.message ?: "Gagal mengekspor file")
                } finally {
                    session.tempFile.delete()
                    session.dedupeKey?.let { activeDownloadKeys.remove(it) }
                }
            }
        }

        @JavascriptInterface
        fun failBlobDownload(token: String, reason: String, closeHiddenPopup: Boolean) {
            val gen = abortBlobSession(token) ?: synchronized(blobLock) {
                val m = pendingBlobTokens.remove(token)
                m?.dedupeKey?.let { activeDownloadKeys.remove(it) }
                m?.generation
            }
            if (closeHiddenPopup) {
                uiHandler.post {
                    if (popupOverlayRoot.visibility != View.VISIBLE) {
                        destroyPopupWebView()
                    }
                }
            }
            if (gen != null) {
                onDownloadFailed(gen, reason.ifBlank { "Unduhan gagal" })
            }
        }
    }

    private fun abortBlobSession(token: String): Long? {
        val session = synchronized(blobLock) { activeBlobSessions.remove(token) } ?: return null
        runCatching { session.stream.close() }
        session.tempFile.delete()
        session.dedupeKey?.let { activeDownloadKeys.remove(it) }
        return session.generation
    }

    // Blob yang halamannya mati di tengah jalan tidak boleh menggantung
    // selamanya: 90 detik tanpa chunk = gagal jujur, file parsial dibuang.
    private fun scheduleBlobStallWatchdog(token: String) {
        uiHandler.postDelayed({
            val session = synchronized(blobLock) { activeBlobSessions[token] }
            if (session != null) {
                if (System.currentTimeMillis() - session.lastChunkAt >= 90_000L) {
                    val gen = abortBlobSession(token)
                    if (gen != null) {
                        onDownloadFailed(gen, "Unduhan terputus di tengah jalan, coba ketuk unduh lagi")
                    }
                } else {
                    scheduleBlobStallWatchdog(token)
                }
            }
        }, 95_000L)
    }

    // Unduhan SENGAJA lepas dari generation sesi: pindah akun/back tidak
    // boleh membunuh unduhan yang sedang jalan (file harus tetap masuk
    // folder Download). sessionGen hanya untuk banner.
    private fun formatDownloadSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(java.util.Locale.US, "%.0f KB", kb)
        return String.format(java.util.Locale.US, "%.1f MB", kb / 1024.0)
    }

    private fun showDownloadProgress(name: String, done: Long, expected: Long) {
        val label = if (expected > 0) {
            val pct = (done * 100 / expected).coerceIn(0, 100)
            "Mengunduh: $name — ${formatDownloadSize(done)} / ${formatDownloadSize(expected)} ($pct%)"
        } else {
            "Mengunduh: $name — ${formatDownloadSize(done)}"
        }
        uiHandler.post {
            if (!isFinishing && !isDestroyed) {
                showDownloadStatus(label, canOpen = false, showDir = false, isError = false, autoHide = false)
            }
        }
    }

    private fun copyStreamWithCheck(
        input: InputStream,
        output: OutputStream,
        sessionGen: Long,
        progressName: String? = null,
        expectedBytes: Long = 0L,
    ): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        var lastProgressAt = 0L
        while (true) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedException("Unduhan dibatalkan")
            }
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
            total += n
            if (progressName != null) {
                val now = System.currentTimeMillis()
                if (now - lastProgressAt >= 700L) {
                    lastProgressAt = now
                    showDownloadProgress(progressName, total, expectedBytes)
                }
            }
            if (total > MAX_BLOB_DOWNLOAD_BYTES * 4) {
                throw IllegalStateException("File melebihi batas ukuran 8GB")
            }
        }
        output.flush()
        return total
    }

    private fun saveStreamToPublicDownloads(
        filename: String,
        mimeType: String,
        writer: (OutputStream) -> Unit,
    ): SavedDownloadResult {
        val ctx = applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            // PENTING galeri: video/gambar/audio WAJIB masuk koleksi media
            // (Video/Images/Audio) di Movies/Pictures/Music/MusGosip.
            // Kalau dimasukkan koleksi Downloads, file ada di file manager
            // tapi galeri tidak menampilkannya.
            val lowerMime = mimeType.lowercase()
            val collectionUri: Uri
            val relativePath: String
            val locationLabel: String
            when {
                lowerMime.startsWith("video/") -> {
                    collectionUri = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    relativePath = "${Environment.DIRECTORY_MOVIES}/MusGosip"
                    locationLabel = "galeri (Movies/MusGosip)"
                }
                lowerMime.startsWith("image/") -> {
                    collectionUri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    relativePath = "${Environment.DIRECTORY_PICTURES}/MusGosip"
                    locationLabel = "galeri (Pictures/MusGosip)"
                }
                lowerMime.startsWith("audio/") -> {
                    collectionUri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                    relativePath = "${Environment.DIRECTORY_MUSIC}/MusGosip"
                    locationLabel = "galeri (Music/MusGosip)"
                }
                else -> {
                    collectionUri = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                    relativePath = Environment.DIRECTORY_DOWNLOADS
                    locationLabel = "Unduhan"
                }
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val itemUri = resolver.insert(collectionUri, values)
                ?: throw IllegalStateException("Tidak dapat membuat file di folder unduhan sistem")
            try {
                resolver.openOutputStream(itemUri, "w")?.use { out ->
                    writer(out)
                } ?: throw IllegalStateException("Tidak dapat menulis file unduhan sistem")
                val doneValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                val updated = resolver.update(itemUri, doneValues, null, null)
                if (updated <= 0) {
                    throw IllegalStateException("File tersimpan tapi tidak muncul di file manager (IS_PENDING gagal dilepas)")
                }
                val actualName = runCatching {
                    resolver.query(itemUri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { cursor ->
                            if (cursor.moveToFirst()) cursor.getString(0) else null
                        }
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: filename
                return SavedDownloadResult(
                    filename = actualName,
                    mimeType = mimeType,
                    openUri = itemUri,
                    publicDownloads = true,
                    fallbackDir = null,
                    locationLabel = locationLabel,
                )
            } catch (t: Throwable) {
                runCatching { resolver.delete(itemUri, null, null) }
                throw t
            }
        }

        val preLowerMime = mimeType.lowercase()
        val preDirType = when {
            preLowerMime.startsWith("video/") -> Environment.DIRECTORY_MOVIES
            preLowerMime.startsWith("image/") -> Environment.DIRECTORY_PICTURES
            preLowerMime.startsWith("audio/") -> Environment.DIRECTORY_MUSIC
            else -> Environment.DIRECTORY_DOWNLOADS
        }
        val preLocationLabel = when (preDirType) {
            Environment.DIRECTORY_MOVIES -> "galeri (Movies/MusGosip)"
            Environment.DIRECTORY_PICTURES -> "galeri (Pictures/MusGosip)"
            Environment.DIRECTORY_MUSIC -> "galeri (Music/MusGosip)"
            else -> "Unduhan"
        }
        val publicBase = Environment.getExternalStoragePublicDirectory(preDirType)
        val publicDir = if (preDirType == Environment.DIRECTORY_DOWNLOADS) publicBase else File(publicBase, "MusGosip")
        val tryPublic = runCatching {
            if (!publicDir.exists()) publicDir.mkdirs()
            val outFile = createUniqueFile(publicDir, filename)
            try {
                FileOutputStream(outFile).use { out -> writer(out) }
            } catch (t: Throwable) {
                outFile.delete()
                throw t
            }
            MediaScannerConnection.scanFile(ctx, arrayOf(outFile.absolutePath), arrayOf(mimeType), null)
            val uri = runCatching {
                FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", outFile)
            }.getOrNull()
            SavedDownloadResult(
                filename = outFile.name,
                mimeType = mimeType,
                openUri = uri,
                publicDownloads = true,
                fallbackDir = publicDir,
                locationLabel = preLocationLabel,
            )
        }.getOrNull()
        if (tryPublic != null) return tryPublic

        val fallbackDir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(ctx.filesDir, "Download")
        if (!fallbackDir.exists()) fallbackDir.mkdirs()
        val fallbackFile = createUniqueFile(fallbackDir, filename)
        try {
            FileOutputStream(fallbackFile).use { out -> writer(out) }
        } catch (t: Throwable) {
            fallbackFile.delete()
            throw t
        }
        return SavedDownloadResult(
            filename = fallbackFile.name,
            mimeType = mimeType,
            openUri = null,
            publicDownloads = false,
            fallbackDir = fallbackDir,
        )
    }

    private fun createUniqueFile(dir: File, filename: String): File {
        var candidate = File(dir, filename)
        if (!candidate.exists()) return candidate
        val dot = filename.lastIndexOf('.')
        val stem = if (dot > 0) filename.substring(0, dot) else filename
        val ext = if (dot > 0) filename.substring(dot) else ""
        var counter = 1
        while (candidate.exists() && counter < 1000) {
            candidate = File(dir, "$stem ($counter)$ext")
            counter += 1
        }
        return candidate
    }

    private fun onDownloadCompleted(sessionGen: Long, saved: SavedDownloadResult) {
        uiHandler.post {
            if (isFinishing || isDestroyed) return@post
            lastDownloadedUri = saved.openUri
            lastDownloadedMime = saved.mimeType
            lastDownloadedFallbackDir = saved.fallbackDir
            val prefix = if (saved.publicDownloads) {
                AccountSessionLanguage.text(
                    "Tersimpan di ${saved.locationLabel}: ",
                    "Saved to ${saved.locationLabel}: ",
                )
            } else {
                AccountSessionLanguage.text("Tersimpan (folder unduhan aplikasi): ", "Saved to app downloads: ")
            }
            showDownloadStatus(
                text = "$prefix${saved.filename}",
                canOpen = saved.openUri != null,
                showDir = saved.publicDownloads,
                isError = false,
                autoHide = true,
            )
        }
    }

    private fun onDownloadFailed(sessionGen: Long, reason: String) {
        uiHandler.post {
            if (isFinishing || isDestroyed) return@post
            lastDownloadedUri = null
            showDownloadStatus(
                text = AccountSessionLanguage.text("Unduhan gagal: $reason", "Download failed: $reason"),
                canOpen = false,
                showDir = false,
                isError = true,
                autoHide = true,
            )
        }
    }

    private fun showDownloadStatus(
        text: String,
        canOpen: Boolean,
        showDir: Boolean,
        isError: Boolean,
        autoHide: Boolean,
    ) {
        cancelDownloadBannerTimer()
        downloadBannerText.text = text
        downloadBannerText.setTextColor(
            Color.parseColor(if (isError) "#B91C1C" else "#111827")
        )
        downloadOpenBtn.visibility = if (canOpen) View.VISIBLE else View.GONE
        downloadDirBtn.visibility = if (showDir) View.VISIBLE else View.GONE
        downloadBannerRoot.visibility = View.VISIBLE
        if (autoHide) {
            val task = Runnable { hideDownloadBanner() }
            downloadBannerHideRunnable = task
            uiHandler.postDelayed(task, 10_000L)
        }
    }

    private fun cancelDownloadBannerTimer() {
        downloadBannerHideRunnable?.let { uiHandler.removeCallbacks(it) }
        downloadBannerHideRunnable = null
    }

    private fun hideDownloadBanner() {
        cancelDownloadBannerTimer()
        downloadBannerRoot.visibility = View.GONE
    }

    private fun openLastDownloadedFile() {
        val uri = lastDownloadedUri ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, lastDownloadedMime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            val generic = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (runCatching { startActivity(generic) }.isFailure) {
                showDownloadStatus(
                    text = AccountSessionLanguage.text(
                        "Belum ada aplikasi yang dapat membuka format ini secara langsung, ketuk “Folder unduhan” untuk melihatnya",
                        "No app can open this file type. Find it in Downloads.",
                    ),
                    canOpen = false,
                    showDir = true,
                    isError = false,
                    autoHide = true,
                )
            }
        } catch (_: Throwable) {
            openDownloadsFolder()
        }
    }

    private fun openDownloadsFolder() {
        val openedDownloads = runCatching {
            startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
        }.isSuccess
        if (openedDownloads) return

        val openedDoc = runCatching {
            val docIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivity(docIntent)
        }.isSuccess
        if (!openedDoc) {
            val hint = lastDownloadedFallbackDir?.absolutePath
                ?: AccountSessionLanguage.text("Pengelola File sistem -> Unduhan", "Files → Downloads")
            showDownloadStatus(
                text = AccountSessionLanguage.text("Lihat file yang telah diunduh di $hint", "Find downloaded files in $hint"),
                canOpen = lastDownloadedUri != null,
                showDir = false,
                isError = false,
                autoHide = true,
            )
        }
    }

    private class ChevronView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            paint.strokeWidth = 2.4f * d
            val cx = width / 2f
            val cy = height / 2f
            val path = Path().apply {
                moveTo(cx + 3.5f * d, cy - 6f * d)
                lineTo(cx - 3.5f * d, cy)
                lineTo(cx + 3.5f * d, cy + 6f * d)
            }
            canvas.drawPath(path, paint)
        }
    }

    private class GlobeView(context: Context) : View(context) {
        var strokeColor: Int = Color.parseColor("#9CA3AF")
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            paint.color = strokeColor
            paint.strokeWidth = 1.6f * d
            val r = minOf(width, height) / 2f - 2f * d
            val cx = width / 2f
            val cy = height / 2f
            canvas.drawCircle(cx, cy, r, paint)
            canvas.drawOval(RectF(cx - r * 0.45f, cy - r, cx + r * 0.45f, cy + r), paint)
            canvas.drawLine(cx - r, cy, cx + r, cy, paint)
            val dy = r * 0.55f
            val half = kotlin.math.sqrt((r * r - dy * dy).toDouble()).toFloat()
            canvas.drawLine(cx - half, cy - dy, cx + half, cy - dy, paint)
            canvas.drawLine(cx - half, cy + dy, cx + half, cy + dy, paint)
        }
    }
}
