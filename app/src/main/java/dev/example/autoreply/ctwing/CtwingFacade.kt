package dev.example.autoreply.ctwing

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import de.robv.android.xposed.XposedBridge
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/**
 * High-level API facade for the CTWing H5 bridge.
 */
object CtwingFacade {

    private const val TAG = "[CTWing-Facade]"

    /** Max wait for a single JS API call (ms). */
    private const val TIMEOUT_MS = 15_000L

    /**
     * 全局互斥锁，串行化所有 WebView 操作。
     * CtwingJsBridge.lastApiResponse 是单例共享变量，
     * 并发操作会互相覆盖响应，导致结果串掉（e.g. 重绑拿到查询的数据）。
     */
    val webViewMutex = Mutex()

    /** 重建互斥锁：防止 pullTokenOrRebuild 与 TokenKeepAlive 并发重建，导致多窗口叠加。 */
    private val rebuildMutex = Mutex()

    /** 上一次成功 pullToken 的时间戳（毫秒），10 分钟内跳过重新读取 WebView。 */
    @Volatile
    private var lastTokenPullAt = 0L
    private const val TOKEN_CACHE_TTL_MS = 10 * 60 * 1000L  // 10 minutes
    private const val DEFAULT_SELF_CHECK_CARD = "8986032548200686692"

    /** 自检/续期验证用的测试卡号（ICCID）。可运行时修改。 */
    @Volatile
    var selfCheckCard: String = DEFAULT_SELF_CHECK_CARD

    // ------------------------------------------------------------------
    //  callJs — local WebView only
    // ------------------------------------------------------------------

    private suspend fun callJs(script: String): String {
        val wv = CtwingWebViewHook.currentWebView()
            ?: throw IllegalStateException("WebView reference lost")
        return CtwingWebViewHook.evaluateJsForResult(wv, script, TIMEOUT_MS)
            ?: throw RuntimeException("CTWing API call timed out after ${TIMEOUT_MS}ms")
    }

    // ------------------------------------------------------------------
    //  Public API
    // ------------------------------------------------------------------

    /**
     * Actively PULL token + bond from the SPA via evaluateJavascript.
     * Does NOT rely on JS bridge push (addJavascriptInterface is unreliable
     * in X5 sandbox). Returns true if token was captured.
     */
    suspend fun pullToken(): Boolean {
        // 缓存时效：10 分钟内刚拉过且缓存有效，直接返回
        val cached = NativeHttp.cachedToken
        if (cached != null && cached.isNotBlank() &&
            (System.currentTimeMillis() - lastTokenPullAt) < TOKEN_CACHE_TTL_MS) {
            return true
        }
        return try {
            val obj = pullTokenRaw() ?: return false
            val token = obj.optString("token", "")
            val bond = obj.optString("bond", "")
            val cookie = obj.optString("cookie", "")
            if (token.isNotBlank()) {
                NativeHttp.cachedToken = token
                lastTokenPullAt = System.currentTimeMillis()
                XposedBridge.log("$TAG pullToken: token captured (${token.length} chars)")
            } else {
                // token 为空但旧缓存可能有效：WebView 刚 reload OAuth 时 SPA 未就绪会读不到 cookie。
                // 不清空旧缓存——token 为空可能只是 WebView 未就绪
                XposedBridge.log("$TAG pullToken: empty token from WebView (keeping cached if any)")
            }
            if (bond.isNotBlank()) {
                NativeHttp.cachedBond = bond
                XposedBridge.log("$TAG pullToken: bond captured (${bond.length} chars)")
            }
            if (cookie.isNotBlank()) {
                NativeHttp.cachedCookie = cookie
                XposedBridge.log("$TAG pullToken: cookie cached (${cookie.length} chars)")
            }
            token.isNotBlank()
        } catch (e: Exception) {
            XposedBridge.log("$TAG pullToken failed: ${e.message}")
            false
        }
    }

    /** pullToken + 兜底重建：WebView 被杀时自动静默重建后重试。 */
    suspend fun pullTokenOrRebuild(): Boolean {
        if (pullToken()) return true
        XposedBridge.log("$TAG pullToken failed, rebuilding H5 silently…")
        if (!ensureReady(40_000L)) {
            XposedBridge.log("$TAG rebuild failed, giving up")
            return false
        }
        kotlinx.coroutines.delay(2_000L)
        return pullToken()
    }

    /** 从 SPA 读 cookie/localStorage 并解析成 JSONObject（不含缓存写入）。 */
    private suspend fun pullTokenRaw(): org.json.JSONObject? {
        val script = """
            (function(){
                try {
                    var token = (document.cookie.match(/ACCESS_TOKEN=([^;]+)/)||[])[1] || '';
                    var bond = (document.cookie.match(/ctl-dync-ct-bond=([^;]+)/)||[])[1] || '';
                    if (!token) { try { token = sessionStorage.getItem('ACCESS_TOKEN') || localStorage.getItem('ACCESS_TOKEN') || ''; } catch(e){} }
                    return JSON.stringify({token:token,bond:bond,cookie:document.cookie||''});
                } catch(e) { return JSON.stringify({error:e.message}); }
            })()
        """.trimIndent()
        val raw = callJs(script)
        XposedBridge.log("$TAG pullToken raw len=${raw.length}: ${raw.take(120)}")
        // raw 是 JSON 字符串（可能双重转义），用 JSONObject 解析最稳
        return runCatching {
            org.json.JSONObject(raw)
        }.recoverCatching {
            org.json.JSONObject(org.json.JSONTokener(raw).nextValue() as String)
        }.getOrNull()
    }

    /** Poll window.__dshResult (async fetch result channel), short 2s timeout. */
    suspend fun pollDshResult(): String {
        val wv = CtwingWebViewHook.currentWebView() ?: return "null"
        return CtwingWebViewHook.evaluateJsForResult(wv,
            "(function(){return window.__dshResult||'';})()",
            2_000L
        ) ?: "null"
    }

    // ------------------------------------------------------------------
    //  H5 rebuild (when X5 gets killed by the OS)
    // ------------------------------------------------------------------

    /**
     * Ensure the CTWing H5 is alive and the JS bridge is injected.
     * If the page was killed by the OS (common after prolonged screen-off),
     * silently rebuild it via am start + wait for ready signal.
     *
     * @return true if ready (or became ready after rebuild), false on timeout.
     */
    suspend fun ensureReady(timeoutMs: Long = 30_000L): Boolean {
        // Quick check: pool WebView exists AND is on main SPA (not wxLogin redirect)
        val wv = CtwingWebViewHook.findForHost("tywlonestop.ctwing.cn")
        if (wv != null) {
            val url = try { wv.javaClass.getMethod("getUrl").invoke(wv) as? String ?: "" } catch (_: Exception) { "" }
            if (url.contains("web-apps") && !url.contains("wxLogin")) {
                // Stable — re-inject payload in case page navigated
                XposedBridge.log("$TAG ensureReady: pool stable at ${url.take(80)}, re-injecting")
                CtwingWebViewHook.forceReinject(wv)
                return true
            }
            // On wxLogin intermediate page — wait a bit then recheck
            XposedBridge.log("$TAG ensureReady: on wxLogin, waiting for SPA…")
            kotlinx.coroutines.delay(3_000L)
            val url2 = try { wv.javaClass.getMethod("getUrl").invoke(wv) as? String ?: "" } catch (_: Exception) { "" }
            if (url2.contains("web-apps") && !url2.contains("wxLogin")) {
                CtwingWebViewHook.forceReinject(wv)
                return true
            }
        }
        return rebuildAndWait(timeoutMs)
    }

    /** Pull token from SPA. Deletes stale comment about IPC. */
    suspend fun forceRebuild(timeoutMs: Long = 30_000L): Boolean {
        XposedBridge.log("$TAG force rebuild (token expired)")
        // reload OAuth 换新 token，WebView 存活→reload 池内 WebView，否则→rebuild
        val wv = CtwingWebViewHook.findForHost("tywlonestop.ctwing.cn")
        val ok = if (wv != null) {
            XposedBridge.log("$TAG forceRebuild: reload OAuth on existing WebView")
            reloadOAuthOnPool(wv)
            kotlinx.coroutines.delay(8_000L)
            true
        } else {
            rebuildAndWait(timeoutMs)
        }
        // 重置 token 缓存时间戳，强制下次 pullToken 从 WebView 重读新 token
        lastTokenPullAt = 0L
        return ok
    }

    /**
     * Reload OAuth on the pool WebView without starting a new Activity.
     * The stolen WebView lives in the transparent overlay window so
     * loadUrl works even with screen off. After the redirect chain
     * completes (~8s), the SPA's 免密登录 will write a fresh token to cookie.
     *
     * [wv] 由调用方传入（已确认非 null），避免内部再查一次造成递归。
     */
    suspend fun reloadOAuthOnPool(wv: Any? = null) {
        val target = wv ?: WebViewPool.webView
        if (target == null) {
            XposedBridge.log("$TAG reloadOAuth: no WebView, doing full rebuild")
            rebuildAndWait(40_000L)
            return
        }
        try {
            val oauthUrl = "https://open.weixin.qq.com/connect/oauth2/authorize" +
                "?appid=wx346a088619ba2d65" +
                "&redirect_uri=" + java.net.URLEncoder.encode(
                    "https://tywl.crm.189.cn/WLW-IMR/author/oauthTransfer.do?response_type=code&state=oauthsszc",
                    "UTF-8"
                ) +
                "&response_type=code&scope=snsapi_base&state=oauthsszc#wechat_redirect"
            
            XposedBridge.log("$TAG reloadOAuth: loading OAuth URL on pool WebView")
            // loadUrl 是 WebView UI 操作，必须在主线程执行
            withContext(Dispatchers.Main) {
                target.javaClass.getMethod("loadUrl", String::class.java).invoke(target, oauthUrl)
            }
            // SPA will auto-complete auth + write fresh ACCESS_TOKEN cookie in ~10s
        } catch (e: Exception) {
            XposedBridge.log("$TAG reloadOAuth failed: ${e.message}, fallback to rebuild")
            rebuildAndWait(40_000L)
        }
    }

    /**
     * Pre-initialize H5 on WeChat startup (screen is ON at this point).
     * Silently completes OAuth, steals the WebView into the overlay pool.
     * After this, lock-screen queries use the pool WebView directly.
     */
    suspend fun preInitH5() {
        try {
            // If already in pool, nothing to do
            if (CtwingWebViewHook.findForHost("tywlonestop.ctwing.cn") != null) {
                XposedBridge.log("$TAG pre-init: already ready")
                return
            }
            // Reuse rebuildAndWait (acquireWakeLock + rebuildH5 + poll findForHost)
            val ok = rebuildAndWait(40_000L)
            XposedBridge.log("$TAG pre-init: ${if (ok) "OK — WebView in pool" else "failed"}")
            if (ok) {
                // Pull token once for NativeHttp cache
                kotlinx.coroutines.delay(2_000L)
                pullToken()
            }
        } catch (e: Exception) {
            XposedBridge.log("$TAG pre-init failed: ${e.message}")
        }
    }

    private suspend fun rebuildAndWait(timeoutMs: Long): Boolean {
        return rebuildMutex.withLock {
            // 二次检查：等锁期间可能已被其他协程修好
            if (CtwingWebViewHook.findForHost("tywlonestop.ctwing.cn") != null) {
                XposedBridge.log("$TAG rebuild: already ready (fixed while waiting lock)")
                return@withLock true
            }

            XposedBridge.log("$TAG H5 appears dead, rebuilding silently...")
            acquireWakeLock()
            CtwingJsBridge.isPageReady = false
            CtwingJsBridge.lastApiResponse = null
            CtwingWebViewHook.resetForRebuild()
            // ★ 重建前先清空所有僵尸 Task（NEW_DOCUMENT 每次建新任务栈，
            //   旧 Activity finish 后 Task 残留在 AMS，最近任务里越堆越多）
            clearStaleCtwTasks()
            rebuildH5()

            // Poll findForHost every 3s until OAuth → SPA completes
            val deadline = System.currentTimeMillis() + timeoutMs
            var ok = false
            while (System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(3_000L)
                if (CtwingWebViewHook.findForHost("tywlonestop.ctwing.cn") != null) {
                    // WebView 已偷取到 overlay。清理残留空壳窗口：
                    // - 保留最新一个 MMWebViewUI 用 moveTaskToBack（保活渲染器）
                    // - finish 掉多余的旧壳（NEW_DOCUMENT 每次建新窗口不会自动杀旧的）
                    val activities = CtwingWebViewHook.findActivitiesByClassName("MMWebViewUI")
                    if (activities.size > 1) {
                        // 多余旧壳 → finish（WebView 已偷走，空壳 finish 不影响渲染器）
                        for (act in activities.dropLast(1)) {
                            if (!act.isFinishing && !act.isDestroyed) {
                                act.runOnUiThread { act.finish() }
                                XposedBridge.log("$TAG cleanup: finished stale ${act.javaClass.simpleName}")
                            }
                        }
                    }
                    // 最新一个 → moveTaskToBack 保活
                    activities.lastOrNull()?.let { act ->
                        act.runOnUiThread { act.moveTaskToBack(true) }
                        XposedBridge.log("$TAG silent: moved ${act.javaClass.simpleName} to back")
                    }
                    XposedBridge.log("$TAG H5 rebuild: found via findForHost")
                    ok = true
                    break
                }
            }
            if (!ok) XposedBridge.log("$TAG H5 rebuild: timeout")
            ok
        }
    }

    /**
     * 清空所有残留的 CTWing OAuth 空壳 Task。
     *
     * 问题背景：rebuildH5() 用 NEW_DOCUMENT + MULTIPLE_TASK 每次新建独立任务栈，
     * WebView 被 steal 到透明 overlay 后，原 MMWebViewUI Activity 被 finish，
     * 但 Task 本体残留在 AMS（ActivityThread.mActivities 已移除该 Activity，
     * 所以 findActivitiesByClassName 看不到它，之前靠 size>1 的清理永远不触发）。
     * 结果：最近任务里积累几十个点进去秒退的僵尸窗口。
     *
     * 方案：重建前用 ActivityManager.getAppTasks() 枚举所有 Task，
     * 凡是 baseActivity 是 MMWebViewUI 的全部 finishAndRemoveTask（含当前正在用的，
     * 因为它的 WebView 已经/即将被 steal 到 overlay，空壳 Task 无保留价值）。
     */
    private fun clearStaleCtwTasks() {
        try {
            val ctx = getAppContext() ?: return
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            // getAppTasks() 必须在主线程
            if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    clearStaleCtwTasksMain(am)
                }
                return
            }
            clearStaleCtwTasksMain(am)
        } catch (e: Exception) {
            XposedBridge.log("$TAG clearStaleCtwTasks: ${e.message}")
        }
    }

    private fun clearStaleCtwTasksMain(am: ActivityManager) {
        var removed = 0
        try {
            for (task in am.appTasks) {
                val base = try {
                    task.taskInfo?.baseActivity?.className ?: ""
                } catch (_: Exception) { "" }
                if (base.contains("MMWebViewUI")) {
                    try {
                        task.finishAndRemoveTask()
                        removed++
                    } catch (_: Exception) {}
                }
            }
            XposedBridge.log("$TAG cleanup: removed $removed stale MMWebViewUI task(s)")
        } catch (e: Exception) {
            XposedBridge.log("$TAG clearStaleCtwTasksMain: ${e.message}")
        }
    }

    private fun getAppContext(): Context? {
        return try {
            val atClass = Class.forName("android.app.ActivityThread")
            val currentAt = atClass.getMethod("currentActivityThread").invoke(null)
            currentAt.javaClass.getMethod("getApplication").invoke(currentAt) as? Context
        } catch (_: Exception) { null }
    }

    /**
     * (Re)open the CTWing H5 inside WeChat SILENTLY.
     *
     * Ported from WX H5 Auto's H5Launcher + KeepAliveHook:
     *   1. Simulate 公众号 menu entry via preUsername/prePublishId extras →
     *      WeChat performs snsapi_base OAuth silently, no user tap needed.
     *   2. FLAG_ACTIVITY_NO_USER_ACTION (65536) → never switches foreground.
     *   3. KeepAliveHook moves the task to back on onResume, so the WebView
     *      renders in the background while the user never sees it.
     */
    private fun rebuildH5() {
        try {
            val ctx = getAppContext()
            if (ctx == null) {
                XposedBridge.log("$TAG rebuild: no app context")
                return
            }
            val oauthUrl = "https://open.weixin.qq.com/connect/oauth2/authorize" +
                "?appid=wx346a088619ba2d65" +
                "&redirect_uri=" + java.net.URLEncoder.encode(
                    "https://tywl.crm.189.cn/WLW-IMR/author/oauthTransfer.do?response_type=code&state=oauthsszc",
                    "UTF-8"
                ) +
                "&response_type=code&scope=snsapi_base&state=oauthsszc#wechat_redirect"

            val intent = android.content.Intent().apply {
                setClassName("com.tencent.mm", "com.tencent.mm.plugin.webview.ui.tools.MMWebViewUI")
                putExtra("rawUrl", oauthUrl)
                putExtra("preUsername", "gh_cc1856f69ee1")
                putExtra("preChatName", "gh_cc1856f69ee1")
                putExtra("pre_username", "gh_cc1856f69ee1")
                putExtra("geta8key_username", "gh_cc1856f69ee1")
                putExtra("prePublishId", "custom_menu")
                putExtra("KPublisherId", "custom_menu")
                putExtra("preChatTYPE", 6)
                putExtra("from_scence", 1)
                putExtra("showShare", false)
                putExtra("show_bottom", false)
                // WechatMultiWebview 方案：H5 打开在独立任务栈，不抢微信前台
                // NEW_DOCUMENT + MULTIPLE_TASK → MMWebViewUI 独立窗口，用户无感
                // NO_USER_ACTION → 不触发输入事件/不把任务切到前台（关键：静默续期）
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                    or android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                    or android.content.Intent.FLAG_ACTIVITY_NO_USER_ACTION
                )
            }
            ctx.startActivity(intent)
            XposedBridge.log("$TAG rebuild: OAuth MMWebViewUI dispatched (NEW_DOCUMENT+MULTIPLE_TASK, pool steal)")
        } catch (e: Exception) {
            XposedBridge.log("$TAG rebuild failed: ${e.message}")
        }
    }
    /**
     * 统一 JS service 调用：先确保 SPA 就绪 → fire → poll __dshResult → 返回。
     * 网络抖动导致 poll 拿不到结果时，自动重试一次（共两次尝试）。 */
    suspend fun callServiceAndWait(method: String, argJson: String, timeoutMs: Long = 30_000L): String {
        // 先确保 SPA 已加载（否则 __findService 找不到任何组件）
        if (!ensureReady(20_000L)) {
            XposedBridge.log("$TAG callService($method): SPA not ready, abort")
            return ""
        }
        acquireWakeLock()
        val escaped = escapeJs(argJson)

        var result = pollServiceResult(method, escaped, timeoutMs)

        // 网络抖动兜底：第一次没拿到有效结果，重试一次
        if (result.length <= 20 || result == "null") {
            XposedBridge.log("$TAG callService($method): empty result, retrying once")
            kotlinx.coroutines.delay(1_000L)
            result = pollServiceResult(method, escaped, timeoutMs)
        }

        releaseWakeLock()
        XposedBridge.log("$TAG callService($method) result(${result.length}): ${result.take(300)}")
        return result
    }

    /** 单次 fire + poll，返回 __dshResult 内容。 */
    private suspend fun pollServiceResult(method: String, escaped: String, timeoutMs: Long): String {
        fireJs("window.__ctwing.${method}('${escaped}')")
        var result = "null"
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(1_000L)
            result = pollDshResult()
            if (result.length > 20 && result != "null") break
        }
        return result
    }

    /** Release wake lock after result is read (called by router when done). */
    fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
        } catch (_: Exception) {}
    }

    @Volatile
    private var wakeLock: PowerManager.WakeLock? = null

    /** Hold a partial wake lock so the CPU/WebView JS engine stays alive during
     *  screen-off without turning the screen on. Fully trigger-based. */
    private fun acquireWakeLock() {
        try {
            releaseWakeLock()
            val ctx = try {
                val atClass = Class.forName("android.app.ActivityThread")
                val currentAt = atClass.getMethod("currentActivityThread").invoke(null)
                currentAt.javaClass.getMethod("getApplication").invoke(currentAt) as? Context
            } catch (_: Exception) { null }
            if (ctx == null) { XposedBridge.log("$TAG wake lock: no app context"); return }
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null) {
                val wl = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK
                        or PowerManager.ON_AFTER_RELEASE,
                    "ctwing:autoreply"
                )
                wl.setReferenceCounted(false)
                wl.acquire(50_000L)
                wakeLock = wl
                XposedBridge.log("$TAG wake lock acquired (PARTIAL, 50s)")
            }
        } catch (e: Exception) {
            XposedBridge.log("$TAG wake lock failed: ${e.message}")
        }
    }

    /** Execute JS via evaluateJavascript (null callback) — fire-and-forget.
     *  WebView 引用丢失时先静默重建，再执行。 */
    private suspend fun fireJs(script: String) {
        val clean = script.removePrefix("javascript:")
        var wv = CtwingWebViewHook.currentWebView()
        if (wv == null) {
            XposedBridge.log("$TAG fireJs: targetView null, rebuilding H5 silently…")
            if (!ensureReady(40_000L)) {
                XposedBridge.log("$TAG fireJs: rebuild failed, abort")
                return
            }
            wv = CtwingWebViewHook.currentWebView() ?: run {
                XposedBridge.log("$TAG fireJs: still null after rebuild, abort")
                return
            }
        }
        // Use evaluateJavascript — the SAME API as evaluateJsForResult,
        // so payload-injected window.__ctwing lives in the same V8 isolate
        // and is visible to subsequent reads.
        XposedBridge.log("$TAG fireJs: executing ${clean.take(60)}")
        CtwingWebViewHook.evaluateJs(wv, clean)
    }

    // ------------------------------------------------------------------
    //  Internal
    // ------------------------------------------------------------------

    private fun escapeJs(s: String): String = s
        .replace("\\", "\\\\")
        .replace("'", "\\'")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
}