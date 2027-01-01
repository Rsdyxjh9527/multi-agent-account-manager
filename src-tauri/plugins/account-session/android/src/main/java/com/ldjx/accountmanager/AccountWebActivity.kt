package com.ldjx.accountmanager

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.TextUtils
import android.util.Base64
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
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

    private lateinit var headerTitleView: TextView
    private lateinit var backBtn: Button
    private lateinit var desktopModeBtn: Button
    private lateinit var refreshBtn: Button
    private lateinit var closePopupBtn: Button
    private lateinit var mainWebContainer: FrameLayout
    private lateinit var loadingView: ProgressBar
    private lateinit var popupOverlayRoot: LinearLayout
    private lateinit var popupDomainLabel: TextView
    private lateinit var popupWebContainer: FrameLayout
    private lateinit var popupLoadingView: ProgressBar
    private lateinit var downloadBannerRoot: LinearLayout
    private lateinit var downloadBannerText: TextView
    private lateinit var downloadOpenBtn: Button
    private lateinit var downloadDirBtn: Button
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var rootLayout: FrameLayout
    private lateinit var switchBall: TextView
    // 悬浮球是否处于无操作贴边隐藏状态（只露约 1/3）；隐藏偏移走
    // translationX，不写进持久化位置，恢复时回到吸附位置。
    private var switchBallHidden = false
    private val switchBallIdleRunnable = Runnable { hideSwitchBallToEdge() }
    // 悬浮球切换弹窗（打开时向 Rust 现拉全部账号，回推后原地刷新列表）。
    private var switchDialog: AlertDialog? = null
    private var switchListContainer: LinearLayout? = null
    private var switchDialogRequestId: Long = 0L
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    // 防手滑误触返回：第一次按返回只弹无按钮提示框，弹窗期间再按一次返回才回账户列表。
    private var exitConfirmDialog: AlertDialog? = null

    private var currentSpec: AndroidAccountSessionSpec? = null
    private var mainWebView: WebView? = null
    private var committedAuthority: String? = null
    private var popupWebView: WebView? = null
    private var mainInputEnabled: Boolean = false
    private var popupInputEnabled: Boolean = false
    private var popupCommitted: Boolean = false
    private var isConnectorOAuthPopup: Boolean = false
    private var isConnectorOAuthMain: Boolean = false
    private var isMuseCloudPopup: Boolean = false
    private var desktopModeEnabled: Boolean = false
    private var closingFromManager: Boolean = false
    private var capturedIdentityHint: String? = null
    private var pendingFilePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingWebPermissionRequest: PermissionRequest? = null
    private var pendingWebPermissionAllowedResources: Array<String>? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private var identityProbeRunnable: Runnable? = null
    private var probeAwaitingConfirm: Boolean = false
    private val downloadExecutor = Executors.newSingleThreadExecutor()
    private val probeExecutor = Executors.newCachedThreadPool()
    private val activeSessionGeneration = AtomicLong(1L)
    private val blobLock = Any()
    private val pendingBlobTokens = HashMap<String, BlobInitMeta>()
    private val activeBlobSessions = HashMap<String, BlobTransferSession>()
    private val blobBridge = AndroidBlobDownloadBridge()
    private val desktopBridge = AndroidDesktopBridge()
    private var downloadBannerHideRunnable: Runnable? = null
    private var lastDownloadedUri: Uri? = null
    private var lastDownloadedMime: String = "*/*"
    private var lastDownloadedFallbackDir: File? = null

    private data class BlobInitMeta(
        val generation: Long,
        val defaultName: String,
        val fallbackMime: String,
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

    // 后台保活前台服务的通知权限（Android 13+）；拒绝也不影响保活本身，
    // 只是通知不可见。结果不需要处理。
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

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
        private var proxyOwner: java.lang.ref.WeakReference<AccountWebActivity>? = null

        // 最近一次成功应用的进程级代理覆盖 URL；onResume 时据此判断是否需要
        // 重新应用（URL 没变就不重复 setProxyOverride，避免无谓地扰动已有连接）。
        private var lastAppliedProxyUrl: String? = null

        // 悬浮球：直径、无操作贴边隐藏的延时与露出比例、隐藏时透明度。
        private const val SWITCH_BALL_SIZE_DP = 40
        private const val SWITCH_BALL_IDLE_HIDE_MS = 3_000L
        private const val SWITCH_BALL_HIDDEN_ALPHA = 0.35f

        private const val QUOTA_HOOK_INIT_SCRIPT = """
            (() => {
              try {
                if (location.protocol !== 'https:') return;
                if (window !== window.top) return;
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
                  if (diffDays === 0) return '今天 ' + hhmm + ' 重置';
                  if (diffDays === 1) return '明天 ' + hhmm + ' 重置';
                  if (d.getFullYear() === now.getFullYear()) {
                    return (d.getMonth() + 1) + '月' + d.getDate() + '日 ' + hhmm + ' 重置';
                  }
                  return d.getFullYear() + '年' + (d.getMonth() + 1) + '月' + d.getDate() + '日 ' + hhmm + ' 重置';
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
                          planLabel: shortPlan ? (shortPlan + ' · 每日') : '每日上限',
                          planValue: '已使用 ' + dailyPct + '%',
                          planSubtext: formatHarkReset(meters.dailyResetsAt),
                          planUsedPercent: dailyPct,
                          extraLabel: hasMonthly ? '每月上限' : null,
                          extraValue: hasMonthly ? ('已使用 ' + monthlyPct + '%') : null,
                          extraSubtext: hasMonthly ? formatHarkReset(meters.poolResetsAt) : null,
                          extraUsedPercent: monthlyPct
                        };
                      }
                      return {
                        planLabel: shortPlan ? (shortPlan + ' · 每月') : '每月上限',
                        planValue: '已使用 ' + monthlyPct + '%',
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
                  const planName = u.plan_name || u.planName || u.plan || node.plan_name || node.planName || node.plan || (typeof node.tier === 'string' ? node.tier : null) || (typeof u.name === 'string' ? u.name : null) || 'Hark 额度';
                  if (typeof rem === 'number' || typeof used === 'number') {
                    let usedPct = null;
                    let planVal = '';
                    if (typeof tot === 'number' && tot > 0) {
                      const actualUsed = typeof used === 'number' ? used : (tot - (typeof rem === 'number' ? rem : 0));
                      usedPct = Math.max(0, Math.min(100, Math.round((actualUsed / tot) * 100)));
                      planVal = '已使用 ' + usedPct + '%';
                    } else if (typeof rem === 'number') {
                      planVal = '剩余 ' + rem;
                    }
                    const resetsAt = u.resets_at ?? u.resetsAt;
                    return {
                      planLabel: String(planName),
                      planValue: planVal,
                      planSubtext: resetsAt ? ('将在 ' + new Date(resetsAt).toLocaleDateString() + ' 重置') : (u.period ? ('周期: ' + u.period) : null),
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
                    || (subType === 'PAID' ? '订阅版' : subType === 'COMPLIMENTARY' ? '赠送版' : subType === 'FREE' ? '免费版' : '基础额度');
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
                    || (u.state === 'UNLIMITED' ? '无限额度'
                      : planUsedPercent !== null ? ('已使用 ' + planUsedPercent + '%')
                      : qStatus === 'DEPLETED' ? '已用尽'
                      : qStatus === 'LOW' ? '额度偏低'
                      : '额度充足');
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
                        planSubtext = '将在 ' + (d.getMonth() + 1) + '月' + d.getDate() + '日重置';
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
                      || '额外的使用额度';
                    if (typeof topupTot === 'number' && topupTot > 0 && typeof topupBal === 'number') {
                      extraUsedPercent = Math.max(0, Math.min(100, Math.round(((topupTot - topupBal) / topupTot) * 100)));
                    }
                    extraValue = topupVal || (extraUsedPercent !== null ? ('已使用 ' + extraUsedPercent + '%') : null);
                    extraSubtext = '从不过期';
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
                      setQuota('剩余 ' + remCredits + '/' + total, pct);
                    } else {
                      setQuota('剩余额度 ' + remCredits, null);
                    }
                  }
                  if (node.code === 'out_of_credits' || node.error === 'rate_limit_exceeded') {
                    setQuota('额度已用尽', 0);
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
                    const UPLOAD_PATH_RE = /\/(?:fs\/|upload|files\/|attachments?\/|media\/|presign|blob)/i;
                    const isBinaryReqBody = (body) => {
                      if (!body) return false;
                      try {
                        if (typeof FormData !== 'undefined' && body instanceof FormData) return true;
                        if (typeof Blob !== 'undefined' && body instanceof Blob) return true;
                        if (body instanceof ArrayBuffer || ArrayBuffer.isView(body)) return true;
                        if (typeof ReadableStream !== 'undefined' && body instanceof ReadableStream) return true;
                      } catch (_) {}
                      return false;
                    };
                    window.fetch = function(...args) {
                      const reqUrl = typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url) || '';
                      const reqInit = args[1];
                      const reqMethod = String((reqInit && reqInit.method) || (args[0] && args[0].method) || 'GET').toUpperCase();
                      const isUploadReq = reqMethod === 'PUT' || isBinaryReqBody(reqInit && reqInit.body);
                      const p = origFetch.apply(this, args);
                      p.then((res) => {
                        try {
                          let reqPath = '';
                          try {
                            const parsedUrl = new URL(reqUrl || '', location.origin);
                            if (parsedUrl.origin === location.origin || parsedUrl.hostname === 'api.manus.im') {
                              reqPath = parsedUrl.pathname;
                            }
                          } catch (_) {}
                          const ct = (res.headers && res.headers.get('content-type')) || '';
                          const contentLen = parseInt((res.headers && res.headers.get('content-length')) || '0', 10) || 0;
                          const skipBodyClone = !reqPath || isUploadReq || res.bodyUsed || contentLen > 1048576 || UPLOAD_PATH_RE.test(reqPath);
                          if (!skipBodyClone && !ct.includes('event-stream') && !ct.includes('ndjson') && !ct.includes('stream') && (ct.includes('json') || ct.includes('text'))) {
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
                  const skipWsHook = ['muse.ai', 'museai.com', 'metaaivm.com', 'ecto1usercontent.com', 'metaaiusercontent.com', 'meta-agents-apps.workers.dev', 'd2wd4rtwmj1kpu.cloudfront.net', 'hatch.ai', 'meta.ai', 'meta.com', 'hark.com', 'hark.ai', 'e2b.dev', 'e2b.app', 'daytona.io', 'browserbase.com', 'livekit.cloud', 'novnc.com'].some((d) => initHost === d || initHost.endsWith('.' + d));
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
              } catch (_) {}
            })();
        """

        private const val ANDROID_DOWNLOAD_BRIDGE_NAME = "__maamAndroidDownload"
        private const val MAX_BLOB_DOWNLOAD_BYTES = 256L * 1024L * 1024L
        private const val BLOB_DOWNLOAD_INIT_SCRIPT = """
            (() => {
              try {
                if (window.__maamBlobDownloads) return;
                const objectUrls = new Map();
                const downloads = new Map();
                const recent = new Map();
                window.__maamObjectUrls = objectUrls;
                window.__maamBlobDownloads = downloads;
                const dlHost = (location.hostname || '').toLowerCase();
                const skipObjectUrlHook = (window !== window.top) || ['muse.ai', 'museai.com', 'hatch.ai', 'meta.ai', 'metaaiusercontent.com', 'ecto1usercontent.com', 'metaaivm.com', 'novnc.com', 'livekit.cloud', 'browserbase.com', 'e2b.dev', 'e2b.app', 'daytona.io'].some((d) => dlHost === d || dlHost.endsWith('.' + d));
                if (!skipObjectUrlHook) {
                  const createObjectURL = URL.createObjectURL.bind(URL);
                  const revokeObjectURL = URL.revokeObjectURL.bind(URL);
                  URL.createObjectURL = (object) => {
                    const url = createObjectURL(object);
                    if (object instanceof Blob && object.size <= 67108864) {
                      if (objectUrls.size >= 32) {
                        const oldest = objectUrls.keys().next().value;
                        if (oldest) objectUrls.delete(oldest);
                      }
                      objectUrls.set(url, object);
                    }
                    return url;
                  };
                  URL.revokeObjectURL = (url) => {
                    const key = String(url);
                    if (objectUrls.has(key)) {
                      setTimeout(() => {
                        objectUrls.delete(key);
                        try { revokeObjectURL(key); } catch (_) {}
                      }, 15000);
                      return;
                    }
                    return revokeObjectURL(url);
                  };
                }
                const shouldSkipDuplicate = (key) => {
                  const now = Date.now();
                  const prev = recent.get(key) || 0;
                  if (now - prev < 1500) return true;
                  recent.set(key, now);
                  setTimeout(() => {
                    if (recent.get(key) === now) recent.delete(key);
                  }, 2000);
                  return false;
                };
                const streamBlobToBridge = (blobUrl, hintName, blobHint) => {
                  const bridge = window.$ANDROID_DOWNLOAD_BRIDGE_NAME;
                  if (!bridge || typeof bridge.beginDirectBlobDownload !== 'function') return false;
                  const token = 'dl_' + Date.now() + '_' + Math.random().toString(36).slice(2);
                  (async () => {
                    try {
                      let blob = blobHint || objectUrls.get(blobUrl);
                      if (!blob) {
                        const res = await fetch(blobUrl);
                        if (!res.ok) throw new Error('HTTP ' + res.status);
                        blob = await res.blob();
                      }
                      if (blob.size > $MAX_BLOB_DOWNLOAD_BYTES) {
                        throw new Error('File exceeds 256MB limit');
                      }
                      bridge.beginDirectBlobDownload(token, hintName || '', blob.type || '');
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
                      bridge.finishBlobDownload(token, false);
                    } catch (e) {
                      try {
                        bridge.failBlobDownload(token, (e && e.message) ? String(e.message) : 'Failed to read blob', false);
                      } catch (_) {}
                    }
                  })();
                  return true;
                };
                const handleAnchorDownload = (link) => {
                  const url = link?.href;
                  if (!url) return false;
                  const hasDownloadAttr = link.hasAttribute('download');
                  const isBlob = url.startsWith('blob:');
                  const isData = url.startsWith('data:');
                  if (!hasDownloadAttr && !isBlob && !isData) return false;
                  const name = link.download || '';
                  if (isBlob) {
                    const expiresAt = Date.now() + 15000;
                    downloads.set(url, { name, blob: objectUrls.get(url), expiresAt });
                    setTimeout(() => {
                      if (downloads.get(url)?.expiresAt === expiresAt) downloads.delete(url);
                    }, 15000);
                    if (shouldSkipDuplicate(url)) return true;
                    return streamBlobToBridge(url, name, objectUrls.get(url));
                  }
                  if (isData || url.startsWith('https://') || url.startsWith('http://')) {
                    const bridge = window.$ANDROID_DOWNLOAD_BRIDGE_NAME;
                    if (!bridge || typeof bridge.requestDirectDownload !== 'function') return false;
                    if (shouldSkipDuplicate(url)) return true;
                    bridge.requestDirectDownload(url, name);
                    return true;
                  }
                  return false;
                };
                const click = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function () {
                  if (handleAnchorDownload(this)) return;
                  return click.call(this);
                };
                document.addEventListener('click', (event) => {
                  const path = typeof event.composedPath === 'function' ? event.composedPath() : null;
                  let link = path ? path.find((el) => el instanceof HTMLAnchorElement && el.hasAttribute('href')) : null;
                  if (!link) link = event.target?.closest?.('a[href]');
                  if (link instanceof HTMLAnchorElement && handleAnchorDownload(link)) {
                    event.preventDefault();
                    event.stopPropagation();
                  }
                }, true);
              } catch (_) {}
            })();
        """

        private val DOWNLOAD_HINT_EXTENSIONS = setOf(
            "pdf", "zip", "rar", "7z", "tar", "gz", "tgz",
            "png", "jpg", "jpeg", "gif", "webp", "svg", "bmp", "ico",
            "mp4", "mov", "webm", "mkv", "avi", "mp3", "wav", "m4a", "ogg", "flac",
            "csv", "tsv", "json", "txt", "md", "xml", "yaml", "yml",
            "doc", "docx", "xls", "xlsx", "ppt", "pptx", "apk",
        )

        private fun sanitizeAndroidUserAgent(raw: String): String {
            return raw
                .replace("; wv)", ")")
                .replace(Regex("""Version/\d+(?:\.\d+)*\s+"""), "")
        }

        private fun buildDesktopUserAgent(raw: String): String {
            val ver = Regex("""Chrome/(\d+(?:\.\d+)*)""").find(raw)?.groupValues?.get(1) ?: "131.0.0.0"
            return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$ver Safari/537.36"
        }

        private const val DESKTOP_MODE_PREF_KEY = "webview_desktop_mode"
        private const val DESKTOP_VIEWPORT_SCRIPT = """
            (() => {
              try {
                const screenW = Math.min(window.screen && window.screen.width ? window.screen.width : 390, window.outerWidth || 390) || 390;
                const scale = Math.min(1, Math.max(0.25, +(screenW / 1280).toFixed(4)));
                const content = 'width=1280, initial-scale=' + scale + ', minimum-scale=0.25, maximum-scale=3.0, user-scalable=yes';
                let meta = document.querySelector('meta[name="viewport"]');
                if (!meta) {
                  meta = document.createElement('meta');
                  meta.setAttribute('name', 'viewport');
                  (document.head || document.documentElement).appendChild(meta);
                }
                if (meta.getAttribute('content') !== content) {
                  meta.setAttribute('content', content);
                }
              } catch (_) {}
            })();
        """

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
            val base = if (cleaned.isEmpty()) "download_${System.currentTimeMillis()}" else cleaned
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
            if (trimmed.isNotEmpty() && trimmed != "application/octet-stream") {
                return trimmed
            }
            val ext = filename.substringAfterLast('.', "").lowercase()
            if (ext.isNotEmpty()) {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
            }
            return trimmed.ifEmpty { "application/octet-stream" }
        }

        private fun shouldInterceptUrlAsDownload(uri: Uri?, checkExtension: Boolean): Boolean {
            if (uri == null) return false
            val scheme = uri.scheme?.lowercase().orEmpty()
            if (scheme == "data") return true
            if (scheme != "https" && scheme != "http") return false
            val queryNames = runCatching { uri.queryParameterNames }.getOrDefault(emptySet())
            if (queryNames.any {
                    it.equals("response-content-disposition", ignoreCase = true) ||
                        it.equals("content-disposition", ignoreCase = true) ||
                        it.equals("rscd", ignoreCase = true) ||
                        it.equals("download", ignoreCase = true) ||
                        it.equals("media_grant", ignoreCase = true) ||
                        it.equals("x-amz-signature", ignoreCase = true)
                }
            ) {
                return true
            }
            val pathLower = uri.path.orEmpty().lowercase()
            if (pathLower.contains("/media/raw/") || pathLower.contains("/fs/raw/")) {
                return true
            }
            val disp = runCatching { uri.getQueryParameter("response-content-disposition") }.getOrNull().orEmpty()
            if (disp.contains("attachment", ignoreCase = true)) {
                return true
            }
            if (checkExtension) {
                val lastSeg = uri.lastPathSegment.orEmpty().lowercase()
                val ext = lastSeg.substringAfterLast('.', "")
                if (ext in DOWNLOAD_HINT_EXTENSIONS) {
                    return true
                }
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

        private const val IDENTITY_PROBE_SCRIPT = QUOTA_HOOK_INIT_SCRIPT + BLOB_DOWNLOAD_INIT_SCRIPT + """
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
                if (host === 'cue.im' || host.endsWith('.cue.im')) {
                  const hasCueTok = /(?:^|;\s*)(?:cue_session_id|session_id)=[^;]+/.test(document.cookie || '');
                  if (path === '/' || path === '') {
                    if (!hasCueTok) {
                      location.replace('/login?from=desktop&type=signIn&desktopAgents=1&redirectUrl=' + encodeURIComponent('https://cue.im/login-success?desktopAgents=1&agentsScheme=cue'));
                      return makeLoggedOut();
                    }
                    location.replace('/login-success?desktopAgents=1&agentsScheme=cue');
                    return makeLoading();
                  }
                }
                if (/^\/(login|signin|signup|auth|sso|verify-phone)(?:\/|$)/.test(path)) {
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
                let qText = isCustom ? '' : '正在同步额度…';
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
                      return s ? (s.endsWith('重置') ? s : (s + ' 重置')) : null;
                    };
                    dObj = dPct !== null
                      ? {
                          planLabel: '每日上限',
                          planValue: '已使用 ' + dPct + '%',
                          planSubtext: fmtDomReset(mDailyReset),
                          planUsedPercent: dPct,
                          extraLabel: mPct !== null ? '每月上限' : null,
                          extraValue: mPct !== null ? ('已使用 ' + mPct + '%') : null,
                          extraSubtext: mPct !== null ? fmtDomReset(mMonthlyReset) : null,
                          extraUsedPercent: mPct
                        }
                      : {
                          planLabel: '每月上限',
                          planValue: '已使用 ' + mPct + '%',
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
                          planLabel: 'Hark 用量',
                          planValue: '已使用 ' + pct + '%',
                          planSubtext: '当前 ' + cur + ' / ' + max,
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
        AccountSessionLanguage.init(this)
        runCatching { enableEdgeToEdge() }
        super.onCreate(savedInstanceState)
        AccountSessionCoordinator.attachActivity(this)
        // 聊天页存在期间启动后台保活前台服务（引用计数，onDestroy 时 release）。
        KeepAliveService.acquire(this)
        desktopModeEnabled = applicationContext
            .getSharedPreferences("maam_ui_prefs", Context.MODE_PRIVATE)
            .getBoolean(DESKTOP_MODE_PREF_KEY, false)
        buildNativeHierarchy()
        val dark = isDarkUi()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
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
                    // 旁聊天/其他界面：网页内还有历史记录时，先在网页内返回到主聊天界面，
                    // 只有回到入口页（无历史可退）才走下面的二次返回确认。
                    val wv = mainWebView
                    if (wv != null && wv.canGoBack()) {
                        wv.goBack()
                        return
                    }
                    // 确认框已弹出时再按一次返回 = 确认返回。
                    if (exitConfirmDialog?.isShowing == true) {
                        exitConfirmDialog?.dismiss()
                        exitConfirmDialog = null
                        returnToAccountList()
                        return
                    }
                    showExitConfirmDialog()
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
        maybeRequestNotificationPermission()
    }

    /**
     * Android 13+ 前台服务通知需要 POST_NOTIFICATIONS 运行时权限才可见
     * （服务本身照样能跑）。只请求一次，用户拒绝后不再反复弹。
     */
    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val prefs = getSharedPreferences("maam_keepalive_prefs", Context.MODE_PRIVATE)
        if (prefs.getBoolean("notification_permission_asked", false)) return
        prefs.edit().putBoolean("notification_permission_asked", true).apply()
        runCatching {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        AccountSessionCoordinator.attachActivity(this)
        val latest = AccountSessionCoordinator.currentActiveSpec() ?: return
        if (currentSpec?.switchSeq != latest.switchSeq || currentSpec?.viewInstanceId != latest.viewInstanceId) {
            bindSessionSpec(latest)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.remove("android:viewHierarchyState")
    }

    override fun onResume() {
        super.onResume()
        val spec = currentSpec
        // 回前台时确保进程级代理覆盖指向当前 spec 的代理：owner 不是自己
        // （被别的页面接管/清除过）或 URL 变了（切账号、sing-box 换端口后
        // spec 更新）才重新应用；URL 没变时不重复 setProxyOverride，
        // 避免无谓扰动已有连接、更不能引起页面重载。
        if (spec != null && !spec.proxyUrl.isNullOrBlank() &&
            (proxyOwner?.get() !== this ||
                lastAppliedProxyUrl != spec.proxyUrl.trim().trimEnd('/'))
        ) {
            applyAndroidProxyIfNeeded(spec) {}
        }
        mainWebView?.onResume()
        popupWebView?.onResume()
        if (mainInputEnabled) spec?.let(::startIdentityProbeLoop)
    }

    override fun onPause() {
        snapshotLegacyVaultIfNeeded(currentSpec, mainWebView?.url)
        stopIdentityProbeLoop()
        // 不再暂停 WebView：配合 KeepAliveService 前台服务，切后台后聊天页
        // 的 JS 定时器与连接保持运行，回来不用重新加载。
        super.onPause()
    }

    override fun onDestroy() {
        val spec = currentSpec
        cancelSwitchBallIdle()
        exitConfirmDialog?.dismiss()
        exitConfirmDialog = null
        switchDialog?.dismiss()
        switchDialog = null
        switchListContainer = null
        cancelDownloadBannerTimer()
        cancelPendingWebPermissionRequest()
        releaseSessionViews()
        clearAndroidProxyOverride()
        downloadExecutor.shutdownNow()
        probeExecutor.shutdownNow()
        AccountSessionCoordinator.detachActivity(this)
        // 与 onCreate 的 acquire 配对；引用计数归零才真正停保活服务。
        KeepAliveService.release(this)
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

    // 从当前主题解析颜色（浅色/深色弹窗都可读），解析不到用兜底色。
    private fun resolveThemeColor(attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attr, tv, true)) {
            if (tv.resourceId != 0) {
                runCatching { ContextCompat.getColor(this, tv.resourceId) }.getOrDefault(fallback)
            } else {
                tv.data
            }
        } else {
            fallback
        }
    }

    private fun isDarkUi(): Boolean {
        val prefs = applicationContext.getSharedPreferences("maam_ui_prefs", Context.MODE_PRIVATE)
        return if (prefs.contains("effective_dark")) {
            prefs.getBoolean("effective_dark", false)
        } else {
            (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
    }

    private fun buildNativeHierarchy() {
        val dark = isDarkUi()
        val rootBg = Color.parseColor(if (dark) "#0F141F" else "#F7F7F7")
        val topBarBg = Color.parseColor(if (dark) "#151B28" else "#EDEDED")
        val titleColor = Color.parseColor(if (dark) "#F1F5F9" else "#191919")
        val btnTextColor = Color.parseColor(if (dark) "#E2E8F0" else "#191919")
        val popupBg = Color.parseColor(if (dark) "#0F141F" else "#FFFFFF")
        val popupHeaderBg = Color.parseColor(if (dark) "#151B28" else "#F2F5FA")
        val primaryTextColor = Color.parseColor(if (dark) "#F1F5F9" else "#111827")
        val bannerBg = Color.parseColor(if (dark) "#182133" else "#FFFFFF")
        val bannerStroke = Color.parseColor(if (dark) "#334155" else "#CBD5E1")

        val root = FrameLayout(this).apply {
            setBackgroundColor(rootBg)
            rootLayout = this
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

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(topBarBg)
            setPadding(dp(10), dp(6), dp(12), dp(6))
            minimumHeight = dp(52)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        backBtn = Button(this).apply {
            textSize = 13f
            isAllCaps = false
            setTextColor(btnTextColor)
            if (dark) {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1E293B"))
                    cornerRadius = dp(8).toFloat()
                }
            }
            setOnClickListener {
                if (popupWebView != null) {
                    destroyPopupWebView()
                } else {
                    returnToAccountList()
                }
            }
        }

        headerTitleView = TextView(this).apply {
            setTextColor(titleColor)
            textSize = 15f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }

        refreshBtn = Button(this).apply {
            textSize = 13f
            isAllCaps = false
            setTextColor(btnTextColor)
            if (dark) {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1E293B"))
                    cornerRadius = dp(8).toFloat()
                }
            }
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

        desktopModeBtn = Button(this).apply {
            textSize = 12f
            isAllCaps = false
            setTextColor(btnTextColor)
            if (dark) {
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1E293B"))
                    cornerRadius = dp(8).toFloat()
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                desktopModeEnabled = !desktopModeEnabled
                applicationContext
                    .getSharedPreferences("maam_ui_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(DESKTOP_MODE_PREF_KEY, desktopModeEnabled)
                    .apply()
                updateDesktopModeButtonLabel()
                applyUserAgentMode(mainWebView)
                applyUserAgentMode(popupWebView)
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

        topBar.addView(backBtn)
        topBar.addView(headerTitleView)
        topBar.addView(desktopModeBtn)
        topBar.addView(refreshBtn)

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
        // 顶栏已移除（2026-12-23 用户要求：不要「← 账号 / 标题 / 刷新」那一栏，
        // 网页占满全屏；返回账号列表改用系统返回键，见 onBackPressedDispatcher）。
        // topBar/backBtn/headerTitleView/refreshBtn 仍创建但不再挂到界面上，
        // 其它引用它们的地方（bindSessionSpec 设置文案等）不受影响。
        column.addView(contentFrame)

        popupOverlayRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setBackgroundColor(popupBg)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val popupHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(popupHeaderBg)
            setPadding(dp(12), dp(6), dp(10), dp(6))
            minimumHeight = dp(48)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        popupDomainLabel = TextView(this).apply {
            text = ""
            setTextColor(primaryTextColor)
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
            setTextColor(btnTextColor)
            setOnClickListener {
                destroyPopupWebView()
            }
        }

        popupHeader.addView(popupDomainLabel)
        popupHeader.addView(closePopupBtn)

        val popupContentFrame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        popupWebContainer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        popupLoadingView = ProgressBar(this).apply {
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                dp(36),
                dp(36),
                Gravity.CENTER,
            )
        }

        popupContentFrame.addView(popupWebContainer)
        popupContentFrame.addView(popupLoadingView)

        popupOverlayRoot.addView(popupHeader)
        popupOverlayRoot.addView(popupContentFrame)

        downloadBannerRoot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(8), dp(8), dp(8))
            elevation = dp(6).toFloat()
            background = GradientDrawable().apply {
                setColor(bannerBg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), bannerStroke)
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
            setTextColor(primaryTextColor)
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

        // 悬浮球：聊天页内切换最近账号。只在聊天页内悬浮，不用系统悬浮窗权限。
        // 层级在网页/下载横幅之上、全屏容器之下——全屏视频时被全屏层盖住，
        // 登录弹窗显示时手动隐藏（见 popup onPageCommitVisible / destroyPopupWebView）。
        switchBall = TextView(this).apply {
            text = "⇄"
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            elevation = dp(6).toFloat()
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                // 背景 alpha 约 0.55（原 #B3 约 0.70），描边同步调淡。
                setColor(Color.parseColor("#8C1F2937"))
                setStroke(dp(1), Color.parseColor("#4DFFFFFF"))
            }
            layoutParams = FrameLayout.LayoutParams(
                dp(SWITCH_BALL_SIZE_DP),
                dp(SWITCH_BALL_SIZE_DP),
                Gravity.TOP or Gravity.START,
            )
            contentDescription = AccountSessionLanguage.text("切换账号", "Switch account")
        }
        setupSwitchBallTouch()

        root.addView(column)
        root.addView(popupOverlayRoot)
        root.addView(downloadBannerRoot)
        root.addView(switchBall)
        root.addView(fullscreenContainer)
        // 首次布局后把悬浮球放到保存的位置（或默认右侧中部偏下），
        // 之后每次尺寸变化（旋转/键盘）都把位置钳回可见范围。
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            clampSwitchBallPosition()
        }
        root.post { restoreSwitchBallPosition() }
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
            // 顶栏移除后网页顶到屏幕最上方，会被状态栏盖住：顶部留出状态栏高度。
            contentFrame.setPadding(sysBars.left, sysBars.top, sysBars.right, bottomInset)
            popupContentFrame.setPadding(sysBars.left, 0, sysBars.right, bottomInset)
            val lp = downloadBannerRoot.layoutParams as FrameLayout.LayoutParams
            lp.setMargins(sysBars.left + dp(10), 0, sysBars.right + dp(10), bottomInset + dp(10))
            downloadBannerRoot.layoutParams = lp
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
    }

    private fun switchBallPrefs() =
        getSharedPreferences("maam_switch_ball_prefs", Context.MODE_PRIVATE)

    private fun moveSwitchBall(x: Int, y: Int) {
        val lp = switchBall.layoutParams as FrameLayout.LayoutParams
        if (lp.leftMargin == x && lp.topMargin == y) return
        lp.leftMargin = x
        lp.topMargin = y
        switchBall.layoutParams = lp
    }

    private fun restoreSwitchBallPosition() {
        if (!::rootLayout.isInitialized || rootLayout.width == 0 || rootLayout.height == 0) {
            rootLayout.post { restoreSwitchBallPosition() }
            return
        }
        val prefs = switchBallPrefs()
        val size = dp(SWITCH_BALL_SIZE_DP)
        val x = if (prefs.contains("x")) {
            prefs.getInt("x", 0)
        } else {
            rootLayout.width - size - dp(8)
        }
        val y = if (prefs.contains("y")) {
            prefs.getInt("y", 0)
        } else {
            (rootLayout.height * 0.62f).toInt()
        }
        moveSwitchBall(
            x.coerceIn(0, maxOf(0, rootLayout.width - size)),
            y.coerceIn(0, maxOf(0, rootLayout.height - size)),
        )
        scheduleSwitchBallIdle()
    }

    private fun clampSwitchBallPosition() {
        if (!::switchBall.isInitialized || !::rootLayout.isInitialized) return
        if (rootLayout.width == 0 || rootLayout.height == 0) return
        val lp = switchBall.layoutParams as? FrameLayout.LayoutParams ?: return
        val size = dp(SWITCH_BALL_SIZE_DP)
        moveSwitchBall(
            lp.leftMargin.coerceIn(0, maxOf(0, rootLayout.width - size)),
            lp.topMargin.coerceIn(0, maxOf(0, rootLayout.height - size)),
        )
        // 旋转/键盘导致尺寸变化时，隐藏偏移按新宽度重算（不播动画）。
        if (switchBallHidden) applySwitchBallHiddenOffset(animate = false)
    }

    // 无操作约 3 秒后贴边隐藏，只露约 1/3 并变淡；触摸/拖动/切账号/
    // 弹窗关闭等交互都会经 wakeSwitchBall 或 scheduleSwitchBallIdle 重置计时。
    private fun scheduleSwitchBallIdle() {
        if (!::switchBall.isInitialized) return
        uiHandler.removeCallbacks(switchBallIdleRunnable)
        uiHandler.postDelayed(switchBallIdleRunnable, SWITCH_BALL_IDLE_HIDE_MS)
    }

    private fun cancelSwitchBallIdle() {
        uiHandler.removeCallbacks(switchBallIdleRunnable)
    }

    private fun hideSwitchBallToEdge() {
        if (!::switchBall.isInitialized || !::rootLayout.isInitialized) return
        if (switchBall.visibility != View.VISIBLE || rootLayout.width == 0) return
        switchBallHidden = true
        applySwitchBallHiddenOffset(animate = true)
    }

    private fun applySwitchBallHiddenOffset(animate: Boolean) {
        val lp = switchBall.layoutParams as? FrameLayout.LayoutParams ?: return
        val size = dp(SWITCH_BALL_SIZE_DP)
        val exposed = size / 3
        val centerX = lp.leftMargin + size / 2
        val targetTx = if (centerX < rootLayout.width / 2) {
            (exposed - (lp.leftMargin + size)).toFloat()
        } else {
            ((rootLayout.width - exposed) - lp.leftMargin).toFloat()
        }
        if (animate) {
            switchBall.animate()
                .translationX(targetTx)
                .alpha(SWITCH_BALL_HIDDEN_ALPHA)
                .setDuration(250)
                .start()
        } else {
            switchBall.animate().cancel()
            switchBall.translationX = targetTx
            switchBall.alpha = SWITCH_BALL_HIDDEN_ALPHA
        }
    }

    // 恢复完整显示并重置 idle 计时。隐藏状态下第一次点击只恢复、
    // 不弹账号列表，避免误触切换（见 setupSwitchBallTouch）。
    private fun wakeSwitchBall() {
        if (!::switchBall.isInitialized) return
        if (switchBallHidden) {
            switchBallHidden = false
            switchBall.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(200)
                .start()
        }
        scheduleSwitchBallIdle()
    }

    private fun saveSwitchBallPosition() {
        val lp = switchBall.layoutParams as FrameLayout.LayoutParams
        switchBallPrefs().edit()
            .putInt("x", lp.leftMargin)
            .putInt("y", lp.topMargin)
            .apply()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupSwitchBallTouch() {
        var downRawX = 0f
        var downRawY = 0f
        var startMarginX = 0
        var startMarginY = 0
        var dragged = false
        var downWhileHidden = false
        switchBall.setOnTouchListener { _, event ->
            val lp = switchBall.layoutParams as FrameLayout.LayoutParams
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startMarginX = lp.leftMargin
                    startMarginY = lp.topMargin
                    dragged = false
                    downWhileHidden = switchBallHidden
                    // 按下即恢复完整显示；手指按住期间不计时（松手再计），
                    // 避免按住不动超过 3 秒时球在手指下自己滑走。
                    // 隐藏状态下这一次点击只恢复、不弹列表（见 ACTION_UP）。
                    wakeSwitchBall()
                    cancelSwitchBallIdle()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragged && (kotlin.math.abs(dx) > dp(8) || kotlin.math.abs(dy) > dp(8))) {
                        dragged = true
                        // 拖动期间不触发贴边隐藏，并清掉恢复动画的残余偏移，
                        // 避免 translationX 与 margin 叠加导致位置跳变。
                        cancelSwitchBallIdle()
                        switchBall.animate().cancel()
                        switchBall.translationX = 0f
                        switchBall.alpha = 1f
                        switchBallHidden = false
                    }
                    if (dragged) {
                        val size = dp(SWITCH_BALL_SIZE_DP)
                        moveSwitchBall(
                            (startMarginX + dx.toInt())
                                .coerceIn(0, maxOf(0, rootLayout.width - size)),
                            (startMarginY + dy.toInt())
                                .coerceIn(0, maxOf(0, rootLayout.height - size)),
                        )
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragged && event.actionMasked == MotionEvent.ACTION_UP) {
                        if (downWhileHidden) {
                            // 隐藏状态下第一次点击只恢复显示，再点才弹列表。
                            scheduleSwitchBallIdle()
                        } else {
                            showAccountSwitchDialog()
                        }
                    } else if (dragged) {
                        // 松手吸附到左右边缘。
                        val size = dp(SWITCH_BALL_SIZE_DP)
                        val centerX = lp.leftMargin + size / 2
                        val snappedX = if (centerX < rootLayout.width / 2) {
                            dp(8)
                        } else {
                            maxOf(dp(8), rootLayout.width - size - dp(8))
                        }
                        switchBall.animate()
                            .translationX((snappedX - lp.leftMargin).toFloat())
                            .setDuration(150)
                            .withEndAction {
                                switchBall.translationX = 0f
                                moveSwitchBall(snappedX, lp.topMargin)
                                saveSwitchBallPosition()
                                scheduleSwitchBallIdle()
                            }
                            .start()
                    } else {
                        scheduleSwitchBallIdle()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun displayAlias(alias: String, providerId: String, uuid: String): String {
        val clean = alias.trim()
        if (clean.isNotEmpty()) return clean
        val shortUuid = uuid.trim().take(6)
        return if (shortUuid.isNotEmpty()) "$providerId · $shortUuid" else providerId
    }

    private fun updateSwitchBallLabel(spec: AndroidAccountSessionSpec) {
        if (!::switchBall.isInitialized) return
        val alias = displayAlias(spec.alias, spec.providerId, spec.uuid)
        switchBall.text = alias.firstOrNull()?.toString() ?: "⇄"
        // 切账号后恢复完整显示并重置 idle 计时。
        wakeSwitchBall()
    }

    private fun refreshCurrentPage() {
        if (isFinishing || isDestroyed) return
        val target = mainWebView ?: return
        if (target.url.isNullOrBlank()) {
            currentSpec?.let { target.loadUrl(it.entryUrl) }
        } else {
            target.reload()
        }
    }

    // 悬浮球弹窗的账号行数据：Rust 下发的全部 Muse 账号（abnormal 为
    // 账号本身异常），运行中/停止中在渲染时按页面存活现算。
    private data class SwitchRow(
        val providerId: String,
        val uuid: String,
        val alias: String,
        val abnormal: Boolean,
        val isCurrent: Boolean,
        val isAlive: Boolean,
    )

    private fun switchRows(): List<SwitchRow> {
        val current = currentSpec
        val parked = RecentAccountPages.parkedKeys()
        val authoritative = AccountSessionCoordinator.switchAccounts()
        val base = if (authoritative.isNotEmpty()) {
            authoritative
        } else {
            // Rust 清单还没回推（首次打开/通道异常）时先用最近账号兜底渲染，
            // 回推到达后 onSwitchAccountsUpdated 会原地刷新成全部账号。
            AccountSessionCoordinator.recentAccounts().map { recent ->
                AccountSessionCoordinator.SwitchAccountEntry(
                    providerId = recent.providerId,
                    uuid = recent.uuid,
                    alias = recent.alias,
                    abnormal = false,
                )
            }
        }
        val merged = base.toMutableList()
        if (current != null && merged.none {
                it.providerId == current.providerId && it.uuid == current.uuid
            }
        ) {
            // 当前账号不在清单里（已被删除等）：仍显示并标异常，避免弹窗里
            // 找不到自己正在用的账号。
            merged.add(
                0,
                AccountSessionCoordinator.SwitchAccountEntry(
                    providerId = current.providerId,
                    uuid = current.uuid,
                    alias = current.alias,
                    abnormal = authoritative.isNotEmpty(),
                ),
            )
        }
        val recentOrder = AccountSessionCoordinator.recentAccounts()
            .mapIndexed { index, recent -> (recent.providerId to recent.uuid) to index }
            .toMap()
        return merged
            .map { entry ->
                val isCurrent = current != null &&
                    entry.providerId == current.providerId && entry.uuid == current.uuid
                SwitchRow(
                    providerId = entry.providerId,
                    uuid = entry.uuid,
                    alias = entry.alias,
                    abnormal = entry.abnormal,
                    isCurrent = isCurrent,
                    isAlive = isCurrent || parked.contains(entry.providerId to entry.uuid),
                )
            }
            .sortedWith(
                compareBy<SwitchRow> { if (it.isCurrent) 0 else 1 }
                    .thenBy { recentOrder[it.providerId to it.uuid] ?: Int.MAX_VALUE },
            )
    }

    /** Rust 回推全部账号清单后，若弹窗还开着且是同一次请求，原地刷新列表。 */
    fun onSwitchAccountsUpdated(requestId: Long) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val dialog = switchDialog ?: return@runOnUiThread
            if (!dialog.isShowing || requestId != switchDialogRequestId) return@runOnUiThread
            val container = switchListContainer ?: return@runOnUiThread
            rebuildSwitchAccountRows(container)
        }
    }

    private fun rebuildSwitchAccountRows(container: LinearLayout) {
        container.removeAllViews()
        val rows = switchRows()
        if (rows.isEmpty()) {
            container.addView(
                TextView(this).apply {
                    text = AccountSessionLanguage.text(
                        "还没有 Muse 账号，先从账号列表添加一个账号。",
                        "No Muse accounts yet. Add one from the account list first.",
                    )
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setTextColor(
                        resolveThemeColor(android.R.attr.textColorSecondary, Color.GRAY),
                    )
                    setPadding(dp(16), dp(18), dp(16), dp(18))
                },
            )
            return
        }
        rows.forEach { row -> container.addView(buildSwitchAccountRow(row)) }
    }

    private fun buildSwitchAccountRow(row: SwitchRow): View {
        val dark = isDarkUi()
        // 状态判定：异常优先（红），其次页面存活=运行中（绿），否则停止中（灰）。
        val (dotColor, statusText) = when {
            row.abnormal -> Color.rgb(229, 57, 53) to
                AccountSessionLanguage.text("异常", "Error")
            row.isAlive -> Color.rgb(46, 160, 67) to
                AccountSessionLanguage.text("运行中", "Running")
            else -> Color.rgb(158, 158, 158) to
                AccountSessionLanguage.text("停止中", "Stopped")
        }
        val accent = resolveThemeColor(android.R.attr.colorAccent, Color.rgb(0, 137, 123))
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                if (row.isCurrent) {
                    setColor(Color.argb(if (dark) 46 else 30, Color.red(accent), Color.green(accent), Color.blue(accent)))
                    setStroke(dp(1), Color.argb(120, Color.red(accent), Color.green(accent), Color.blue(accent)))
                } else {
                    setColor(if (dark) Color.rgb(27, 36, 54) else Color.rgb(242, 244, 247))
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(dp(16), dp(4), dp(16), dp(4)) }
            // 状态圆点
            addView(
                View(this@AccountWebActivity).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(dotColor)
                    }
                },
                LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                    marginEnd = dp(12)
                },
            )
            // 账号别名（过长省略）
            addView(
                TextView(this@AccountWebActivity).apply {
                    text = displayAlias(row.alias, row.providerId, row.uuid)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    if (row.isCurrent) setTypeface(typeface, Typeface.BOLD)
                    setTextColor(resolveThemeColor(android.R.attr.textColorPrimary, Color.BLACK))
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            // 右侧状态文字（当前账号带「当前」标记）
            addView(
                TextView(this@AccountWebActivity).apply {
                    text = if (row.isCurrent) {
                        AccountSessionLanguage.text("当前 · ", "Current · ") + statusText
                    } else {
                        statusText
                    }
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTextColor(dotColor)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(12).toFloat()
                        setColor(Color.argb(28, Color.red(dotColor), Color.green(dotColor), Color.blue(dotColor)))
                    }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(10) },
            )
            setOnClickListener {
                switchDialog?.dismiss()
                if (!row.isCurrent) {
                    AccountSessionCoordinator.emitSwitchAccountRequested(row.providerId, row.uuid)
                }
            }
        }
    }

    private fun showAccountSwitchDialog() {
        if (isFinishing || isDestroyed) return
        // 标题行：左边「切换账号」，右边「⟳ 刷新」按钮（刷新不占列表项）。
        // AlertDialog 默认标题放不了按钮，用自定义标题视图。
        val titleView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(18), dp(12), dp(6))
            addView(
                TextView(this@AccountWebActivity).apply {
                    text = AccountSessionLanguage.text("切换账号", "Switch account")
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(resolveThemeColor(android.R.attr.textColorPrimary, Color.BLACK))
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                Button(this@AccountWebActivity).apply {
                    text = AccountSessionLanguage.text("⟳ 刷新", "⟳ Refresh")
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    isAllCaps = false
                    minWidth = dp(76)
                    minHeight = dp(44)
                    setPadding(dp(14), 0, dp(14), 0)
                    setTextColor(resolveThemeColor(android.R.attr.colorAccent, Color.rgb(0, 137, 123)))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(22).toFloat()
                        setColor(Color.argb(28, 128, 128, 128))
                    }
                    setOnClickListener {
                        switchDialog?.dismiss()
                        refreshCurrentPage()
                    }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        // 账号列表：可滚动、限高，账号再多也不撑满全屏。
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(10))
        }
        val maxListHeight = (resources.displayMetrics.heightPixels * 0.55f).toInt()
        val scrollView = object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(
                    widthMeasureSpec,
                    MeasureSpec.makeMeasureSpec(maxListHeight, MeasureSpec.AT_MOST),
                )
            }
        }.apply {
            isVerticalScrollBarEnabled = false
            addView(
                listContainer,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        rebuildSwitchAccountRows(listContainer)
        val dialog = AlertDialog.Builder(this)
            .setCustomTitle(titleView)
            .setView(scrollView)
            .setNegativeButton(AccountSessionLanguage.text("取消", "Cancel"), null)
            // 弹窗关闭后重置 idle 计时（点刷新/切账号/取消都走这里）。
            .setOnDismissListener {
                if (switchDialog === it) {
                    switchDialog = null
                    switchListContainer = null
                }
                scheduleSwitchBallIdle()
            }
            .show()
        switchDialog = dialog
        switchListContainer = listContainer
        // 弹窗宽度：大屏限宽、小屏留边。
        dialog.window?.setLayout(
            minOf(dp(420), (resources.displayMetrics.widthPixels * 0.92f).toInt()),
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        // 弹窗打开期间不要贴边隐藏，关弹窗时再重新计时。
        cancelSwitchBallIdle()
        // 向 Rust 现拉全部 Muse 账号，回推后原地刷新列表。
        switchDialogRequestId = AccountSessionCoordinator.emitAccountListRequested()
    }

    private fun supportsMultiProfile(): Boolean =
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    // 页面停放只要求多 Profile 隔离（每账号独立 Cookie/存储）。
    // 原先安卓 15+ 禁用、配代理账号不保留的限制已放开：无内置代理的
    // 账号停放时保持联网实时收消息，配内置代理的账号暂停停放防串 IP；
    // 恢复时先切代理覆盖再 onResume。
    private fun supportsPageParking(): Boolean = supportsMultiProfile()

    private fun buildVaultUrls(spec: AndroidAccountSessionSpec): List<String> {
        val urls = ArrayList<String>(1 + spec.allowedHosts.size)
        urls.add(spec.entryUrl)
        for (h in spec.allowedHosts) {
            val clean = h.trim().trimStart('.').lowercase()
            if (clean.isNotEmpty() && !clean.startsWith("*")) {
                urls.add("https://$clean/")
            }
        }
        return urls
    }

    private fun snapshotLegacyVaultIfNeeded(spec: AndroidAccountSessionSpec?, currentUrl: String? = null) {
        if (spec == null || supportsMultiProfile()) return
        val urls = buildVaultUrls(spec)
        val visited = listOfNotNull(currentUrl?.takeIf { it.isNotBlank() })
        LegacyCookieVault.snapshotFromCookieManager(applicationContext, spec.uuid, urls, visited)
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    fun bindSessionSpec(spec: AndroidAccountSessionSpec) {
        val hasMultiProfile = supportsMultiProfile()
        val canPark = supportsPageParking()
        // 先取目标账号的停放页、再停放当前页：轮换 3 个账号时，
        // 若先停放当前页，停放区满员会把正要切过去的那页 LRU 淘汰掉。
        val cached = if (canPark) RecentAccountPages.take(this, spec) else null
        releaseSessionViews(keepPage = canPark)

        currentSpec = spec
        updateSwitchBallLabel(spec)
        activeSessionGeneration.incrementAndGet()
        mainInputEnabled = false
        isConnectorOAuthMain = false
        backBtn.text = AccountSessionLanguage.text("← 账号", "← Accounts")
        updateDesktopModeButtonLabel()
        refreshBtn.text = AccountSessionLanguage.text("刷新", "Refresh")
        closePopupBtn.text = AccountSessionLanguage.text("关闭", "Close")
        downloadOpenBtn.text = AccountSessionLanguage.text("打开", "Open")
        downloadDirBtn.text = AccountSessionLanguage.text("下载目录", "Downloads")
        headerTitleView.text = AccountSessionLanguage.text("正在核验会话…", "Verifying session…")
        loadingView.visibility = View.VISIBLE

        var wv: WebView? = cached
        try {
            val created = wv ?: if (canPark) {
                WebView(MutableContextWrapper(applicationContext))
            } else {
                WebView(this)
            }
            wv = created
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    created.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                }
            }
            if (hasMultiProfile) {
                if (cached == null) WebViewCompat.setProfile(created, spec.uuid)
                val actualProfile = WebViewCompat.getProfile(created).name
                if (actualProfile != spec.uuid) {
                    runCatching { created.destroy() }
                    AccountSessionCoordinator.emitSessionFailed(
                        spec.switchSeq,
                        spec.viewInstanceId,
                        AccountSessionLanguage.text(
                            "Android WebView Profile 核对不匹配，已阻止加载",
                            "Android WebView profile verification failed",
                        ),
                    )
                    closingFromManager = true
                    finish()
                    return
                }
            }

            (created.context as? MutableContextWrapper)?.baseContext = this
            created.visibility = View.INVISIBLE
            created.isFocusable = false
            created.isFocusableInTouchMode = false
            created.setOnTouchListener { _, _ -> !mainInputEnabled }

            configureAccountWebView(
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
                        runCatching { view.evaluateJavascript(tzScript, null) }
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
                    if (!ownsMainView(view, spec)) {
                        // 后台保持联网的停放页：只放行 allowedHosts 内的
                        // 主框架导航（SPA/登录态刷新），其余一律拦截——
                        // 不处理 OAuth 回调、不开外部浏览器、不触发下载、
                        // 不 emit 事件，避免干扰当前账号。
                        if (!request.isForMainFrame) return false
                        val bgScheme = request.url?.scheme?.lowercase() ?: ""
                        if (bgScheme !in setOf("http", "https", "about")) return true
                        return !AccountSessionCoordinator.hostMatchesAllowed(
                            request.url,
                            spec.allowedHosts,
                        )
                    }
                    if (tryHandleOAuthCallbackUri(spec, request.url)) {
                        return true
                    }
                    val scheme = request.url?.scheme?.lowercase() ?: ""
                    if (scheme !in setOf("http", "https", "about", "blob", "data")) {
                        return true
                    }
                    if (!request.isForMainFrame) {
                        return false
                    }
                    return decideMainFrameOverride(view, spec, request, isPopup = false)
                }

                override fun onPageCommitVisible(view: WebView, url: String) {
                    if (!ownsMainView(view, spec)) return
                    val boundOk = if (supportsMultiProfile()) {
                        runCatching { WebViewCompat.getProfile(view).name }.getOrDefault("") == spec.uuid
                    } else {
                        LegacyCookieVault.activeUuid(applicationContext) == spec.uuid
                    }
                    val uri = Uri.parse(url)
                    val connectorAllowed = spec.providerId == "muse" && isConnectorOAuthMain
                    if (!boundOk ||
                        (!AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts) && !connectorAllowed)
                    ) {
                        AccountSessionCoordinator.emitSessionFailed(
                            spec.switchSeq,
                            spec.viewInstanceId,
                            AccountSessionLanguage.text(
                                "顶层页面来源或资料归属核验未通过，已回退管理页",
                                "Top-level page origin or profile ownership check failed",
                            ),
                        )
                        closeAndFinishFromManager()
                        return
                    }

                    committedAuthority = if (mainLoadFailed) null else uri.encodedAuthority
                    applyDesktopViewportIfEnabled(view)
                    AccountSessionCoordinator.emitPageCommitVisible(spec, url)
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    if (!ownsMainView(view, spec)) return
                    applyDesktopViewportIfEnabled(view)
                    runCatching { view.evaluateJavascript(BLOB_DOWNLOAD_INIT_SCRIPT, null) }
                    snapshotLegacyVaultIfNeeded(spec, url)
                    spec.desktopBridgeScript?.takeIf { it.isNotBlank() }?.let { bridgeJs ->
                        runCatching { view.evaluateJavascript(bridgeJs, null) }
                    }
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
                        runCatching { mainWebContainer.removeView(view) }
                        runCatching { view.destroy() }
                        mainWebView = null
                        AccountSessionCoordinator.emitSessionFailed(
                            spec.switchSeq,
                            spec.viewInstanceId,
                            AccountSessionLanguage.text(
                                "账号页面已被系统回收，请重新打开",
                                "Account page was reclaimed by the system. Please reopen.",
                            ),
                        )
                        closeAndFinishFromManager(keepPage = false)
                    } else {
                        // 后台停放页的渲染进程被回收：从停放区移除，
                        // 下次切过去重新加载，不要恢复出一张死页面。
                        RecentAccountPages.discardParkedView(view)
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
                    if (resultMsg == null || !ownsMainView(view, spec)) {
                        return false
                    }
                    if (popupWebView != null) {
                        destroyPopupWebView()
                    }
                    return createBoundAuthPopup(spec, resultMsg)
                }

                override fun onPermissionRequest(request: PermissionRequest) {
                    // 后台停放页不能弹权限请求、不能覆盖当前会话的待处理请求。
                    if (currentSpec !== spec) {
                        runCatching { request.deny() }
                        return
                    }
                    uiHandler.post { handleWebPermissionRequest(request) }
                }

                override fun onPermissionRequestCanceled(request: PermissionRequest) {
                    if (currentSpec !== spec) return
                    if (pendingWebPermissionRequest === request) {
                        pendingWebPermissionRequest = null
                        pendingWebPermissionAllowedResources = null
                    }
                }

                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    // 后台停放页不能劫持全屏容器。
                    if (currentSpec !== spec) {
                        runCatching { callback?.onCustomViewHidden() }
                        return
                    }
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
                    // 后台停放页不能关掉当前页的全屏。
                    if (currentSpec !== spec) return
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
                    val primaryIntent = runCatching {
                        fileChooserParams?.createIntent()?.apply {
                            if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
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
            val restoredUrl = cached?.url
            val startNavigation = {
                applyAndroidProxyIfNeeded(spec) {
                    if (isDestroyed || isFinishing || !ownsMainView(created, spec)) return@applyAndroidProxyIfNeeded
                    if (restoredUrl == null) {
                        created.loadUrl(spec.entryUrl)
                    } else {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            created.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
                        }
                        created.onResume()
                        spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                            created.evaluateJavascript(tzScript, null)
                        }
                        spec.desktopBridgeScript?.takeIf { it.isNotBlank() }?.let { bridgeJs ->
                            created.evaluateJavascript(bridgeJs, null)
                        }
                        committedAuthority = Uri.parse(restoredUrl).encodedAuthority
                        AccountSessionCoordinator.emitPageCommitVisible(spec, restoredUrl)
                    }
                }
            }
            if (hasMultiProfile) {
                startNavigation()
            } else {
                LegacyCookieVault.switchToProfile(applicationContext, spec.uuid, buildVaultUrls(spec)) {
                    if (!isDestroyed && !isFinishing && ownsMainView(created, spec)) {
                        startNavigation()
                    }
                }
            }
            // 绑定成功后记入最近账号（悬浮球切换列表），LRU 最多 3 个。
            AccountSessionCoordinator.recordRecentAccount(spec)
        } catch (t: Throwable) {
            mainWebView = null
            mainWebContainer.removeAllViews()
            runCatching { wv?.destroy() }
            val detail = t.message ?: t.javaClass.simpleName
            AccountSessionCoordinator.emitSessionFailed(
                spec.switchSeq,
                spec.viewInstanceId,
                AccountSessionLanguage.text(
                    "打开 Android WebView 会话失败: $detail",
                    "Failed to open Android WebView session: $detail",
                ),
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

    private fun applyAndroidProxyIfNeeded(spec: AndroidAccountSessionSpec, onReady: () -> Unit) {
        val cleaned = spec.proxyUrl?.trim()?.trimEnd('/').orEmpty()
        val hasProxySupport = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        if (cleaned.isEmpty() && !hasProxySupport) {
            onReady()
            return
        }
        val executor = java.util.concurrent.Executor { r -> uiHandler.post(r) }
        try {
            if (cleaned.isEmpty()) {
                ProxyController.getInstance().clearProxyOverride(executor) { onReady() }
                proxyOwner = null
                lastAppliedProxyUrl = null
            } else {
                check(hasProxySupport && isSupportedAndroidProxyRule(cleaned))
                val cfg = ProxyConfig.Builder()
                    .addProxyRule(cleaned)
                    .addBypassRule("localhost")
                    .addBypassRule("127.0.0.1")
                    .addBypassRule("[::1]")
                    .addBypassRule("tauri.localhost")
                    .addBypassRule("*.localhost")
                    .build()
                proxyOwner = java.lang.ref.WeakReference(this)
                lastAppliedProxyUrl = cleaned
                ProxyController.getInstance().setProxyOverride(cfg, executor) { onReady() }
            }
        } catch (_: Throwable) {
            AccountSessionCoordinator.emitSessionFailed(
                spec.switchSeq,
                spec.viewInstanceId,
                AccountSessionLanguage.text(
                    "Android WebView 无法应用账号代理",
                    "Android WebView could not apply the account proxy",
                ),
            )
            closeAndFinishFromManager()
        }
    }

    private fun clearAndroidProxyOverride() {
        if (proxyOwner?.get() !== this) return
        proxyOwner = null
        lastAppliedProxyUrl = null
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
        if (popupWebView != null) {
            destroyPopupWebView()
        }
        val mainUri = mainWebView?.url?.let(Uri::parse)
        isMuseCloudPopup = isCloudBrowserProvider(spec.providerId) &&
            AccountSessionCoordinator.hostMatchesAllowed(mainUri, spec.allowedHosts)
        val popup = WebView(this)
        if (supportsMultiProfile()) {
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
        }

        popupCommitted = false
        popupInputEnabled = false
        popup.visibility = View.INVISIBLE
        popup.isFocusable = false
        popup.isFocusableInTouchMode = false
        popup.setOnTouchListener { _, _ -> !popupInputEnabled }

        configureAccountWebView(
            wv = popup,
            spec = spec,
            supportMultipleWindows = true,
            applyInitialSettings = true,
            isPopup = true,
        )

        popup.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                if (tryHandleOAuthCallbackUri(spec, request.url)) {
                    return true
                }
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
                return decideMainFrameOverride(view, spec, request, isPopup = true)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return
                }
                spec.timezoneInitScript?.takeIf { it.isNotBlank() }?.let { tzScript ->
                    view.evaluateJavascript(tzScript, null)
                }
                if (!url.isNullOrBlank() && url != "about:blank") {
                    val uri = Uri.parse(url)
                    if (AccountSessionCoordinator.isGoogleOAuthHost(uri) && !spec.allowedHosts.any { it == "*" }) {
                        destroyPopupWebView()
                        AccountSessionCoordinator.emitExternalAuthUnavailable(
                            spec.switchSeq,
                            spec.viewInstanceId,
                            AccountSessionLanguage.text(
                                "Google OAuth 按政策需使用系统浏览器，请使用邮箱/手机号登录，或在账号设置中通过「导入 Cookie」载入登录态",
                                "Google OAuth requires the system browser. Sign in with email/phone or import cookies in Account Settings.",
                            ),
                            url,
                        )
                        return
                    }
                    val connectorAllowed = spec.providerId == "muse" && isConnectorOAuthPopup
                    val museCloudAllowed = isCloudBrowserProvider(spec.providerId) && isMuseCloudPopup &&
                        uri.scheme.equals("https", ignoreCase = true) && !AccountSessionCoordinator.isGoogleOAuthHost(uri)
                    if (AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts) || connectorAllowed || museCloudAllowed) {
                        popupDomainLabel.text = uri.host?.takeIf { it.isNotBlank() }?.let { "🔒 $it" }
                            ?: AccountSessionLanguage.text("正在加载…", "Loading…")
                        popupLoadingView.visibility = View.VISIBLE
                        unlockPopupInteraction(view, uri.host, committed = false)
                    }
                }
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return
                }
                if (url == "about:blank") {
                    return
                }
                val boundOk = if (supportsMultiProfile()) {
                    runCatching { WebViewCompat.getProfile(view).name }.getOrDefault("") == spec.uuid
                } else {
                    LegacyCookieVault.activeUuid(applicationContext) == spec.uuid
                }
                val uri = Uri.parse(url)
                val connectorAllowed = spec.providerId == "muse" && isConnectorOAuthPopup
                val museCloudAllowed = isCloudBrowserProvider(spec.providerId) && isMuseCloudPopup &&
                    uri.scheme.equals("https", ignoreCase = true) && !AccountSessionCoordinator.isGoogleOAuthHost(uri)
                if (!boundOk ||
                    (!AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts) && !connectorAllowed && !museCloudAllowed)
                ) {
                    destroyPopupWebView()
                    return
                }
                applyDesktopViewportIfEnabled(view)
                unlockPopupInteraction(view, uri.host, committed = true)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (view !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    return
                }
                applyDesktopViewportIfEnabled(view)
                runCatching { view.evaluateJavascript(BLOB_DOWNLOAD_INIT_SCRIPT, null) }
                if (popupCommitted) {
                    popupLoadingView.visibility = View.GONE
                } else if (!url.isNullOrBlank() && url != "about:blank") {
                    val boundOk = if (supportsMultiProfile()) {
                        runCatching { WebViewCompat.getProfile(view).name }.getOrDefault("") == spec.uuid
                    } else {
                        LegacyCookieVault.activeUuid(applicationContext) == spec.uuid
                    }
                    val uri = Uri.parse(url)
                    val connectorAllowed = spec.providerId == "muse" && isConnectorOAuthPopup
                    val museCloudAllowed = isCloudBrowserProvider(spec.providerId) && isMuseCloudPopup &&
                        uri.scheme.equals("https", ignoreCase = true) && !AccountSessionCoordinator.isGoogleOAuthHost(uri)
                    if (boundOk &&
                        (AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts) || connectorAllowed || museCloudAllowed)
                    ) {
                        unlockPopupInteraction(view, uri.host, committed = true)
                    }
                } else if (url == "about:blank") {
                    uiHandler.postDelayed({
                        if (view !== popupWebView || popupCommitted ||
                            !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)
                        ) {
                            return@postDelayed
                        }
                        runCatching {
                            view.evaluateJavascript("Boolean(document.body && document.body.children.length > 0)") { res ->
                                if (view !== popupWebView || popupCommitted ||
                                    !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)
                                ) {
                                    return@evaluateJavascript
                                }
                                if (res == "true") {
                                    unlockPopupInteraction(view, null, committed = true)
                                }
                            }
                        }
                    }, 600L)
                }
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (view === popupWebView && request.isForMainFrame) {
                    popupLoadingView.visibility = View.GONE
                    val isAbortOrUnknown = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                        error.errorCode == WebViewClient.ERROR_UNKNOWN
                    val curUrl = view.url.orEmpty()
                    if (!popupCommitted && !isAbortOrUnknown && !curUrl.startsWith("https://", ignoreCase = true)) {
                        uiHandler.postDelayed({
                            if (view !== popupWebView || popupCommitted ||
                                !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)
                            ) {
                                return@postDelayed
                            }
                            val latestUrl = view.url.orEmpty()
                            if (!latestUrl.startsWith("https://", ignoreCase = true)) {
                                destroyPopupWebView()
                            }
                        }, 400L)
                    }
                }
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse,
            ) {
                if (view === popupWebView && request.isForMainFrame) {
                    popupLoadingView.visibility = View.GONE
                    if (!popupCommitted && popupOverlayRoot.visibility != View.VISIBLE && errorResponse.statusCode >= 400) {
                        destroyPopupWebView()
                    }
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view === popupWebView) destroyPopupWebView()
                return true
            }
        }

        popup.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?,
            ): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val targetPopup = popupWebView ?: return false
                val redirector = WebView(this@AccountWebActivity)
                if (supportsMultiProfile()) {
                    runCatching { WebViewCompat.setProfile(redirector, spec.uuid) }
                }
                var destroyed = false
                val cleanupRunnable = Runnable {
                    if (!destroyed) {
                        destroyed = true
                        runCatching {
                            redirector.stopLoading()
                            redirector.destroy()
                        }
                    }
                }
                val scheduleCleanup = {
                    uiHandler.removeCallbacks(cleanupRunnable)
                    uiHandler.post(cleanupRunnable)
                }
                val forwardIfAllowed = { rawUrl: String ->
                    if (targetPopup === popupWebView &&
                        AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId) &&
                        rawUrl.startsWith("https://", ignoreCase = true)
                    ) {
                        val uri = Uri.parse(rawUrl)
                        val connectorAllowed = spec.providerId == "muse" && isConnectorOAuthPopup
                        val museCloudAllowed = isCloudBrowserProvider(spec.providerId) && isMuseCloudPopup &&
                            !AccountSessionCoordinator.isGoogleOAuthHost(uri)
                        val hostAllowed = AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)
                        if (!AccountSessionCoordinator.isGoogleOAuthHost(uri) &&
                            (hostAllowed || connectorAllowed || museCloudAllowed)
                        ) {
                            targetPopup.loadUrl(rawUrl)
                        }
                    }
                }
                uiHandler.postDelayed(cleanupRunnable, 3000L)
                redirector.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        wv: WebView,
                        request: WebResourceRequest,
                    ): Boolean {
                        val nextUrl = request.url?.toString().orEmpty()
                        forwardIfAllowed(nextUrl)
                        scheduleCleanup()
                        return true
                    }

                    override fun onPageStarted(wv: WebView, url: String?, favicon: Bitmap?) {
                        if (!url.isNullOrBlank() && url != "about:blank") {
                            forwardIfAllowed(url)
                            scheduleCleanup()
                        }
                    }
                }
                transport.webView = redirector
                resultMsg.sendToTarget()
                return true
            }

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
                if (webView !== popupWebView || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
                    filePathCallback.onReceiveValue(null)
                    return true
                }
                cancelPendingFileChooser()
                pendingFilePathCallback = filePathCallback
                val allowMultiple = fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                val primaryIntent = runCatching {
                    fileChooserParams?.createIntent()?.apply {
                        if (allowMultiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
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

        popupWebView = popup
        popupDomainLabel.text = ""
        popupOverlayRoot.visibility = View.INVISIBLE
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
        headerTitleView.text = AccountSessionLanguage.localizeTitle(title)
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
                if (popup != null && (spec.providerId != "muse" || isConnectorOAuthPopup)) {
                    runCatching {
                        popup.evaluateJavascript(probeScript) { raw ->
                            if (identityProbeRunnable !== this || popup !== popupWebView ||
                                !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) return@evaluateJavascript
                            parseProbeOutput(raw)?.let { parsed ->
                                if (parsed.typed.isNotEmpty()) {
                                    capturedIdentityHint = parsed.typed
                                }
                            }
                        }
                    }
                }
                runCatching {
                    mainWebView?.evaluateJavascript(probeScript) { raw ->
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
        releaseSessionViews(keepPage)
        clearAndroidProxyOverride()
        if (!isFinishing) {
            finish()
        }
    }

    private fun showExitConfirmDialog() {
        if (isFinishing || isDestroyed) return
        if (exitConfirmDialog?.isShowing == true) return
        // 无按钮提示框：弹窗期间再按一次返回 = 确认回账户管理页；
        // 点弹窗外面任意处 = 取消，留在聊天页。
        val dialog = AlertDialog.Builder(this)
            .setTitle(AccountSessionLanguage.text("回到账户管理页？", "Return to account list?"))
            .setMessage(AccountSessionLanguage.text("再按一次返回键确认返回，点弹窗外任意处取消。", "Press back again to confirm, or tap outside to stay."))
            .setCancelable(true)
            .setOnCancelListener { exitConfirmDialog = null }
            .show()
        // 注意：Android 13+ 上返回键不再走按键事件，而是走弹窗自己的返回分发器，
        // 系统默认行为是直接取消弹窗（这就是 v0.9.17 第二次按返回只关弹窗的 bug）。
        // 必须在这里拦截：有回调接管时，默认的取消行为不会执行。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            dialog.onBackPressedDispatcher.addCallback(object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    remove()
                    dialog.dismiss()
                    exitConfirmDialog = null
                    returnToAccountList()
                }
            })
        }
        // Android 13 以下返回键走按键事件，用 OnKeyListener 拦截。
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                dialog.dismiss()
                exitConfirmDialog = null
                returnToAccountList()
                true
            } else {
                false
            }
        }
        exitConfirmDialog = dialog
    }

    private fun returnToAccountList() {
        val spec = currentSpec
        closingFromManager = true
        exitConfirmDialog?.dismiss()
        exitConfirmDialog = null
        releaseSessionViews(keepPage = true)
        clearAndroidProxyOverride()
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

    private fun isMuseConnectorOAuthUrl(uri: Uri?): Boolean {
        if (uri == null || !uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        if (host == "accounts.google.com" || host.endsWith(".accounts.google.com")) return false
        val keys = runCatching { uri.queryParameterNames }.getOrNull().orEmpty()
        if ((keys.contains("client_id") && keys.any { it in setOf("redirect_uri", "response_type", "scope", "state") }) ||
            (keys.contains("response_type") && keys.contains("redirect_uri"))
        ) {
            return true
        }
        val path = uri.path?.lowercase() ?: ""
        val oauthPaths = listOf(
            "/oauth", "/authorize", "/consent", "/connect/", "/connectors/", "/mcp/oauth",
            "/sso", "/login/oauth", "/dialog/oauth", "/installations", "/login/device",
            "/sessions/two-factor", "/sessions/verified-device",
        )
        if (oauthPaths.any { path.contains(it) }) return true
        val hasGithubFlowParam = keys.any { it in setOf("state", "setup_action", "installation_id", "return_to") }
        if (host == "github.com" || host.endsWith(".github.com")) {
            if (path == "/login" || path.startsWith("/login/") ||
                path == "/session" || path.startsWith("/sessions/") ||
                path.startsWith("/settings/installations") || path.startsWith("/settings/connections") ||
                (path.startsWith("/apps/") && path.contains("/installations")) ||
                (hasGithubFlowParam && (path.startsWith("/apps/") || path.startsWith("/login")))
            ) {
                return true
            }
        }
        val brokerHosts = listOf(
            "pipedream.com", "composio.dev", "nango.dev", "merge.dev", "paragon.com", "smithery.ai",
            "login.microsoftonline.com", "login.live.com", "auth.atlassian.com", "api.notion.com",
            "accounts.spotify.com", "okta.com", "auth0.com", "duosecurity.com",
            "open.feishu.cn", "open.larksuite.com", "login.dingtalk.com",
        )
        return brokerHosts.any { host == it || host.endsWith(".$it") }
    }

    private fun isCloudBrowserProvider(providerId: String): Boolean =
        providerId == "muse" || providerId == "hark" || providerId == "cue"

    private fun applyDesktopViewportIfEnabled(wv: WebView?) {
        if (!desktopModeEnabled || wv == null) return
        runCatching { wv.evaluateJavascript(DESKTOP_VIEWPORT_SCRIPT, null) }
    }

    private fun updateDesktopModeButtonLabel() {
        if (!::desktopModeBtn.isInitialized) return
        desktopModeBtn.text = if (desktopModeEnabled) {
            AccountSessionLanguage.text("移动", "Mobile")
        } else {
            AccountSessionLanguage.text("桌面", "Desktop")
        }
    }

    private fun applyUserAgentMode(wv: WebView?) {
        if (wv == null) return
        val s = wv.settings
        val cur = s.userAgentString.orEmpty()
        val next = if (desktopModeEnabled) {
            buildDesktopUserAgent(cur)
        } else {
            val base = WebSettings.getDefaultUserAgent(this)
            sanitizeAndroidUserAgent(base)
        }
        if (next != cur) {
            s.userAgentString = next
        }
    }

    private fun unlockPopupInteraction(view: WebView, host: String?, committed: Boolean) {
        // 登录弹窗期间藏起悬浮球，避免挡操作（Muse-only 定制）。
        if (::switchBall.isInitialized) {
            switchBall.visibility = View.GONE
            cancelSwitchBallIdle()
        }
        if (!host.isNullOrBlank()) {
            popupDomainLabel.text = "🔒 $host"
        } else if (committed && popupDomainLabel.text.isNullOrBlank()) {
            popupDomainLabel.text = ""
        }
        popupOverlayRoot.visibility = View.VISIBLE
        view.visibility = View.VISIBLE
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        popupInputEnabled = true
        mainWebView?.isFocusable = false
        mainWebView?.isFocusableInTouchMode = false
        view.requestFocus()
        if (committed) {
            popupCommitted = true
            popupLoadingView.visibility = View.GONE
        }
    }

    private fun destroyPopupWebView() {
        val popup = popupWebView
        popupWebView = null
        popupCommitted = false
        popupInputEnabled = false
        isConnectorOAuthPopup = false
        isMuseCloudPopup = false
        popupLoadingView.visibility = View.GONE
        popupOverlayRoot.visibility = View.GONE
        if (::switchBall.isInitialized) {
            switchBall.visibility = View.VISIBLE
            wakeSwitchBall()
        }
        popupDomainLabel.text = ""
        popupWebContainer.removeAllViews()
        popup?.setDownloadListener(null)
        popup?.removeJavascriptInterface(ANDROID_DOWNLOAD_BRIDGE_NAME)
        popup?.destroy()
        mainWebView?.isFocusable = true
        mainWebView?.isFocusableInTouchMode = true
        mainWebView?.requestFocus()
    }

    private fun releaseSessionViews(keepPage: Boolean = false) {
        val spec = currentSpec
        val view = mainWebView
        snapshotLegacyVaultIfNeeded(spec, view?.url)
        // 配代理的账号也停放：停放页保持暂停不联网，不会串到别的账号的代理；
        // 恢复时 bindSessionSpec 先切代理覆盖、再 onResume。
        val retain = keepPage && supportsPageParking() && mainInputEnabled &&
            popupWebView == null && committedAuthority != null &&
            view?.url?.let(Uri::parse)?.encodedAuthority == committedAuthority
        activeSessionGeneration.incrementAndGet()
        cancelAllBlobTransfers()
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
        view.removeJavascriptInterface("__diehaoDesktop")
        if (retain && spec != null) {
            view.visibility = View.INVISIBLE
            view.clearFocus()
            view.setOnTouchListener(null)
            view.setOnLongClickListener(null)
            if (!spec.proxyUrl.isNullOrBlank()) {
                // 内置代理账号暂停停放（见 RecentAccountPages.park）。
                runCatching { view.stopLoading() }
                view.webChromeClient = null
            }
            // 无内置代理账号保持联网停放：不 stopLoading、不清
            // webChromeClient，页面在后台继续收消息；下载监听与 JS 桥
            // 已在上面移除（桥用的是 currentSpec，后台页不能冒充当前账号），
            // 恢复时 configureAccountWebView 会重新绑定。
            RecentAccountPages.park(view, spec)
        } else {
            runCatching { view.stopLoading() }
            runCatching { view.onPause() }
            runCatching { view.webChromeClient = null }
            runCatching { view.webViewClient = WebViewClient() }
            runCatching { view.destroy() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureAccountWebView(
        wv: WebView,
        spec: AndroidAccountSessionSpec,
        supportMultipleWindows: Boolean,
        applyInitialSettings: Boolean,
        isPopup: Boolean,
    ) {
        runCatching {
            val cm = if (supportsMultiProfile()) {
                WebViewCompat.getProfile(wv).cookieManager
            } else {
                android.webkit.CookieManager.getInstance()
            }
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, true)
        }
        if (!applyInitialSettings) {
            applyUserAgentMode(wv)
        }
        if (applyInitialSettings) {
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                setSupportMultipleWindows(supportMultipleWindows)
                javaScriptCanOpenWindowsAutomatically = true
                allowFileAccess = false
                allowContentAccess = false
                mediaPlaybackRequiresUserGesture = false
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                val nextUa = if (desktopModeEnabled) {
                    buildDesktopUserAgent(userAgentString)
                } else {
                    sanitizeAndroidUserAgent(userAgentString)
                }
                if (nextUa != userAgentString) {
                    userAgentString = nextUa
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
                        ),
                    )
                }
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(wv, BLOB_DOWNLOAD_INIT_SCRIPT, setOf("*"))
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
        if (!isPopup) {
            wv.addJavascriptInterface(desktopBridge, "__diehaoDesktop")
        }
        wv.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            handleDownloadRequest(wv, spec, url, userAgent, contentDisposition, mimeType, isPopup)
        })
        wv.setOnLongClickListener {
            val hit = wv.hitTestResult
            val extra = hit.extra?.trim().orEmpty()
            val isImageHit = (hit.type == WebView.HitTestResult.IMAGE_TYPE ||
                hit.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) &&
                (extra.startsWith("https://", ignoreCase = true) ||
                    extra.startsWith("http://", ignoreCase = true) ||
                    extra.startsWith("data:", ignoreCase = true) ||
                    extra.startsWith("blob:", ignoreCase = true))
            if (!isImageHit || isFinishing || isDestroyed) {
                return@setOnLongClickListener false
            }
            AlertDialog.Builder(this)
                .setItems(arrayOf(AccountSessionLanguage.text("保存图片", "Save image"))) { _, _ ->
                    if (currentSpec !== spec || isFinishing || isDestroyed) return@setItems
                    val ua = runCatching { wv.settings.userAgentString }.getOrNull()
                    handleDownloadRequest(wv, spec, extra, ua, null, null, isPopup)
                }
                .show()
            true
        }
    }

    private fun handleWebPermissionRequest(request: PermissionRequest) {
        val spec = currentSpec
        if (spec == null || isFinishing || isDestroyed) {
            runCatching { request.deny() }
            return
        }
        val originTrusted = AccountSessionCoordinator.hostMatchesAllowed(request.origin, spec.allowedHosts) ||
            (isCloudBrowserProvider(spec.providerId) && isMuseCloudPopup && popupWebView != null &&
                request.origin?.scheme.equals("https", ignoreCase = true) == true &&
                !AccountSessionCoordinator.isGoogleOAuthHost(request.origin))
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

    private fun tryHandleOAuthCallbackUri(spec: AndroidAccountSessionSpec, uri: Uri?): Boolean {
        if (uri == null) return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val resolvedUrl = when (scheme) {
            "cue", "cuedev", "hark-desktop" -> uri.toString().trim()
            "intent" -> runCatching {
                val parsed = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                val target = parsed.dataString?.trim().orEmpty()
                val targetScheme = parsed.data?.scheme?.lowercase() ?: ""
                if (targetScheme in setOf("cue", "cuedev", "hark-desktop")) target else ""
            }.getOrDefault("")
            else -> ""
        }
        if (resolvedUrl.isEmpty()) return false
        AccountSessionCoordinator.emitOAuthCallback(applicationContext, resolvedUrl)
        if (spec.providerId.equals("cue", ignoreCase = true) || spec.providerId.equals("hark", ignoreCase = true)) {
            closeAndFinishFromManager()
        }
        return true
    }

    private fun decideMainFrameOverride(
        view: WebView,
        spec: AndroidAccountSessionSpec,
        request: WebResourceRequest,
        isPopup: Boolean,
    ): Boolean {
        val uri = request.url
        val raw = uri.toString()
        if (isPopup && raw == "about:blank") {
            return false
        }
        if (raw == "about:srcdoc") {
            return false
        }
        if (raw.startsWith("blob:", ignoreCase = true)) {
            if (raw.startsWith("blob:null/", ignoreCase = true)) {
                return false
            }
            val innerUri = runCatching { Uri.parse(raw.substring(5)) }.getOrNull()
            val allowed = AccountSessionCoordinator.hostMatchesAllowed(innerUri, spec.allowedHosts)
            if (allowed) {
                return false
            }
            if (isPopup) {
                destroyPopupWebView()
            }
            return true
        }
        if (AccountSessionCoordinator.isGoogleOAuthHost(uri) && !spec.allowedHosts.any { it == "*" }) {
            if (isPopup) destroyPopupWebView()
            AccountSessionCoordinator.emitExternalAuthUnavailable(
                spec.switchSeq,
                spec.viewInstanceId,
                AccountSessionLanguage.text(
                    "Google OAuth 按政策需使用系统浏览器，请使用邮箱/手机号登录，或在账号设置中通过「导入 Cookie」载入登录态",
                    "Google OAuth requires the system browser. Sign in with email/phone or import cookies in Account Settings.",
                ),
                raw,
            )
            return true
        }
        val allowed = AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts)
        if (allowed && !isPopup) {
            isConnectorOAuthMain = false
        }
        val sourceUrl = if (isPopup && !popupCommitted) mainWebView?.url else view.url
        val sourceAllowed = AccountSessionCoordinator.hostMatchesAllowed(sourceUrl?.let(Uri::parse), spec.allowedHosts)
        if (!allowed && uri.scheme.equals("https", ignoreCase = true)) {
            if (spec.providerId == "muse" &&
                ((isPopup && isConnectorOAuthPopup) || (!isPopup && isConnectorOAuthMain) || isMuseConnectorOAuthUrl(uri))
            ) {
                if (isPopup) isConnectorOAuthPopup = true else isConnectorOAuthMain = true
                return false
            }
            if (isPopup && isCloudBrowserProvider(spec.providerId) &&
                !shouldInterceptUrlAsDownload(uri, checkExtension = request.isRedirect || isPopup) &&
                (isMuseCloudPopup || sourceAllowed)
            ) {
                isMuseCloudPopup = true
                return false
            }
        }
        val isHttpExternal = !allowed && (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true))
        val userInitiatedExternal = isHttpExternal && (request.hasGesture() || isPopup)
        val downloadHint = if (allowed) {
            val schemeLow = uri.scheme?.lowercase().orEmpty()
            val pathLow = uri.path.orEmpty().lowercase()
            val dispParam = runCatching {
                uri.getQueryParameter("response-content-disposition")
                    ?: uri.getQueryParameter("content-disposition")
                    ?: uri.getQueryParameter("rscd")
            }.getOrNull().orEmpty()
            schemeLow == "data" ||
                dispParam.contains("attachment", ignoreCase = true) ||
                pathLow.contains("/media/raw/") ||
                pathLow.contains("/fs/raw/")
        } else {
            shouldInterceptUrlAsDownload(uri, checkExtension = request.isRedirect || isPopup)
        }
        val probeAttachment = !allowed && !downloadHint && uri.scheme.equals("https", ignoreCase = true) &&
            request.method == "GET" && (request.hasGesture() || request.isRedirect || isPopup) &&
            sourceAllowed
        if (downloadHint || probeAttachment) {
            handleDownloadRequest(
                view = view,
                spec = spec,
                url = raw,
                userAgent = view.settings.userAgentString,
                contentDisposition = null,
                mimeType = null,
                isPopup = isPopup,
                probeAttachment = probeAttachment,
                openExternalOnNonAttachment = probeAttachment && userInitiatedExternal,
            )
            return true
        }
        if (userInitiatedExternal) {
            if (isPopup) {
                destroyPopupWebView()
            }
            openExternalBrowserFromPage(raw)
            return true
        }
        if (!allowed && isPopup) {
            destroyPopupWebView()
        }
        return !allowed
    }

    private fun openExternalBrowserFromPage(rawUrl: String) {
        if (isFinishing || isDestroyed) return
        ExternalBrowserLauncher.open(this, rawUrl).onFailure { t ->
            Toast.makeText(
                this,
                t.message ?: AccountSessionLanguage.text("无法调用系统浏览器打开链接", "Failed to open URL in system browser"),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun handleDownloadRequest(
        view: WebView,
        spec: AndroidAccountSessionSpec,
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        isPopup: Boolean,
        probeAttachment: Boolean = false,
        openExternalOnNonAttachment: Boolean = false,
    ) {
        if (url.isNullOrBlank()) return
        if (currentSpec !== spec || !AccountSessionCoordinator.isCurrent(spec.switchSeq, spec.viewInstanceId)) {
            return
        }
        val gen = activeSessionGeneration.get()
        val hiddenPopup = isPopup && !popupCommitted
        when {
            url.startsWith("blob:", ignoreCase = true) -> {
                val defaultName = sanitizeDownloadFilename(
                    parseContentDispositionFilename(contentDisposition),
                    mimeType,
                )
                val source = if (hiddenPopup) mainWebView ?: view else view
                startBlobDownload(source, gen, url, defaultName, mimeType, hiddenPopup && source === view)
            }
            url.startsWith("data:", ignoreCase = true) -> {
                startDataDownload(gen, url, contentDisposition, mimeType)
            }
            url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true) -> {
                val guessed = parseContentDispositionFilename(contentDisposition)
                    ?: runCatching { URLUtil.guessFileName(url, contentDisposition, mimeType) }.getOrNull()
                val initialName = sanitizeDownloadFilename(guessed, mimeType)
                val profileCookies = runCatching {
                    if (supportsMultiProfile()) {
                        WebViewCompat.getProfile(view).cookieManager
                    } else {
                        android.webkit.CookieManager.getInstance()
                    }
                }.getOrNull()
                val refererUrl = view.url?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                    ?: mainWebView?.url
                val effectiveUa = userAgent?.takeIf { it.isNotBlank() } ?: view.settings.userAgentString
                startHttpDownload(
                    sessionGen = gen,
                    spec = spec,
                    rawUrl = url,
                    initialName = initialName,
                    declaredMime = mimeType,
                    userAgent = effectiveUa,
                    refererUrl = refererUrl,
                    profileCookieManager = profileCookies,
                    probeAttachment = probeAttachment,
                    openExternalOnNonAttachment = openExternalOnNonAttachment,
                )
            }
            else -> {
                showDownloadStatus(
                    AccountSessionLanguage.text("暂不支持此下载链接协议", "Unsupported download link protocol"),
                    canOpen = false, showDir = false, isError = true, autoHide = true,
                )
            }
        }
        if (hiddenPopup && (!url.startsWith("blob:", ignoreCase = true) || mainWebView != null)) {
            uiHandler.post {
                if (view === popupWebView && !popupCommitted) destroyPopupWebView()
            }
        }
    }

    private fun resolveJavaNetProxy(proxyUrl: String?): Proxy? {
        val cleaned = proxyUrl?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        return runCatching {
            val u = Uri.parse(cleaned)
            val scheme = u.scheme?.lowercase().orEmpty()
            val host = u.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val port = if (u.port > 0) u.port else return@runCatching null
            when (scheme) {
                "http", "https" -> Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
                "socks", "socks4", "socks5", "socks5h" -> Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
                else -> null
            }
        }.getOrNull()
    }

    private fun startHttpDownload(
        sessionGen: Long,
        spec: AndroidAccountSessionSpec,
        rawUrl: String,
        initialName: String,
        declaredMime: String?,
        userAgent: String,
        refererUrl: String?,
        profileCookieManager: android.webkit.CookieManager?,
        probeAttachment: Boolean,
        openExternalOnNonAttachment: Boolean = false,
    ) {
        if (!probeAttachment) {
            showDownloadStatus(
                AccountSessionLanguage.text("正在下载：$initialName…", "Downloading $initialName…"),
                canOpen = false, showDir = false, isError = false, autoHide = false,
            )
        }
        val executor = if (probeAttachment) probeExecutor else downloadExecutor
        executor.execute {
            if (sessionGen != activeSessionGeneration.get()) return@execute
            var conn: HttpURLConnection? = null
            var confirmedDownload = !probeAttachment
            try {
                val downloadProxy = resolveJavaNetProxy(spec.proxyUrl)
                check(spec.proxyUrl.isNullOrBlank() || downloadProxy != null) {
                    AccountSessionLanguage.text("下载无法应用账号代理", "Could not apply the account proxy to the download")
                }
                val initialParsed = URL(rawUrl)
                var currentUrl = initialParsed
                for (hop in 0 until 10) {
                    if (sessionGen != activeSessionGeneration.get()) return@execute
                    val scheme = currentUrl.protocol.lowercase()
                    if (scheme != "https" && (probeAttachment || scheme != "http")) {
                        throw IllegalArgumentException(AccountSessionLanguage.text("不支持的下载地址协议", "Unsupported download URL protocol"))
                    }
                    val rawConn = if (downloadProxy != null) {
                        currentUrl.openConnection(downloadProxy)
                    } else {
                        currentUrl.openConnection()
                    }
                    val connection = (rawConn as HttpURLConnection).apply {
                        connectTimeout = if (probeAttachment) 3_000 else 20_000
                        readTimeout = if (probeAttachment) 3_000 else 60_000
                        requestMethod = "GET"
                        instanceFollowRedirects = false
                        if (userAgent.isNotEmpty()) setRequestProperty("User-Agent", userAgent)
                        if (!probeAttachment && isSameSiteOrAllowedHost(initialParsed.host, currentUrl.host, spec.allowedHosts)) {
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
                    conn = connection
                    val code = connection.responseCode
                    if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                        code == HttpURLConnection.HTTP_MOVED_TEMP ||
                        code == HttpURLConnection.HTTP_SEE_OTHER ||
                        code == 307 ||
                        code == 308
                    ) {
                        val loc = connection.getHeaderField("Location")
                        connection.disconnect()
                        conn = null
                        if (loc.isNullOrBlank()) throw IllegalStateException(AccountSessionLanguage.text("下载重定向缺少目标地址", "Download redirect missing target URL"))
                        currentUrl = URL(currentUrl, loc)
                        continue
                    }
                    break
                }
                if (sessionGen != activeSessionGeneration.get()) return@execute
                val response = conn ?: throw IllegalStateException(AccountSessionLanguage.text("下载重定向次数过多", "Too many download redirects"))
                val status = response.responseCode
                if (status !in 200..299) {
                    throw IllegalStateException(AccountSessionLanguage.text("服务器返回错误状态（HTTP $status）", "Server error (HTTP $status)"))
                }
                val contentDisp = response.getHeaderField("Content-Disposition")
                val serverMime = response.contentType ?: declaredMime
                if (probeAttachment &&
                    !contentDisp?.substringBefore(';')?.trim().equals("attachment", ignoreCase = true) &&
                    !serverMime?.substringBefore(';')?.trim().equals("application/octet-stream", ignoreCase = true)
                ) {
                    if (openExternalOnNonAttachment) {
                        uiHandler.post { openExternalBrowserFromPage(rawUrl) }
                    }
                    return@execute
                }
                val rawName = parseContentDispositionFilename(contentDisp)
                    ?: runCatching { URLUtil.guessFileName(currentUrl.toString(), contentDisp, serverMime) }.getOrNull()
                    ?: initialName
                val finalName = sanitizeDownloadFilename(rawName, serverMime)
                val finalMime = resolveMimeType(finalName, serverMime)
                confirmedDownload = true
                if (probeAttachment) {
                    runCatching { response.readTimeout = 60_000 }
                    uiHandler.post {
                        if (activeSessionGeneration.get() == sessionGen) {
                            showDownloadStatus(
                                AccountSessionLanguage.text("正在下载：$finalName…", "Downloading $finalName…"),
                                canOpen = false, showDir = false, isError = false, autoHide = false,
                            )
                        }
                    }
                }
                val saved = response.inputStream.use { input ->
                    AndroidDownloads.save(applicationContext, finalName, finalMime) { out ->
                        copyStreamWithCheck(input, out, sessionGen)
                    }
                }
                onDownloadCompleted(sessionGen, saved)
            } catch (t: Throwable) {
                if (confirmedDownload) {
                    onDownloadFailed(sessionGen, t.message ?: AccountSessionLanguage.text("网络下载失败", "Network download failed"))
                } else if (probeAttachment && openExternalOnNonAttachment) {
                    uiHandler.post { openExternalBrowserFromPage(rawUrl) }
                }
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun startDataDownload(
        sessionGen: Long,
        dataUrl: String,
        contentDisposition: String?,
        declaredMime: String?,
    ) {
        val commaIdx = dataUrl.indexOf(',')
        if (commaIdx <= 5) {
            showDownloadStatus(
                AccountSessionLanguage.text("无效的数据下载链接", "Invalid data download link"),
                canOpen = false, showDir = false, isError = true, autoHide = true,
            )
            return
        }
        val meta = dataUrl.substring(5, commaIdx)
        val payload = dataUrl.substring(commaIdx + 1)
        val isBase64 = meta.split(';').any { it.trim().equals("base64", ignoreCase = true) }
        val dataMime = meta.substringBefore(';').trim().ifEmpty { declaredMime ?: "application/octet-stream" }
        val fileName = sanitizeDownloadFilename(parseContentDispositionFilename(contentDisposition), dataMime)
        showDownloadStatus(
            AccountSessionLanguage.text("正在保存：$fileName…", "Saving $fileName…"),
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
                val saved = AndroidDownloads.save(applicationContext, fileName, finalMime) { out ->
                    out.write(bytes)
                }
                onDownloadCompleted(sessionGen, saved)
            } catch (t: Throwable) {
                onDownloadFailed(sessionGen, t.message ?: AccountSessionLanguage.text("保存数据失败", "Failed to save data"))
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
    ) {
        val token = UUID.randomUUID().toString()
        synchronized(blobLock) {
            pendingBlobTokens[token] = BlobInitMeta(
                generation = sessionGen,
                defaultName = defaultName,
                fallbackMime = mimeType?.trim().orEmpty(),
            )
        }
        showDownloadStatus(
            AccountSessionLanguage.text("正在下载：$defaultName…", "Downloading $defaultName…"),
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
                  const pending = window.__maamBlobDownloads;
                  const request = pending?.get(blobUrl);
                  pending?.delete(blobUrl);
                  const hintName = request?.name || '';
                  let blob = request?.blob || window.__maamObjectUrls?.get(blobUrl);
                  if (!blob) {
                    const response = await fetch(blobUrl);
                    if (!response.ok) throw new Error('HTTP ' + response.status);
                    blob = await response.blob();
                  }
                  if (blob.size > $MAX_BLOB_DOWNLOAD_BYTES) {
                    throw new Error(${JSONObject.quote(AccountSessionLanguage.text("文件超过 256MB 大小限制", "File exceeds 256MB limit"))});
                  }
                  const mime = blob.type || '';
                  bridge.beginBlobDownload(token, hintName, mime);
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
                    bridge.failBlobDownload(token, (e && e.message) ? String(e.message) : ${JSONObject.quote(AccountSessionLanguage.text("读取 Blob 文件失败", "Failed to read blob file"))}, ${if (isPopup) "true" else "false"});
                  } catch (_) {}
                }
              })();
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private inner class AndroidBlobDownloadBridge {
        @JavascriptInterface
        fun requestDirectDownload(url: String, filename: String) {
            val cleanedUrl = url.trim()
            if (cleanedUrl.isEmpty()) return
            uiHandler.post {
                val spec = currentSpec ?: return@post
                val view = if (popupOverlayRoot.visibility == View.VISIBLE && popupWebView != null) {
                    popupWebView
                } else {
                    mainWebView
                } ?: return@post
                val isPopup = view === popupWebView
                val cleanName = filename.trim().replace("\"", "_")
                val disposition = if (cleanName.isNotEmpty()) "attachment; filename=\"$cleanName\"" else null
                handleDownloadRequest(
                    view = view,
                    spec = spec,
                    url = cleanedUrl,
                    userAgent = view.settings.userAgentString,
                    contentDisposition = disposition,
                    mimeType = null,
                    isPopup = isPopup,
                )
            }
        }

        @JavascriptInterface
        fun beginDirectBlobDownload(token: String, hintName: String, mimeType: String) {
            val gen = activeSessionGeneration.get()
            val defaultName = sanitizeDownloadFilename(hintName.trim().ifEmpty { null }, mimeType)
            synchronized(blobLock) {
                pendingBlobTokens[token] = BlobInitMeta(
                    generation = gen,
                    defaultName = defaultName,
                    fallbackMime = mimeType.trim(),
                )
            }
            beginBlobDownload(token, hintName, mimeType)
        }

        @JavascriptInterface
        fun beginBlobDownload(token: String, hintName: String, mimeType: String) {
            val meta = synchronized(blobLock) {
                val m = pendingBlobTokens.remove(token) ?: return
                if (m.generation != activeSessionGeneration.get()) return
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
                )
                synchronized(blobLock) {
                    if (meta.generation != activeSessionGeneration.get()) {
                        runCatching { fos.close() }
                        tempFile.delete()
                        return
                    }
                    activeBlobSessions[token] = session
                }
                uiHandler.post {
                    if (activeSessionGeneration.get() == meta.generation) {
                        showDownloadStatus(
                            AccountSessionLanguage.text("正在下载：$resolvedName…", "Downloading $resolvedName…"),
                            canOpen = false, showDir = false, isError = false, autoHide = false,
                        )
                    }
                }
            } catch (t: Throwable) {
                tempFile.delete()
                onDownloadFailed(meta.generation, t.message ?: AccountSessionLanguage.text("无法创建临时下载文件", "Failed to create temporary download file"))
            }
        }

        @JavascriptInterface
        fun appendBlobChunk(token: String, base64Chunk: String) {
            val session = synchronized(blobLock) { activeBlobSessions[token] } ?: return
            if (session.generation != activeSessionGeneration.get()) {
                abortBlobSession(token)
                return
            }
            try {
                val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
                synchronized(blobLock) {
                    val active = activeBlobSessions[token] ?: return
                    if (active.generation != activeSessionGeneration.get()) {
                        activeBlobSessions.remove(token)
                        runCatching { active.stream.close() }
                        active.tempFile.delete()
                        return
                    }
                    if (active.totalBytes + bytes.size > MAX_BLOB_DOWNLOAD_BYTES) {
                        activeBlobSessions.remove(token)
                        runCatching { active.stream.close() }
                        active.tempFile.delete()
                        onDownloadFailed(active.generation, AccountSessionLanguage.text("文件超过 256MB 大小限制", "File exceeds 256MB limit"))
                        return
                    }
                    active.stream.write(bytes)
                    active.totalBytes += bytes.size
                }
            } catch (t: Throwable) {
                abortBlobSession(token)
                onDownloadFailed(session.generation, t.message ?: AccountSessionLanguage.text("写入下载分片失败", "Failed to write download chunk"))
            }
        }

        @JavascriptInterface
        fun finishBlobDownload(token: String, closeHiddenPopup: Boolean) {
            val session = synchronized(blobLock) { activeBlobSessions.remove(token) }
            if (closeHiddenPopup) {
                uiHandler.post {
                    if ((session == null || session.generation == activeSessionGeneration.get()) &&
                        popupOverlayRoot.visibility != View.VISIBLE
                    ) {
                        destroyPopupWebView()
                    }
                }
            }
            if (session == null) return
            runCatching {
                session.stream.flush()
                session.stream.close()
            }
            if (closeHiddenPopup) {
                uiHandler.post {
                    if (session.generation == activeSessionGeneration.get() && popupOverlayRoot.visibility != View.VISIBLE) {
                        destroyPopupWebView()
                    }
                }
            }
            if (session.generation != activeSessionGeneration.get()) {
                session.tempFile.delete()
                return
            }
            val finalName = sanitizeDownloadFilename(
                session.hintName.ifEmpty { session.defaultName },
                session.mimeType,
            )
            val finalMime = resolveMimeType(finalName, session.mimeType)
            downloadExecutor.execute {
                try {
                    val saved = FileInputStream(session.tempFile).use { input ->
                        AndroidDownloads.save(applicationContext, finalName, finalMime) { out ->
                            copyStreamWithCheck(input, out, session.generation)
                        }
                    }
                    onDownloadCompleted(session.generation, saved)
                } catch (t: Throwable) {
                    onDownloadFailed(session.generation, t.message ?: AccountSessionLanguage.text("导出文件失败", "Failed to export file"))
                } finally {
                    session.tempFile.delete()
                }
            }
        }

        @JavascriptInterface
        fun failBlobDownload(token: String, reason: String, closeHiddenPopup: Boolean) {
            val gen = abortBlobSession(token) ?: synchronized(blobLock) {
                pendingBlobTokens.remove(token)?.generation
            }
            if (closeHiddenPopup) {
                uiHandler.post {
                    if ((gen == null || gen == activeSessionGeneration.get()) && popupOverlayRoot.visibility != View.VISIBLE) {
                        destroyPopupWebView()
                    }
                }
            }
            if (gen != null) {
                onDownloadFailed(gen, reason.ifBlank { AccountSessionLanguage.text("下载失败", "Download failed") })
            }
        }
    }

    fun evaluateMainWebViewJs(script: String) {
        val wv = mainWebView ?: return
        wv.evaluateJavascript(script, null)
    }

    private fun isDesktopActionReadOnly(tool: String, args: JSONObject?): Boolean {
        return when (tool.lowercase()) {
            "desktop_ui_tree", "desktop_screenshot", "desktop_browser" -> true
            "desktop_file" -> args?.optString("action", "read")?.lowercase() != "write"
            "desktop_clipboard" -> args?.optString("action", "read")?.lowercase() == "read"
            else -> false
        }
    }

    private fun parseDesktopActionBatch(rawJson: String): Pair<Boolean, String>? {
        val parsed = runCatching { JSONTokener(rawJson.trim()).nextValue() }.getOrNull() ?: return null
        val arr = when (parsed) {
            is JSONArray -> parsed
            is JSONObject -> JSONArray().put(parsed)
            else -> return null
        }
        if (arr.length() == 0 || arr.length() > 6) return null
        var allReadOnly = true
        val lines = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: return null
            val tool = (item.optString("tool").ifBlank { item.optString("name") }).trim()
            if (tool.isBlank()) return null
            val args = item.optJSONObject("args") ?: item.optJSONObject("arguments")
            if (!isDesktopActionReadOnly(tool, args)) {
                allReadOnly = false
            }
            val target = (item.optString("target").ifBlank {
                item.optString("device").ifBlank { item.optString("host") }
            }).trim()
            val detail = when (tool.lowercase()) {
                "desktop_shell" -> args?.optString("command")?.take(120) ?: ""
                "desktop_file", "desktop_send_file" -> args?.optString("path")?.take(120) ?: ""
                "desktop_open" -> args?.optString("target")?.take(120) ?: ""
                else -> ""
            }
            val head = if (target.isNotEmpty()) "$tool @ $target" else tool
            lines.add(if (detail.isNotEmpty()) "• $head: $detail" else "• $head")
        }
        return Pair(allReadOnly, lines.joinToString("\n"))
    }

    private fun notifyDesktopActionRejected(requestId: String) {
        val reqJson = JSONObject.quote(requestId)
        val payload = JSONObject().apply {
            put("ok", false)
            put("hostName", AccountSessionLanguage.text("本机", "Local"))
            put("summaryText", AccountSessionLanguage.text("用户已拒绝在远程电脑执行该操作", "User declined remote desktop action"))
        }.toString()
        evaluateMainWebViewJs("window.__diehaoOnDesktopResult && window.__diehaoOnDesktopResult($reqJson, $payload);")
    }

    private inner class AndroidDesktopBridge {
        @JavascriptInterface
        fun postAction(requestId: String, rawJson: String, @Suppress("UNUSED_PARAMETER") ignoredApproved: Boolean) {
            val spec = currentSpec ?: return
            val parsed = parseDesktopActionBatch(rawJson)
            if (parsed == null) {
                runOnUiThread { notifyDesktopActionRejected(requestId) }
                return
            }
            val (allReadOnly, summary) = parsed
            if (allReadOnly) {
                AccountSessionCoordinator.emitDesktopActionRequested(
                    spec = spec,
                    requestId = requestId,
                    rawJson = rawJson,
                    approvedByUser = false,
                )
                return
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    notifyDesktopActionRejected(requestId)
                    return@runOnUiThread
                }
                AlertDialog.Builder(this@AccountWebActivity)
                    .setTitle(AccountSessionLanguage.text("确认远程执行电脑操作", "Confirm Remote Desktop Action"))
                    .setMessage(summary)
                    .setPositiveButton(AccountSessionLanguage.text("允许执行", "Allow")) { _, _ ->
                        AccountSessionCoordinator.emitDesktopActionRequested(
                            spec = spec,
                            requestId = requestId,
                            rawJson = rawJson,
                            approvedByUser = true,
                        )
                    }
                    .setNegativeButton(AccountSessionLanguage.text("拒绝", "Deny")) { _, _ ->
                        notifyDesktopActionRejected(requestId)
                    }
                    .setOnCancelListener {
                        notifyDesktopActionRejected(requestId)
                    }
                    .show()
            }
        }
    }

    private fun abortBlobSession(token: String): Long? {
        val session = synchronized(blobLock) { activeBlobSessions.remove(token) } ?: return null
        runCatching { session.stream.close() }
        session.tempFile.delete()
        return session.generation
    }

    private fun cancelAllBlobTransfers() {
        val sessions = synchronized(blobLock) {
            pendingBlobTokens.clear()
            activeBlobSessions.values.toList().also { activeBlobSessions.clear() }
        }
        for (s in sessions) {
            runCatching { s.stream.close() }
            s.tempFile.delete()
        }
    }

    private fun copyStreamWithCheck(input: InputStream, output: OutputStream, sessionGen: Long) {
        val buf = ByteArray(16 * 1024)
        while (true) {
            if (Thread.currentThread().isInterrupted || sessionGen != activeSessionGeneration.get()) {
                throw InterruptedException(AccountSessionLanguage.text("会话已切换", "Session switched"))
            }
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
        }
        output.flush()
    }

    private fun onDownloadCompleted(sessionGen: Long, saved: AndroidDownloads.Saved) {
        uiHandler.post {
            if (isFinishing || isDestroyed || sessionGen != activeSessionGeneration.get()) return@post
            lastDownloadedUri = saved.openUri
            lastDownloadedMime = saved.mimeType
            lastDownloadedFallbackDir = saved.directory
            val prefix = when {
                saved.inGallery -> AccountSessionLanguage.text("已保存到相册：", "Saved to Photos: ")
                saved.publicDownloads -> AccountSessionLanguage.text("已保存到「下载」：", "Saved to Downloads: ")
                else -> AccountSessionLanguage.text("已保存（应用下载目录）：", "Saved to app downloads: ")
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
            if (isFinishing || isDestroyed || sessionGen != activeSessionGeneration.get()) return@post
            lastDownloadedUri = null
            showDownloadStatus(
                text = AccountSessionLanguage.text("下载失败：$reason", "Download failed: $reason"),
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
                        "暂无可直接打开此格式的应用，请点「下载目录」查看",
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
                ?: AccountSessionLanguage.text("系统「文件管理 -> 下载」", "Files → Downloads")
            showDownloadStatus(
                text = AccountSessionLanguage.text("请前往 $hint 查看已下载文件", "Find downloaded files in $hint"),
                canOpen = lastDownloadedUri != null,
                showDir = false,
                isError = false,
                autoHide = true,
            )
        }
    }
}
