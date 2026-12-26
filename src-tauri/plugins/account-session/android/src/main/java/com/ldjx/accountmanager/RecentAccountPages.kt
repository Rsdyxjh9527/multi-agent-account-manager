package com.ldjx.accountmanager

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.MutableContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat

internal object RecentAccountPages : ComponentCallbacks2 {
    // 后台停放的页面上限：当前页 1 个 + 停放 2 个 = 最多 3 个账号页面存活，
    // 超出时按 LRU 淘汰最久没用的。进程存活期间不过期，靠上限与内存回调回收。
    private const val MAX_ACCOUNT_PAGES = 2

    // linkedMap 插入顺序即 LRU 顺序：park 时先 remove 再 put 把条目挪到队尾，
    // trim 从队首（最久没用）开始淘汰。
    private val pages = linkedMapOf<Pair<String, String>, WebView>()
    private var memoryManager: ActivityManager? = null

    private val parkedClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
            request.isForMainFrame

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) =
            discardParkedView(view)

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            discardParkedView(view)
            return true
        }
    }

    private fun canRetain(context: Context): Boolean {
        val app = context.applicationContext
        val manager = memoryManager ?: app.getSystemService(ActivityManager::class.java).also {
            memoryManager = it
            app.registerComponentCallbacks(this)
        }
        return !manager.isLowRamDevice && !ActivityManager.MemoryInfo().also(manager::getMemoryInfo).lowMemory
    }

    private fun isReusable(view: WebView, spec: AndroidAccountSessionSpec): Boolean {
        val uri = view.url?.let(Uri::parse) ?: return false
        val entryHost = Uri.parse(spec.entryUrl).host ?: return false
        return AccountSessionCoordinator.hostMatchesAllowed(uri, listOf(entryHost)) &&
            AccountSessionCoordinator.hostMatchesAllowed(uri, spec.allowedHosts) &&
            runCatching { WebViewCompat.getProfile(view).name == spec.uuid }.getOrDefault(false)
    }

    fun take(context: Context, spec: AndroidAccountSessionSpec): WebView? {
        if (!canRetain(context)) {
            trim(0)
            return null
        }
        val view = pages.remove(spec.providerId to spec.uuid) ?: return null
        if (spec.isColdStart || !isReusable(view, spec)) {
            runCatching { view.destroy() }
            return null
        }
        return view
    }

    fun park(view: WebView, spec: AndroidAccountSessionSpec) {
        val wrapper = view.context as? MutableContextWrapper
        if (wrapper == null || !canRetain(view.context) || !isReusable(view, spec)) {
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            runCatching { view.stopLoading() }
            runCatching { view.destroy() }
            return
        }
        if (view.parent != null) {
            runCatching { (view.parent as? ViewGroup)?.removeView(view) }
            if (view.parent != null) {
                runCatching { view.stopLoading() }
                runCatching { view.destroy() }
                return
            }
        }
        if (spec.proxyUrl.isNullOrBlank()) {
            // 没配内置代理的账号（走外部代理/直连）：保持联网停放，
            // 不暂停、不停加载、不换拦截客户端，页面 JS/WebSocket 在后台
            // 继续跑、实时收消息。后台回调已在 AccountWebActivity 按
            // 当前会话守卫，不会干扰当前账号。渲染优先级降为可回收，
            // 恢复时 bindSessionSpec 会升回 IMPORTANT。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching {
                    view.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_WAIVED, false)
                }
            }
        } else {
            // 配了内置代理的账号：暂停停放。代理覆盖是进程级的，
            // 后台页面若继续联网，流量会走当前账号的代理（错 IP）。
            // 暂停后只保留页面状态，切回来时先切代理覆盖、再 onResume。
            runCatching { view.stopLoading() }
            view.webViewClient = parkedClient
            runCatching { view.onPause() }
        }
        wrapper.baseContext = wrapper.applicationContext
        val key = spec.providerId to spec.uuid
        pages.remove(key)?.let { old -> runCatching { old.destroy() } }
        pages[key] = view
        trim(MAX_ACCOUNT_PAGES)
    }

    /** 当前停放页的账号键集合（悬浮球状态判定用，每次打开弹窗时现算）。 */
    fun parkedKeys(): Set<Pair<String, String>> = pages.keys.toSet()

    fun discardProfile(uuid: String) {
        pages.keys.filter { it.second == uuid }.forEach {
            pages.remove(it)?.let { v -> runCatching { v.destroy() } }
        }
    }

    fun discardAll() = trim(0)

    // 停放页渲染进程被系统回收时从停放区移除，避免恢复出一张死页面。
    // 保持联网的停放页用的是真实 WebViewClient，由它回调到这里。
    fun discardParkedView(view: WebView) {
        val key = pages.entries.firstOrNull { it.value === view }?.key ?: return
        pages.remove(key)
        runCatching { view.destroy() }
    }

    private fun trim(limit: Int) {
        while (pages.size > limit) {
            val first = pages.entries.first()
            pages.remove(first.key)
            runCatching { first.value.destroy() }
        }
    }

    override fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) trim(0)
    }

    override fun onLowMemory() = trim(0)
    override fun onConfigurationChanged(newConfig: Configuration) = trim(0)
}
