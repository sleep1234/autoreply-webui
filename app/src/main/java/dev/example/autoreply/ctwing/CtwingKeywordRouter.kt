package dev.example.autoreply.ctwing

import de.robv.android.xposed.XposedBridge
import dev.example.autoreply.hook.IncomingMessage
import dev.example.autoreply.ui.WhitelistStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Routes incoming WeChat messages to CTWing operations.
 *
 * Keyword grammar (Chinese, case-insensitive):
 *
 *   查询 <iccid>              → card basic info
 *   诊断 <iccid>              → intelligent diagnosis
 *   解绑 <卡号1>,<卡号2>   → unbind operation (batch-capable)
 *   查卡 <iccid>              → alias for 查询
 *
 * ICCID is 19-20 digits; IMEI is 15 digits. The router extracts these
 * tokens, calls [CtwingFacade], formats the result, and sends it back via
 * the [IWeChatHook.sendText] channel.
 */
object CtwingKeywordRouter {

    private const val TAG = "[CTWing-Router]"

    // 解绑幂等：记录最近解绑的卡号 → 提交时间戳（毫秒），30 秒窗口内不重复提交
    private val recentRebind = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val REBIND_IDEMPOTENT_WINDOW_MS = 30_000L

    /**
     * 判断一条消息是否为 CTWing 命令（轻量关键词预判，供即时回执用）。
     * 与 [tryHandle] 的关键词判断保持一致，避免重复逻辑。
     */
    fun isCommand(raw: String): Boolean {
        var content = raw.replaceFirst(Regex("^wxid_\\w+:"), "").trim()
        content = content.replaceFirst(Regex("^@\\S+[\\s\u2005]+"), "").trim()
        if (content.isEmpty()) return false
        val lower = content.lowercase()
        return lower.contains("解绑")
            || lower.contains("批量获取imei") || lower.contains("批量查imei")
            || lower.contains("诊断") || lower.contains("diagnose")
            || lower.contains("查询") || lower.contains("查卡") || lower.contains("query")
            || lower.contains("续期") || lower.contains("renew") || lower.contains("刷新token")
            || lower.contains("状态") || lower.contains("status") || lower.contains("自检")
    }

    /**
     * Attempt to handle a message. Returns true if the message matched a
     * CTWing command and a reply was (or will be) sent.
     *
     * [reply] is a suspend function that sends text back to the talker.
     */
    suspend fun tryHandle(msg: IncomingMessage, send: suspend (String) -> Unit): Boolean {
        val raw = msg.content ?: return false
        // 群聊消息 content 格式为 "发送者wxid:@昵称 正文"，剥离前缀再匹配关键词
        var content = raw.replaceFirst(Regex("^wxid_\\w+:"), "").trim()
        // 剥离群聊 @ 前缀：@昵称 后面是特殊空格（U+2005/U+0020）
        content = content.replaceFirst(Regex("^@\\S+[\\s\u2005]+"), "").trim()
        if (content.isEmpty()) return false

        val lower = content.lowercase()

        // 命令容错：用 contains 而非 startsWith，支持「帮我查一下 8986...」「8986... 查询」等
        // 关键词优先级：解绑 > 批量获取imei > 诊断 > 查询
        val op = when {
            lower.contains("解绑") -> "rebind"
            lower.contains("批量获取imei") || lower.contains("批量查imei") -> "batchimei"
            lower.contains("诊断") || lower.contains("diagnose") -> "diagnose"
            lower.contains("查询") || lower.contains("查卡") || lower.contains("query") -> "query"
            // 状态自检 + 续期（无卡号，需在 ICCID 检查前处理）
            lower.contains("续期") || lower.contains("renew") || lower.contains("刷新token") -> "renew"
            lower.contains("状态") || lower.contains("status") || lower.contains("自检") -> "status"
            else -> return false
        }

        // ---- 状态自检：用 basicInfo 真实验证 token 是否有效 ----
        if (op == "status") {
            try {
                val wv = CtwingWebViewHook.currentWebView()
                val whitelist = WhitelistStore.list()
                val webViewAlive = wv != null

                // 真实验证 token：用 basicInfo 探活（最轻量接口）
                val token = NativeHttp.cachedToken
                val selfCheckCard = CtwingFacade.selfCheckCard
                val idType = inferType(selfCheckCard)
                val tokenValid = if (token.isNullOrBlank()) {
                    false
                } else {
                    runCatching {
                        val body = NativeHttp.basicInfo(token, idType, selfCheckCard)
                        // basicInfo 成功返回 data 对象，而不是 code=401
                        !body.contains("\"code\":401")
                    }.getOrDefault(false)
                }

                // token 过期 → 强制重建换新 token
                if (!tokenValid && NativeHttp.cachedToken != null) {
                    send("⚠️ 登录态已过期，强制重建中…")
                    try {
                        val oldToken = NativeHttp.cachedToken ?: ""
                        CtwingFacade.forceRebuild(40_000L)
                        CtwingFacade.pullToken()
                        val newToken = NativeHttp.cachedToken ?: ""
                        val renewed = runCatching {
                            val body = NativeHttp.basicInfo(newToken, idType, selfCheckCard)
                            !body.contains("\"code\":401")
                        }.getOrDefault(false)
                        val sb = StringBuilder()
                        sb.append("✅ 台州电信物联网服务工具\n")
                        sb.append("· 后台服务：${if (webViewAlive) "正常" else "异常（WebView 丢失）"}\n")
                        sb.append("· 登录态：${if (renewed) "正常（已重建）" else "重建失败"}\n")
                        sb.append("· 旧 token：${maskToken(oldToken)}\n")
                        sb.append("· 新 token：${maskToken(newToken)}\n")
                        sb.append("· 白名单：${if (whitelist.isEmpty()) "未启用（不回复任何人）" else "已启用（${whitelist.size} 个会话）"}")
                        if (whitelist.isNotEmpty()) {
                            for (e in whitelist) {
                                sb.append("\n    ${e.name}（${if (e.isGroup) "群聊" else "私聊"}）")
                            }
                        }
                        send(sb.toString())
                        return true
                    } catch (e2: Exception) {
                        send("⚠️ 续期失败：${e2.message}")
                        return true
                    }
                }

                val tokenState = when {
                    token.isNullOrBlank() -> "无 token（需发送「续期」）"
                    tokenValid -> "正常"
                    !tokenValid -> "已过期（建议发送「续期」）"
                    else -> "未知"
                }
                val sb = StringBuilder()
                sb.append("✅ 台州电信物联网服务工具\n")
                sb.append("· 后台服务：${if (webViewAlive) "正常" else "异常（WebView 丢失）"}\n")
                sb.append("· 登录态：$tokenState\n")
                sb.append("· token：${maskToken(token)}\n")
                sb.append("· 白名单：${if (whitelist.isEmpty()) "未启用（不回复任何人）" else "已启用（${whitelist.size} 个会话）"}")
                        if (whitelist.isNotEmpty()) {
                            for (e in whitelist) {
                                sb.append("\n    ${e.name}（${if (e.isGroup) "群聊" else "私聊"}）")
                            }
                        }
                send(sb.toString())
            } catch (e: Exception) {
                send("❌ 状态查询失败：${e.message}")
            }
            return true
        }

        // ---- 批量获取 IMEI（中英文逗号分隔卡号，逐个查询后汇总） ----
        if (op == "batchimei") {
            try {
                val numbersPart = content.replaceFirst(
                    Regex("批量获取imei|批量查imei", RegexOption.IGNORE_CASE), "").trim()
                // 按分隔符分段，每段取第一个卡号（避免长数字串重叠匹配）
                val cards = parseCards(numbersPart)
                if (cards.isEmpty()) {
                    send("请提供至少一个卡号，例如：\n批量获取imei 8986032548200686692，19912345678")
                    return true
                }
                send("🔄 正在批量获取 ${cards.size} 张卡的 IMEI…")
                val token = NativeHttp.cachedToken
                if (token.isNullOrBlank()) {
                    send("⚠️ 无 token，请先发送「续期」刷新登录态")
                    return true
                }
                val results = mutableListOf<String>()
                for (card in cards) {
                    try {
                        val idType = inferType(card)
                        val body = NativeHttp.basicInfo(token, idType, card)
                        // 统一非台州卡检测
                        val nonTz = detectNonTaizhou(body)
                        if (nonTz != null) {
                            results.add("$card → $nonTz")
                            continue
                        }
                        // 先检查 API 级错误（code!=0 且有 msg），不混淆为"无IMEI"
                        val apiError = checkApiError(body)
                        if (apiError != null) {
                            results.add("$card → ❌ $apiError")
                            continue
                        }
                        val pair = extractImeisFromBasicInfo(body)
                        results.add("$card ${formatImeiPair(pair)}")
                    } catch (e: Exception) {
                        XposedBridge.log("$TAG batchimei $card failed: ${e.message}")
                        results.add("$card → 查询失败")
                    }
                }
                val sb = StringBuilder()
                sb.append("📱 批量IMEI（共 ${cards.size} 张）\n")
                results.forEach { sb.append("$it\n") }
                send(sb.toString().trimEnd())
            } catch (e: Exception) {
                send("❌ 批量查询失败：${e.message}")
            }
            return true
        }

        // ---- 解绑（自适应批量）：单个或多个卡号，逗号分隔 ----
        if (op == "rebind") {
            try {
                val numbersPart = content.replaceFirst(
                    Regex("解绑", RegexOption.IGNORE_CASE), "").trim()
                // 按分隔符分段，每段取第一个卡号（避免长数字串重叠匹配）
                val cards = parseCards(numbersPart)
                if (cards.isEmpty()) {
                    send("请提供至少一个卡号，例如：\n解绑 89860012345678901234，19912345678")
                    return true
                }
                send("🔄 已收到 ${cards.size} 个号码，开始解绑…")
                // ★ 前置 token 续期（不占 webViewMutex）：避免在 executeRebind 内部
                //   pullTokenOrRebuild 发现 token 过期 → 走完整 rebuild(40-60s) 持锁，
                //   把续期等其他命令全部堵死。现在 Batch 入口统一续一次，后面每张卡直接提。
                val tokenOk = quickTokenCheck()
                if (!tokenOk) {
                    send("🔄 登录态已过期，正在刷新…")
                    CtwingFacade.forceRebuild(40_000L)
                    CtwingFacade.pullToken()
                }
                val results = mutableListOf<String>()
                for (card in cards) {
                    val label = idTypeLabel(card)
                    try {
                        // ★ 解绑前先查归属地：非台州卡直接拒绝，不提交工单
                        val token = NativeHttp.cachedToken
                        if (!token.isNullOrBlank()) {
                            val idType = inferType(card)
                            val body = NativeHttp.basicInfo(token, idType, card)
                            // 非台州卡两种信号：① JSON 里错误码/归属地 ② 返回反爬 HTML（无 JSON）
                            val nonTz = detectNonTaizhou(body)
                            if (nonTz != null) {
                                results.add("$card（$label） → $nonTz")
                                continue
                            }
                        }
                        // 必须走 webViewMutex：operationCommit 和 queryCard/diagnoseCard
                        // 共用一个 WebView + 同一个全局变量 window.__dshResult，
                        // 不互斥会串扰（诊断拿到解绑的结果）。bug 复现于 2026-12-14。
                        val resultText = CtwingFacade.webViewMutex.withLock {
                            executeRebind(card)
                        }
                        results.add("$card（$label） → $resultText")
                    } catch (e: Exception) {
                        XposedBridge.log("$TAG rebind $card failed: ${e.message}")
                        results.add("$card（$label） → ❌ 解绑异常：${e.message}")
                    }
                }
                val sb = StringBuilder()
                sb.append("📱 解绑结果（共 ${cards.size} 个）\n")
                results.forEach { sb.append("$it\n") }
                send(sb.toString().trimEnd())
            } catch (e: Exception) {
                send("❌ 解绑失败：${e.message}")
            }
            return true
        }

        // ---- 续期：强制重建 OAuth 换全新 token（不是温和续期） ----
        if (op == "renew") {
            val oldToken = NativeHttp.cachedToken
            send("🔄 正在续期（强制刷新）…")
            try {
                CtwingFacade.webViewMutex.withLock {
                    CtwingFacade.forceRebuild(40_000L)
                    CtwingFacade.pullToken()
                }
                val newToken = NativeHttp.cachedToken
                val sb = StringBuilder()
                sb.append("✅ 续期完成\n")
                sb.append("· token：${maskToken(newToken)}")
                if (oldToken != null && newToken != null && oldToken != newToken) {
                    sb.append("\n· 变化：${oldToken.take(8)}… → ${newToken.take(8)}…（已刷新）")
                } else if (oldToken == newToken) {
                    sb.append("\n⚠️ token 未变化，建议稍后重试")
                }
                send(sb.toString())
            } catch (e: Exception) {
                send("❌ 续期失败：${e.message}")
            }
            return true
        }

        // 提取卡号（统一使用 parseCards 的精确匹配规则），查询/诊断只处理第一个
        val card = parseCards(content).firstOrNull()
        if (card == null) {
            send("请提供卡号（ICCID 8986 开头 19 位，或接入号 1 开头 13 位），例如：查询 89860012345678901234")
            return true
        }

        try {
            CtwingFacade.webViewMutex.withLock {
            when (op) {
                "query" -> {
                    val idType = inferType(card)
                    // 走 SPA service（sbu1 加密参数），不再走 NativeHttp 明文 GET
                    val raw = CtwingFacade.callServiceAndWait("queryCard", 
                        org.json.JSONObject().apply { put("id", card) }.toString())
                    // 统一非台州卡检测（所有操作都走，错误码/归属地双检）
                    val nonTz = detectNonTaizhou(raw)
                    if (nonTz != null) {
                        send(nonTz)
                        return@withLock
                    }
                    // 先检测业务错误（code!=0, data=null）——如"不在查询范围"
                    val errorMsg = raw?.let { extractQueryError(it) }
                    if (errorMsg != null) {
                        send("⚠️ 查询失败：$errorMsg")
                        return@withLock
                    }
                    val bestResp = raw?.let { extractBestResponse(it) }
                    if (bestResp != null) send(formatCardInfo(bestResp))
                    else send("⚠️ 查询未完成，请稍后重试或发送「续期」刷新登录态")
                }
                "diagnose" -> {
                    val idType = inferType(card)
                    // 走 NativeHttp GET（intelligentDiagnosis），跟 basicInfo 一样。
                    // SPA service intelegenceDiagnose 从未真正返回过数据
                    // （之前"成功"是串扰 bug 拿到了解绑结果，mutex 修好后暴露）。
                    val token = NativeHttp.cachedToken
                    if (token.isNullOrBlank()) {
                        send("⚠️ 无 token，请先发送「续期」刷新登录态")
                        return@withLock
                    }
                    val body = NativeHttp.diagnose(token, idType, card)
                    // 统一非台州卡检测
                    val nonTz = detectNonTaizhou(body)
                    if (nonTz != null) {
                        send(nonTz)
                        return@withLock
                    }
                    val errorMsg = checkApiError(body)
                    if (errorMsg != null) {
                        send("⚠️ 诊断失败：$errorMsg")
                        return@withLock
                    }
                    send(formatDiagnosis(body))
                }
            }
            } // withLock
            return true
        } catch (e: Exception) {
            XposedBridge.log("$TAG op=$op failed: ${e.message}")
            send("❌ 操作失败：${e.message}")
            return true
        }
    }

    // ------------------------------------------------------------------
    //  Formatting (best-effort; JSON structure is version-specific)
    // ------------------------------------------------------------------

    /** 解绑卡号类型中文标签。 */
    internal fun idTypeLabel(iccid: String): String = when (inferType(iccid)) {
        "msisdn" -> "接入号"
        "imsi" -> "IMSI"
        else -> "ICCID"
    }

    /**
     * 解绑核心逻辑：幂等 → pullToken → ensureReady → submit → 解析。
     * 统一走 SPA service（sbu1 加密），不再有 NativeHttp 明文死路。
     */
    internal suspend fun executeRebind(iccid: String): String {
        // 幂等：30s 内同一卡号不重复提交
        val lastTs = recentRebind[iccid]
        val now = System.currentTimeMillis()
        if (lastTs != null && (now - lastTs) < REBIND_IDEMPOTENT_WINDOW_MS) {
            return "⏳ $iccid 已提交解绑，请勿重复操作（${(REBIND_IDEMPOTENT_WINDOW_MS - (now - lastTs)) / 1000}s 后可重试）"
        }
        val idType = inferType(iccid)
        val payload = org.json.JSONObject().apply {
            put("type", idType)
            put("id", iccid)
            put("imei", "")
            put("source", "其他")
            put("orderNumber", "")
            put("sessionId", "")
            put("comment", "")
            put("bindType", "")
            put("file", org.json.JSONObject().put("ids", org.json.JSONArray()))
            put("operation", "JKCB")
        }.toString()
        XposedBridge.log("$TAG operationCommit: $payload")

        // callServiceAndWait 内部有 ensureReady
        val raw = CtwingFacade.callServiceAndWait("operationCommit", payload, 15_000L)

        XposedBridge.log("$TAG rebind raw(${raw.length}): ${raw.take(600)}")
        return try {
            var cur: Any = raw.trim()
            var guard = 0
            while (cur is String && guard < 6) {
                val t = cur.trim()
                if (!(t.startsWith("\"") || t.startsWith("{"))) break
                cur = org.json.JSONTokener(t).nextValue()
                guard++
            }
            val wrap = cur as? org.json.JSONObject ?: throw RuntimeException("not object after $guard peels")
            val bj: org.json.JSONObject? = when {
                wrap.has("status") && wrap.has("body") -> {
                    val bodyTok = wrap.opt("body")
                    when (bodyTok) {
                        is org.json.JSONObject -> bodyTok
                        is String -> {
                            var b: Any = bodyTok; var g2 = 0
                            while (b is String && g2 < 6) {
                                val bt = b.trim()
                                if (!(bt.startsWith("\"") || bt.startsWith("{"))) break
                                b = org.json.JSONTokener(bt).nextValue(); g2++
                            }
                            b as? org.json.JSONObject
                        }
                        else -> null
                    }
                }
                else -> wrap // NativeHttp raw format
            }
            if (bj == null) throw RuntimeException("no body obj")
            val bcode = bj.optInt("code", -1)
            val bdata = bj.optJSONObject("data")
            val opStatus = bdata?.optString("status", "") ?: ""
            val remark = bdata?.optString("remark", "") ?: ""
            val workId = bdata?.optString("id", "") ?: ""

            when {
                bcode == 401 -> {
                    recentRebind.remove(iccid)
                    "⚠️ 解绑失败：登录已过期\n💡 请发送「续期」刷新后重试"
                }
                bcode != 0 -> {
                    val msg = bj.optString("msg", "code=$bcode")
                    val isPermanent = isPermanentBusinessError(msg)
                    if (isPermanent) {
                        recentRebind[iccid] = System.currentTimeMillis()
                        "❌ 解绑失败：$msg"
                    } else {
                        recentRebind.remove(iccid)
                        "❌ 解绑失败：$msg\n💡 请稍后重试"
                    }
                }
                opStatus.contains("成功") -> {
                    recentRebind[iccid] = System.currentTimeMillis()
                    val sb = StringBuilder("✅ 解绑成功")
                    if (workId.isNotBlank()) sb.append("（工单：$workId）")
                    if (remark.isNotBlank()) sb.append("\n$remark")
                    sb.toString()
                }
                opStatus.contains("失败") -> {
                    recentRebind[iccid] = System.currentTimeMillis()
                    val sb = StringBuilder("❌ 解绑失败")
                    if (remark.isNotBlank()) sb.append("：$remark")
                    sb.toString()
                }
                else -> {
                    recentRebind[iccid] = System.currentTimeMillis()
                    val sb = StringBuilder("✅ 解绑已提交")
                    if (workId.isNotBlank()) sb.append("（工单：$workId）")
                    sb.append("\n⏳ 处理结果请稍后查询")
                    sb.toString()
                }
            }
        } catch (e: Exception) {
            XposedBridge.log("$TAG rebind parse failed: ${e.message}")
            if (raw.contains("\"code\":0")) {
                recentRebind[iccid] = System.currentTimeMillis()
                "✅ 解绑已提交成功"
            } else {
                recentRebind.remove(iccid)
                "⚠️ 解绑结果异常，请稍后重试"
            }
        }
    }

    /** CTROBF1 ciphertext marker (the API returns this when undecrypted). */
    private fun isCiphertext(s: String): Boolean =
        s.isNotEmpty() && (s[0] == '\u001e' || s.contains("CTROBF"))

    /** Infer card id type: msisdn (1x 11-13 digits), imsi (15 digits), else iccid. */
    internal fun inferType(id: String): String {
        var normalized = id
        if (normalized.length == 20 && normalized[0] == '8') normalized = normalized.substring(0, 19)
        return when {
            // 接入号：1 开头，恰好 13 位
            normalized.length == 13 && normalized[0] == '1' -> "msisdn"
            // ICCID：8986 开头，恰好 19 位
            normalized.length == 19 && normalized.startsWith("8986") -> "iccid"
            Regex("^\\d{15}$").matches(normalized) -> "imsi"
            else -> "iccid" // fallback
        }
    }

    /**
     * 检测 CTWing API 返回的业务级错误（code!=0 且 msg 有意义）。
     * 只匹配明确的错误场景（如"不在查询范围"），不拦截正常响应。
     * 返回 null 表示不是业务错误，继续正常解析。
     */
    internal fun extractQueryError(raw: String): String? {
        return try {
            var json = raw.trim()
            if (json.startsWith("\"") && json.endsWith("\"")) {
                json = json.substring(1, json.length - 1)
            }
            json = json.replace("\\\"", "\"")
            val root = org.json.JSONObject(json)
            val code = root.optInt("code", 0)
            val msg = root.optString("msg", "")
            val data = root.opt("data")
            if (code != 0 && msg.isNotBlank() && (data == null || data === org.json.JSONObject.NULL)) {
                // 友好化：去掉 CTWing 内部接口名前缀（如 "接口:prodInstQueryByAuth,返回结果:"），
                // 只留人话。两类实际 msg：
                //   有前缀 → "未查询到卡实例信息，目前仅提供5GCMP平台纳管的卡号查询"
                //   无前缀 → "您当前归属浙江省台州市，与该卡号授权范围不一致，无法进行查询！"
                val clean = msg.replace(Regex("接口:[^,]*,\\s*返回结果:\\s*"), "").trim()
                clean.replace("不在您的查询范围内", "非台州电信开卡")
            } else null
        } catch (_: Exception) { null }
    }

    /**
     * 判断解绑错误是否为「永久性业务错误」，即重试也不会改善。
     * 永久错误 → 保留幂等记录，防止用户无意义重复提交。
     * 临时错误（网络/超时/401）→ 清除幂等，允许立刻重试。
     */
    internal fun isPermanentBusinessError(msg: String): Boolean {
        val lower = msg.lowercase()
        return lower.contains("不在") || lower.contains("范围") ||
            lower.contains("非台州") || lower.contains("权限") ||
            lower.contains("授权") || lower.contains("上限") ||
            lower.contains("次数") || lower.contains("不属于") ||
            lower.contains("未在您") || lower.contains("亲，该")
    }

    /**
     * Parse service result JSON and return the most likely card-info body.
     * Prefers a JSON response (200) whose body is an object/array; skips
     * the 403 anti-bot HTML page.
     */
    internal fun extractBestResponse(raw: String): String? {
        return try {
            var json = raw.trim()
            if (json.startsWith("\"") && json.endsWith("\"")) {
                json = json.substring(1, json.length - 1)
            }
            json = json.replace("\\\"", "\"")
            XposedBridge.log("$TAG extractBestResponse json.len=${json.length}")
            val root = org.json.JSONObject(json)
            // Sync-XHR wrapper: {status: 200, body: "{...}"} — extract body field
            val bodyStr = root.optString("body", "")
            if (bodyStr.isNotBlank() && bodyStr.length > 10) {
                XposedBridge.log("$TAG extractBestResponse body.len=${bodyStr.length}")
                return bodyStr
            }
            // Old format: {data, diag, dom}
            val data = root.optJSONObject("data")
            if (data != null) {
                XposedBridge.log("$TAG extractBestResponse data OK")
                return data.toString()
            }
            val diag = root.optString("diag", "")
            if (diag.isNotBlank() && diag != "null") {
                XposedBridge.log("$TAG extractBestResponse diag.len=${diag.length}")
                return diag
            }
            val dom = root.optString("dom", "")
            XposedBridge.log("$TAG extractBestResponse dom.len=${dom.length}")
            if (dom.isNotBlank() && !dom.startsWith("no-root")) dom else null
        } catch (e: Exception) {
            XposedBridge.log("$TAG extractBestResponse failed: ${e.message}")
            null
        }
    }

    internal fun formatCardInfo(text: String): String {
        if (isCiphertext(text)) return "⚠️ 返回密文（CTROBF1），尚未解密。"
        if (text.contains(" | ") && !text.trimStart().startsWith("{")) {
            val sb = StringBuilder("📱 卡信息\n")
            for (part in text.split(" | ")) {
                if (part.isNotBlank()) sb.append("· $part\n")
            }
            return sb.toString().trimEnd('\n')
        }
        return runCatching {
            val root = org.json.JSONObject(text)
            val data = root.optJSONObject("data") ?: root
            val bio = data.optJSONObject("simBasicInfoRespVO") ?: data

            fun v(keys: String): String? {
                for (k in keys.split("|")) {
                    val x = bio.optString(k.trim(), "")
                    if (x.isNotBlank() && x != "null" && x != "-") return x
                }
                return null
            }

            val sb = StringBuilder()

            // ---- 客户 & 产品 ----
            val cust = v("custName")
            val product = v("productName")
            sb.append("📱 查询结果")
            if (cust != null) sb.append(" · $cust")
            if (product != null) sb.append(" · $product")
            sb.append("\n")

            // ---- 卡标识 ----
            line("接入号", v("msisdn|searchText"), sb)
            line("ICCID",  v("iccid"), sb)
            line("IMSI",   v("imsi"), sb)
            line("归属",   v("commonRegionName"), sb)
            data.optJSONObject("machineRebind")?.let { mr ->
                val bimei = mr.optString("bindImei", "")
                if (bimei.isNotBlank() && bimei != "null") line("绑定IMEI", bimei, sb)
                val lastImei = mr.optString("lastImei", "")
                if (lastImei.isNotBlank() && lastImei != "null") line("当前IMEI", lastImei, sb)
            }

            // ---- 卡状态 ----
            data.optJSONArray("scardMainStatusDOS")?.let { arr ->
                if (arr.length() > 0) {
                    val items = mutableListOf<String>()
                    for (j in 0 until arr.length()) {
                        val item = arr.optJSONObject(j) ?: continue
                        val proj = item.optString("project", item.optString("name", ""))
                        val concl = item.optString("operatorDefinitionStatusName", item.optString("conclusion", ""))
                        if (proj.isNotBlank() || concl.isNotBlank()) {
                            val icon = inferIcon(item.optString("status", ""), concl)
                            items.add(if (proj.isNotBlank()) "$proj：$concl $icon" else "$concl $icon")
                        }
                    }
                    if (items.isNotEmpty()) sb.append("${items.joinToString("；")}\n")
                }
            }

            // ---- 激活 & 网络 ----
            line("激活方式", v("activeWay"), sb)
            line("激活时间", v("activationTime|servActiveDate"), sb)
            line("生效时间", v("effectiveTime|servCreateDate"), sb)
            line("网络制式", v("networkType"), sb)
            v("apnName")?.let { appendApnDnn(it, sb) }
            line("断网状态", v("netBlockStatusName"), sb)
            line("断网类型", v("blockTypeName"), sb)
            line("卡形态",   v("cardPhysical"), sb)
            line("号码池",   v("poolNum"), sb)
            line("绑定类型", v("bindTypeName"), sb)

            // ---- 在线状态 ----
            data.optJSONObject("onlineStatus")?.let { os ->
                val parts = mutableListOf<String>()
                if (os.optString("onlineStatus", "0") == "1") parts.add("在线") else parts.add("离线")
                fun p(k: String, label: String) {
                    val x = os.optString(k, "")
                    if (x.isNotBlank() && x != "null") parts.add("$label $x")
                }
                p("ipv4Address", "IP")
                p("provName", "接入省")
                p("eventTime", "最近上线")
                if (parts.isNotEmpty()) sb.append("📶 ${parts.joinToString(" · ")}\n")
            }

            // ---- 机卡绑定详情 ----
            data.optJSONObject("machineRebind")?.let { mr ->
                val bc = mr.optString("conclusion", "")
                if (bc.isNotBlank() && bc != "null" && bc != "0") {
                    sb.append("机卡绑定：$bc\n")
                    val ji = mr.optString("judgment", "")
                    if (ji.isNotBlank() && ji != "0" && ji != "null") {
                        appendJudgment(ji, sb)
                    }
                }
            }

            sb.toString().trimEnd('\n')
        }.getOrElse {
            if (text.length > 500) "📱 查询结果（截断）：\n${text.take(500)}…" else "📱 查询结果：\n$text"
        }
    }

    // ==================================================================
    //  共用排版辅助
    // ==================================================================

    /** 长值智能换行：含分号或逗号且 >50 字符时，两两一组换行。 */
    private fun wrapLongValue(label: String, value: String, sb: StringBuilder) {
        val sep = when {
            value.contains(";") -> ";"
            value.contains(",") && value.length > 60 -> ","
            else -> null
        }
        if (sep == null) {
            sb.append("$label：$value\n")
            return
        }
        val parts = value.split(sep).map { it.trim() }.filter { it.isNotBlank() }
        sb.append("$label：\n")
        var i = 0
        while (i < parts.size) {
            if (i + 1 < parts.size) {
                sb.append("  ${parts[i]}$sep${parts[i + 1]}\n")
                i += 2
            } else {
                sb.append("  ${parts[i]}\n")
                i++
            }
        }
    }

    /** 单字段一行，若为 null 则跳过。 */
    private fun line(label: String, value: String?, sb: StringBuilder) {
        if (value == null) return
        wrapLongValue(label, value, sb)
    }

    /**
     * APN/DNN 专用：原始值形如
     * "APNOI:p1.wlw.mnc011.mcc460.gprs,定制APN业务类型:1,APN:ctnet,APN模板号:2,固定IP地址:,APN自动纠错:,..."
     * 拆成 key:value 对，空值跳过，两两一行。
     */
    private fun appendApnDnn(text: String, sb: StringBuilder) {
        // 逗号/分号/换行 统一拆成条目
        val items = text.split(Regex("[,;\\n]"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
        val pairs = mutableListOf<String>()
        for (item in items) {
            val kv = item.split(":", limit = 2)
            if (kv.size == 2) {
                val k = kv[0].trim()
                val vv = kv[1].trim()
                // 空值 / null / 0 跳过
                if (vv.isEmpty() || vv == "null" || vv == "0") continue
                pairs.add("$k:$vv")
            } else {
                pairs.add(item)
            }
        }
        if (pairs.isEmpty()) return
        sb.append("APN/DNN：\n")
        var i = 0
        while (i < pairs.size) {
            if (i + 1 < pairs.size) {
                sb.append("  ${pairs[i]}，${pairs[i + 1]}\n")
                i += 2
            } else {
                sb.append("  ${pairs[i]}\n")
                i++
            }
        }
    }

    /** 诊断图标：优先看 status，status 为空则通过 conclusion 关键字推断。 */
    private fun inferIcon(status: String, conclusion: String): String {
        return when {
            status == "绿色" -> "✅"
            status == "红色" -> "❌"
            status == "橙色" -> "⚠️"
            // ── status 无值 → conclusion 兜底 ──
            conclusion.contains("正常") || conclusion.contains("成功")
                || conclusion.contains("在用") || conclusion.contains("未断网") -> "✅"
            conclusion.contains("失败") || conclusion.contains("异常")
                || conclusion.contains("未知") || conclusion.contains("过期") -> "⚠️"
            else -> "·"
        }
    }

    /** 诊断项 judgment：<br/> 拆行；空值的 key:value 行跳过（达量断网等有一堆空字段）。 */
    private fun appendJudgment(text: String, sb: StringBuilder) {
        val withNewlines = text.replace("<br/>", "\n").replace("<br>", "\n")
        for (rawLine in withNewlines.split("\n")) {
            val lineText = rawLine.trim()
            if (lineText.isBlank()) continue
            if (lineText.contains(";")) {
                val parts = lineText.split(";").map { it.trim() }.filter { it.isNotBlank() }
                var i = 0
                while (i < parts.size) {
                    if (i + 1 < parts.size) {
                        sb.append("  ${parts[i]}；${parts[i + 1]}\n")
                        i += 2
                    } else {
                        sb.append("  ${parts[i]}\n")
                        i++
                    }
                }
            } else {
                // key：value 格式——值为空/0/null/- 就跳过，避免洪水般的空行
                val kv = lineText.split("：", limit = 2)
                if (kv.size == 2) {
                    val v = kv[1].trim()
                    if (v.isNotBlank() && v != "null" && v != "0" && v != "-") {
                        sb.append("  $lineText\n")
                    }
                } else {
                    sb.append("  $lineText\n")
                }
            }
        }
    }

    internal fun formatDiagnosis(json: String): String {
        XposedBridge.log("$TAG formatDiagnosis input(${json.length}): ${json.take(800)}")
        if (isCiphertext(json)) return "⚠️ 诊断结果返回密文，尚未解密。"
        return runCatching {
            val root = org.json.JSONObject(json)
            // 诊断 API 返回 {"code":0, "data":{...}}，先提取 data
            val data = if (root.has("data")) root.getJSONObject("data") else root
            val sb = StringBuilder()

            // ---- header: 基础信息在 simBasicInfoRespVO 里 ----
            val bi = data.optJSONObject("simBasicInfoRespVO")
            val cust = bi?.optString("custName", "") ?: ""
            val product = bi?.optString("productName", "") ?: ""
            sb.append("🔍 诊断报告")
            if (cust.isNotBlank()) sb.append(" · $cust")
            if (product.isNotBlank()) sb.append(" · $product")
            sb.append("\n")

            // ---- 诊断项：networkDisconnect / machineRebind / selfNetworkDisConnect / areaLimit / black ----
            // 每个都是 {project, conclusion, judgment, recommendations, status}
            val diagKeys = listOf("networkDisconnect", "machineRebind", "selfNetworkDisConnect", "areaLimit", "black")
            var hasDiag = false
            for (key in diagKeys) {
                val item = data.optJSONObject(key) ?: continue
                val project = item.optString("project", "")
                if (project.isBlank()) continue
                hasDiag = true
                val icon = inferIcon(item.optString("status", ""), item.optString("conclusion", ""))
                val conclusion = item.optString("conclusion", "—")
                sb.append("$project：$conclusion $icon\n")
                val judgment = item.optString("judgment", "")
                if (judgment.isNotBlank() && judgment != "0" && judgment != "null") {
                    appendJudgment(judgment, sb)
                }
                val rec = item.optString("recommendations", "")
                if (rec.isNotBlank() && rec != "无" && rec != "null") {
                    sb.append("  💡 $rec\n")
                }
            }

            // ---- SIM 卡状态数组 (scardMainStatusDOS) ----
            data.optJSONArray("scardMainStatusDOS")?.let { arr ->
                for (j in 0 until arr.length()) {
                    val item = arr.optJSONObject(j) ?: continue
                    val project = item.optString("project", "")
                    if (project.isBlank()) continue
                    hasDiag = true
                    val icon = inferIcon(item.optString("status", ""), item.optString("conclusion", ""))
                    val conclusion = item.optString("operatorDefinitionStatusName", item.optString("conclusion", "—"))
                    sb.append("$project：$conclusion $icon\n")
                    val judgment = item.optString("judgment", "")
                    if (judgment.isNotBlank() && judgment != "0" && judgment != "null") {
                        appendJudgment(judgment, sb)
                    }
                }
            }
            if (!hasDiag) sb.append("无诊断项\n")

            // ---- 卡标识 ----
            line("接入号", data.optString("msisdn", "").ifBlank { null }, sb)
            line("ICCID", data.optString("iccid", "").ifBlank { null }, sb)
            line("IMSI", data.optString("imsi", "").ifBlank { null }, sb)
            bi?.let {
                line("归属", it.optString("commonRegionName", "").ifBlank { null }, sb)
            }

            // ---- 在线状态 ----
            data.optJSONObject("onlineStatus")?.let { os ->
                val parts = mutableListOf<String>()
                fun o(k: String, label: String?) {
                    val v = os.optString(k, "")
                    if (v.isNotBlank() && v != "null") parts.add(if (label != null) "$label $v" else v)
                }
                if (os.optString("onlineStatus", "0") == "1") parts.add("在线") else parts.add("离线")
                o("ipv4Address", "IP")
                o("apnName", "APN")
                o("provName", "接入省")
                o("eventTime", "最近上线")
                if (parts.isNotEmpty()) sb.append("📶 ${parts.joinToString(" · ")}\n")
            }

            sb.toString().trimEnd('\n')
        }.getOrElse {
            if (json.contains(" | ") && !json.trimStart().startsWith("{")) {
                val sb = StringBuilder("🔍 诊断结果：\n")
                for (part in json.split(" | ")) if (part.isNotBlank()) sb.append("· $part\n")
                sb.toString().trimEnd('\n')
            } else {
                "🔍 诊断结果：\n${json.take(500)}"
            }
        }
    }

    /** token 脱敏：只显示前 8 位，其余用 … 隐藏，避免回复里泄露登录凭据。 */
    private fun maskToken(token: String?): String {
        if (token.isNullOrBlank()) return "（空）"
        return token.take(8) + "…（共 ${token.length} 位）"
    }

    /**
     * 从文本里提取所有卡号。顺序保持输入顺序。
     *
     * 硬规则（无须分隔符，直接用特征精确匹配）：
     *   ICCID：  8986 开头，恰好 19 位 → Regex("8986\\d{15}")
     *   接入号： 1    开头，恰好 13 位 → Regex("1\\d{12}")
     *
     * 先挖出所有 ICCID 并记录占位区间，再扫接入号时跳过已被 ICCID 覆盖的区域。
     */
    private fun parseCards(text: String): List<String> {
        val iccidPattern = Regex("8986\\d{15}")
        val accessPattern = Regex("1\\d{12}")

        val iccidMatches = iccidPattern.findAll(text).toList()
        val iccidRanges = iccidMatches.map { it.range }.toSet()

        val accessMatches = accessPattern.findAll(text)
            .filter { m -> iccidRanges.none { r -> m.range.first >= r.first && m.range.last <= r.last } }
            .toList()

        // 按出现顺序合并
        return (iccidMatches + accessMatches)
            .sortedBy { it.range.first }
            .map { it.value }
    }

    /**
     * 轻量 token 探活：用缓存 token 调一次 basicInfo，返回是否有效。
     * 不走 WebView / webViewMutex，纯 HTTP GET，最快 ~1s。
     * 用 selfCheckCard 作为探活卡号。
     */
    private suspend fun quickTokenCheck(): Boolean {
        val token = NativeHttp.cachedToken
        if (token.isNullOrBlank()) return false
        return runCatching {
            val card = CtwingFacade.selfCheckCard
            val idType = inferType(card)
            val body = NativeHttp.basicInfo(token, idType, card)
            !body.contains("\"code\":401") && !body.contains("账号未登录")
        }.getOrDefault(false)
    }

    /**
     * 检查 basicInfo 返回的 API 级错误（code!=0）。
     * 返回错误消息字符串；无错误（code=0 或缺 code 字段）返回 null。
     */
    private fun checkApiError(raw: String): String? {
        return try {
            val root = org.json.JSONObject(raw)
            val code = root.optInt("code", 0)
            if (code != 0) {
                val msg = root.optString("msg", "code=$code")
                msg.ifBlank { "code=$code" }
            } else null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 统一判断「非台州卡」：所有操作（查询/诊断/解绑/批量IMEI）都要走这个检查。
     *
     * 命中场景：
     *  1. 错误码 1009003xxx（授权范围不一致，如 1009003004）+ msg 含 范围/归属/授权 等关键词
     *  2. 成功返回里归属地 commonRegionName 非「台州」
     *  3. 反爬 HTML 页（isHtmlResponse，非台州卡 basicInfo 直接返回 HTML）
     *
     * ★ 注意不要把「查不到」误判为「非台州」：
     *   1009010004（未查询到卡实例，仅 5GCMP 纳管）≠ 非台州，
     *   卡号输错/未纳管也可能触发，交给下游 extractQueryError 直接展示原始错误。
     *
     * @return 非台州提示文案；是台州卡返回 null。
     */
    private fun detectNonTaizhou(raw: String): String? {
        // 0. 反爬 HTML 页 → 非台州（CTWing 对非授权卡直接返回 HTML 而非 JSON）
        if (isHtmlResponse(raw)) return "⚠️ 该卡非台州电信开卡（不在查询范围内）"
        // 1. 错误码 / 错误消息
        val apiErr = runCatching {
            var json = raw.trim()
            if (json.startsWith("\"") && json.endsWith("\"")) json = json.substring(1, json.length - 1)
            json = json.replace("\\\"", "\"")
            val root = org.json.JSONObject(json)
            val code = root.optInt("code", 0)
            val msg = root.optString("msg", "")
            if (code != 0) {
                val m = msg.lowercase()
                // 非台州卡信号：必须带明确的「地区/授权范围不一致」语义。
                //   - 1009003xxx = 授权范围/归属类（如 1009003004「授权范围不一致」）
                //   - msg 含 授权范围/不在您的查询范围/客户范围/非台州/归属/未在您
                // ★「查不到」≠「非台州」：1009010004「未查询到卡实例(仅5GCMP纳管)」
                //   是卡号有误/未纳管，不是地区不符，交给下游 extractQueryError 提示「查不到」。
                val nonTzByMsg = m.contains("不在您的查询范围") || m.contains("非台州")
                    || m.contains("授权范围") || m.contains("客户范围")
                    || m.contains("归属") || m.contains("未在您")
                val nonTzByCode = code in 1009003000..1009003999
                if (nonTzByMsg || nonTzByCode) {
                    // 尝试从错误消息里挖出卡所属地区，如「该物联网卡号属于杭州市」
                    val region = extractRegionFromMsg(msg)
                    val suffix = if (region != null) "（卡归属：$region）" else ""
                    return "⚠️ 该卡非台州电信开卡（不在查询范围内）$suffix"
                }
            }
            null
        }.getOrNull()
        if (apiErr != null) return apiErr

        // 2. 成功返回里的归属地
        return runCatching {
            var json = raw.trim()
            if (json.startsWith("\"") && json.endsWith("\"")) json = json.substring(1, json.length - 1)
            json = json.replace("\\\"", "\"")
            val root = org.json.JSONObject(json)
            val data = if (root.has("data")) root.optJSONObject("data") else root
            val bio = data?.optJSONObject("simBasicInfoRespVO") ?: data
            val region = bio?.optString("commonRegionName", "") ?: ""
            // 归属地为空无法判断，跳过；明确非台州才提醒
            if (region.isNotBlank() && !region.contains("台州")) {
                "⚠️ 该卡归属地非台州（$region）"
            } else null
        }.getOrNull()
    }

    /**
     * 判断响应是否为反爬 HTML 页而非 JSON。
     * 非台州卡走 NativeHttp basicInfo 时，CTT 反爬会返回 <html>...$_ts 而不是 JSON。
     * 此时解析 JSON 必然失败，但也意味着该卡不在授权范围（非台州卡）。
     */
    private fun isHtmlResponse(raw: String): Boolean {
        val t = raw.trimStart()
        return t.startsWith("<html") || t.startsWith("<!DOCTYPE") || t.contains("\$_ts")
    }

    /** 从 CTWing 错误消息里提取卡所属地区（如「属于杭州市」→「杭州市」）。 */
    private fun extractRegionFromMsg(msg: String): String? {
        val m = Regex("属于\\s*(\\S+?)(?:[，,。.]|\$)")
        return m.find(msg)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() && it != "台州" && it != "台州市" }
    }

    /**
     * 从 basicInfo 返回里提取 (bindImei, lastImei) 双值。
     * basicInfo 结构：{"code":0,"data":{"bindImei":"...","lastImei":"..."}}
     * 两者都为空时才返回 null。
     */
    private fun extractImeisFromBasicInfo(raw: String): Pair<String?, String?>? {
        return try {
            val root = org.json.JSONObject(raw)
            val data = root.optJSONObject("data") ?: return null
            val bind = data.optString("bindImei", "").takeIf { it.isNotBlank() && it != "null" && it != "-" }
            val last = data.optString("lastImei", "").takeIf { it.isNotBlank() && it != "null" && it != "-" }
            if (bind == null && last == null) null else Pair(bind, last)
        } catch (e: Exception) {
            XposedBridge.log("$TAG extractImeisFromBasicInfo failed: ${e.message}")
            null
        }
    }

    /**
     * 格式化 IMEI 对，返回单行或多行文本。
     * pair 为 null 或两值皆空 → "无IMEI"
     * 一致："→ 绑定/当前一致：xxx"
     * 不一致："→ ⚠️ 设备已更换！需解绑后重绑\n   绑定IMEI：xxx\n   当前IMEI：yyy"
     */
    private fun formatImeiPair(pair: Pair<String?, String?>?): String {
        if (pair == null) return "→ 无IMEI"
        val bind = pair.first
        val last = pair.second
        return when {
            bind != null && last != null && bind == last ->
                "→ 绑定/当前一致：$bind"
            bind != null && last != null ->
                "→ ⚠️ 设备已更换！需解绑后重绑\n   绑定IMEI：$bind\n   当前IMEI：$last"
            last != null ->
                "→ 当前IMEI：$last"
            bind != null ->
                "→ 绑定IMEI：$bind"
            else -> "→ 无IMEI"
        }
    }
}