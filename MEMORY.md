# 台州电信物联网服务工具 — 完整项目文档

> **⚠️ 每次开工必须从本文第一节开始读，逐节读完再动手。**

---

## 〇、一句话总纲

模块跑在**双开微信（user 999）**（2026-12-26 用户确认当前启用在双开 999）。关键词路由 → webViewMutex 串行化 SPA 调用 → 格式化回复。
**evaluateJavascript 的返回值永远可能是双重 JSON 转义的**，解析前必须 strip 外层引号 + `\"` → `"`。

**非台州卡统一提醒**：所有操作（查询/诊断/解绑/批量IMEI）都先过 `detectNonTaizhou(raw)`。
检测策略：
1. 错误码在 `1009003000..1009003999`（「授权范围不一致」类）→ 非台州（1009010004 等"未纳管"错误码**不**在此列，落到下游展示原始错误）
2. `commonRegionName` 非「台州」→ 非台州
3. 返回反爬 HTML（`isHtmlResponse`）→ 非台州
4. 从 msg 提取 `属于<地区>` 追加到提醒（如 `（卡归属：杭州市）`）
5. `extractQueryError` 清洗 CTWing 内部前缀 `接口:prodInstQueryByAuth,返回结果:`

---

## 一、环境速查

| 项 | 值 |
|----|----|
| 设备 | haotian Xiaomi 14 Pro（2410DPN6CC），KernelSU root |
| 主空间微信 | user 0（模块挂载目标）；双开微信 user 999 **不注入**（双开容器后台被冻结，勿再挂回去）|
| 模块包名 | `dev.example.autoreply`，LSPosed 挂到微信 |
| 自聊 wxid | `wxid_ds691p7o98fg21`（昵称 Trunk）|
| GitHub | `sleep1234/autoreply-webui`，master |
| ADB | `127.0.0.1:5555`（经常掉）|
| 代理 | `free.v2ray.proxy.VPN.fdroid`，SOCKS `127.0.0.1:10808` |

### 构建：云编译

```bash
cd /root/workspace/autoreply-webui
git add -A && git commit -m "fix: <desc>" 
git push   # remote 内嵌 GH token；gradle.properties 已移除代理（CI 直连）
# GitHub Actions → Artifacts → app-debug-apk
```

### 部署：手机 curl 下载

```bash
ART_ID=$(获取 artifact id)
adb connect 127.0.0.1:5555
adb shell "su -c 'curl -sL --retry 3 -o /data/local/tmp/app.apk \
  \"https://api.github.com/repos/sleep1234/autoreply-webui/actions/artifacts/$ART_ID/zip\" \
  -H \"Authorization: token <GH_TOKEN>\"'"
adb shell "su -c 'cd /data/local/tmp && unzip -o app.apk -d apk-out/ >/dev/null && pm install -r apk-out/app-debug.apk'"
# 杀主空间微信进程（模块挂 user 0）
adb shell "su -c 'for p in \$(ps -A -o PID,USER|grep u0|grep com.tencent.mm|awk \"{print \\\$1}\");do kill -9 \$p;done'"
# 等 5s 后启动（user 0！）
adb shell "am start -n com.tencent.mm/.ui.LauncherUI"
```

### 日志（无文件，全在 logcat）

⚠️ **必须用 `root_exec` 工具（Android 侧真 root，走 KernelSU 的 dsh-root-bridge），不能用 `adb shell su -c`（那是 DSH proot 假 root，抓不到模块日志）。**

```bash
# 正确：root_exec（LSPosedFramework / 模块 tag 都能看到）
root_exec "logcat -d 2>/dev/null | grep -E 'AutoReply|CTWing|TokenKeepAlive|LSPosedFramework.*autoreply' | grep -v findForHost | tail -60"

# 错误（不要用）：adb shell su -c（proot 假 root，看不到 LSPosed 日志）
# adb -s 127.0.0.1:5555 shell "su -c 'logcat -d ...'"  ← 禁止！
```

---

## 二、文件职责一览

### 模块结构（2026-12-26 多模块重构，对标 OKK 分层）

```
app/     APK 壳（manifest + xposed_init + 资源），依赖 loader，零 Kotlin 源码
panel/  Xposed 入口 MainHook + Compose 设置 UI（依赖 core）
core/    业务逻辑：ctwing/ hook/ trigger/ ui 数据层 WhitelistStore（不依赖 loader！）
```

| 文件 | 行数 | 职责 |
|------|------|------|
| `CtwingKeywordRouter.kt` | ~1050 | **命令路由 + 全部格式化 + 非台州检测**：status/renew/query/diagnose/rebind/batchIMEI + formatCardInfo/formatDiagnosis/executeRebind + detectNonTaizhou/isHtmlResponse/extractRegionFromMsg + parseCards/extractQueryError/extractBestResponse/checkApiError |
| `CtwingFacade.kt` | ~520 | **SPA 交互层**：pullToken/callServiceAndWait/ensureReady/forceRebuild/waitForSpaReady/waitForCtwingReady + webViewMutex/rebuildMutex |
| `CtwingWebViewHook.kt` | ~910 | **WebView 生命周期**：findForHost/steal/inject/evaluateJsForResult/forceReinject/finishAllShells + hookKeepAlive（阻断 onPause/onStop） |
| `WebViewPool.kt` | ~330 | **透明 overlay 池**：TYPE_APPLICATION_OVERLAY + alpha=0 承载 CTWing WebView；create（自建，已证失败）/steal（偷取，实际在用）/onResume/reset |
| `CtwingJsInjector.kt` | ~730 | **注入 SPA 的 JS payload**：定义 `window.__ctwing = {queryCard,operationCommit,...}` |
| `NativeHttp.kt` | ~150 | **纯 HTTP GET**：basicInfo/diagnose/queryCard，token 持久化 |
| `MainHook.kt` | ~260 | **入口**（loader）：handleLoadPackage + 消息捕获 + CTWing delay |
| `TokenKeepAlive.kt` | ~105 | **保活**：30s tick + 30min 刷新 + JS 探针（检测 sandbox 被杀） |
| `BufferedMessageTrigger.kt` | ~50 | **消息去重**：1.5s debounce + 5s max-wait |
| `SettingsActivity.kt` | 新 | **设置面板**（loader）：独立 Compose Activity（桌面图标入口）+ 微信内底部面板 overlay 共用 `SettingsScreen`；白名单页含「添加会话」勾选模式 |
| `WhitelistLauncher.kt` | panel/ui | **设置面板入口 facade**：`showSettingsPicker` 注入微信视图层级渲染 SettingsScreen（微信内弹出，不离开微信）|
| `PopupMenuHook.kt` | panel/hook | **+菜单注入**：微信首页「+」菜单加白名单入口 |

---

## 三、请求/回复架构（完整数据流）

### 3.1 消息入口

```
微信收到消息
→ WeChatHook 捕获 message INSERT
→ BufferedMessageTrigger (1.5s debounce / 5s max-wait)
→ MainHook.onFlush
→ CtwingKeywordRouter.tryHandle(msg)
    ├─ 剥离 wxid: 前缀 + @昵称
    ├─ lower() + contains 匹配关键词 (优先级: 解绑 > 批量获取imei > 诊断 > 查询 > 续期 > 状态)
    └─ 提取卡号 parseCards(content): ICCID=8986\d{15}, 接入号=1\d{12}
```

### 3.2 各命令完整链路

#### 状态 (status)
```
NativeHttp.basicInfo(token, iccid, selfCheckCard)  ← HTTP GET，不走 WebView
→ 失败: forceRebuild + pullToken → 重试
→ 成功: 拼状态卡 (后台/登录态/token/白名单)
```

#### 续期 (renew)
```
webViewMutex.withLock {
    forceRebuild(40s)     ← reloadOAuthOnPool → waitForSpaReady(URL检查) → waitForCtwingReady(__ctwing检查)
    pullToken()           ← evaluateJavascript 读 cookie ACCESS_TOKEN
}
→ 回复: ✅ 续期完成 + 新旧 token 对比
```

#### TokenKeepAlive 探针
```
每 30s tick：
  findForHost("tywlonestop.ctwing.cn")
    → null? forceRebuild
    → 命中? evaluateJsForResult("(function(){return 'pong';})()", 3s)
        → 失败? X5 sandbox 进程已被 Android 杀 (V8 死了但 Java 壳活着)
          → 立即 forceRebuild (2026-12-21)
        → 成功? 真正存活，满 30 分钟才刷新 token
```

#### 查询 (query)
```
webViewMutex.withLock {
    callServiceAndWait("queryCard", '{"id":"8986..."}')
        ├─ ensureReady(20s): findForHost → URL 在 web-apps/ → forceReinject → waitForCtwingReady
        ├─ fireJs("window.__ctwing.queryCard('...')")
        └─ pollDshResult() 每 1s 轮询 window.__dshResult
}
→ ★ detectNonTaizhou(raw)       ← 非台州检测（最优先）
→ extractQueryError(raw)         ← 检测 code≠0 业务错误 (需先 strip 双重转义!)
→ extractBestResponse(raw)       ← 提取 {status,body} wrapper 或 data/diag/dom
→ formatCardInfo(bestResp)
```

#### 诊断 (diagnose)
```
webViewMutex.withLock {
    NativeHttp.diagnose(token, iccid, id)
}
→ ★ detectNonTaizhou(body)       ← 非台州检测（最优先）
→ checkApiError(body)             ← code≠0 错误
→ formatDiagnosis(body)
    ├─ root.getJSONObject("data")  ← 必须! data 在 code:0 下面
    ├─ 诊断项 (diagKeys): networkDisconnect/machineRebind/selfNetworkDisConnect/areaLimit/black
    ├─ SIM 状态数组: scardMainStatusDOS
    ├─ 图标: inferIcon(status, conclusion) → 位置: project：conclusion icon
    ├─ judgment: <br/> 拆行 → key:value 空值跳过
    └─ 在线状态: onlineStatus
```

#### 解绑 (rebind)
```
parseCards → 回复"已收到 N 个号码"
前置 quickTokenCheck() ← 在 webViewMutex 外! NativeHttp.basicInfo 探活
→ 过期: forceRebuild + pullToken

for each card:
    ↓ ★ 解绑前置 basicInfo 非台州检测（在 executeRebind 外，不占 mutex）
    ├─ basicInfo(token, idType, card)
    ├─ detectNonTaizhou(body)  ← JSON 里错误码/归属地
    │   └─ isHtmlResponse(body) ?  ← 返回反爬 HTML 也是非台州信号
    │   → 命中: 直接拦截，跳过 operationCommit
    │
    └─ webViewMutex.withLock { executeRebind(card) }
        ├─ 幂等检查 (30s 窗口)
        ├─ callServiceAndWait("operationCommit", payload, 15s)
        └─ 解析: {status,body:{code,data:{status,remark}}}
```

#### 批量IMEI (batchIMEI)
```
for each card:
    ├─ basicInfo(token, idType, card)
    ├─ ★ detectNonTaizhou(body)   ← 非台州检测
    ├─ checkApiError(body)         ← code≠0 错误
    └─ extractImeisFromBasicInfo(body)
```

---

## 三·五、锁屏/后台重建机制（重要！别再说「锁屏起不来」）

**结论：锁屏、灭屏、Doze 状态下 WebView 重建完全可行，这是整套设计的核心目的。** 之前我口头推断「锁屏下 X5 沙箱起不来导致 40s 超时」是**没有日志证据的猜测**，不要采信。

### 为什么锁屏下也能重建

| 机制 | 实现位置 | 作用 |
|------|---------|------|
| `acquireWakeLock()` | CtwingFacade L469 | `PARTIAL_WAKE_LOCK`（50s），锁屏下强制保持 CPU 不休眠，WebView JS 引擎可继续跑 fetch/回调 |
| `rebuildH5()` | CtwingFacade L374 | `startActivity(MMWebViewUI)` + `FLAG_ACTIVITY_NO_USER_ACTION`(65536) + `NEW_DOCUMENT`+`MULTIPLE_TASK` → 从不把任务切前台、不触发输入 |
| 透明 overlay | WebViewPool L180 | `TYPE_APPLICATION_OVERLAY` + `alpha=0.0f` + `FLAG_NOT_TOUCHABLE/NOT_FOCUSABLE` → 全屏不可见层，WebView 住里面，脱离 Activity 生命周期 |
| `onResume()` 手动激活 | WebViewPool L289 | steal 后主动调 `wv.onResume()` 激活 X5 渲染，不依赖 Activity 前台 |
| `hookKeepAlive` | CtwingWebViewHook L160 | 阻断 CTWing WebView 的 `onPause/pauseTimers/onStop` 及 MMWebViewUI 的 `onPause/onStop`，防 JS 冻结级联 |
| `moveTaskToBack` | CtwingWebViewHook L694/721 | onResume 静默把 MMWebViewUI 任务切后台，用户无感 |
| `preInitH5` | MainHook L227 + CtwingFacade L300 | 微信启动 8s 后趁屏幕亮偷取 WebView 进池；之后锁屏查询直接用池内 WebView |

### 重建完整链路（`rebuildAndWait`）

```
forceRebuild / preInitH5 / TokenKeepAlive tick
→ rebuildMutex.withLock {
    二次检查 findForHost（等锁期间可能已被修好）
    → acquireWakeLock()            ← 锁屏不冻结 CPU
    → resetForRebuild() / WebViewPool.reset()
    → rebuildH5()                  ← startActivity(NO_USER_ACTION) 静默开 OAuth 页
    → 每 3s poll findForHost       ← loadUrl hook 检测到 CTWing URL → steal 进 overlay
    → 找到 → ok=true
    → 超时 → finishAllShells() 清僵尸壳
  }
```

### 关键事实速记
- **自建 WebView（`WebViewPool.create`）已证失败**：`pinus.sdk.WebView` 裸 new + addView 会在布局时 NPE（reflectInterface 委托必须先由微信 MMWebViewUI 初始化流程注入）。实际走的是 **steal 偷取**路径（MainHook L223-226 有明确结论注释）。
- **steal 不能 detach-reattach**：WebView 已在 overlay 里就跳过（`stealMain` L244 的 `v.parent === poolView` 检查），否则会打断 X5 binder 通道，evaluateJavascript 的 ValueCallback 永不触发。
- 那次锁屏 OAuth 超时（~40s）是**偶发网络抖动 / X5 内核冷启动慢**，不是锁屏本身，别归因错。

---

## 四、evaluateJavascript 双重转义（核心陷阱）

### 关键陷阱：WebView 假存活（僵尸 WebView）

```
现象：运行久了 evaluateJavascript 超时，重启微信才恢复
根因：X5 的 sandboxed renderer 进程 (xweb_sandboxed_process_0)
      被 Android 杀掉后，Java WebView 对象还活着，
      getUrl() 仍返回缓存的 web-apps/ URL —— 但 V8 引擎已经没了。
      旧代码只靠 findForHost(URL 命中) 判定存活 → 误判为 alive，
      TokenKeepAlive 永不 rebuild，命令 fireJs 后 callback 永不触发 → 超时。

修复（2026-12-21）：
  1. TokenKeepAlive.tick() 在 findForHost 命中后，再发 'pong' 探针
     (evaluateJsForResult 3s 短超时) 验证 V8 真活着。
     探针失败 → 视为 dead → forceRebuild。
  2. CtwingFacade.ensureReady() 里 waitForCtwingReady 失败
     （URL 正确但 __ctwing 探不到）→ fallback 到 rebuildAndWait，
     不再直接 return false。
```

### 现象
调用 `evaluateJavascript("window.__ctwing.queryCard('...')", callback)` 后，callback 收到的字符串是**外层 JSON 包装**：

```
实际 callback 收到: "{\"code\":1009010004,\"data\":null,...}"
                                        ↑ 带反斜杠转义

期望的原始值:      {"code":1009010004,"data":null,...}
```

### 为何必现
X5/Chromium 的 `evaluateJavascript` 的 `ValueCallback<String>` **总是**把 JS 返回值用 `JSON.stringify()` 再包一层。

### 必须这样做
```kotlin
var json = raw.trim()
if (json.startsWith("\"") && json.endsWith("\"")) {
    json = json.substring(1, json.length - 1)
}
json = json.replace("\\\"", "\"")
val root = JSONObject(json)
```

### 受影响函数
| 函数 | 文件 | 状态 |
|------|------|------|
| `extractBestResponse()` | CtwingKeywordRouter | ✅ 已 strip |
| `extractQueryError()` | CtwingKeywordRouter | ✅ 已 strip（2026-12-17） |
| `detectNonTaizhou()` | CtwingKeywordRouter | ✅ 已 strip |
| `pullTokenRaw()` | CtwingFacade | ✅ JSONTokener 容错 |
| `pollDshResult()` | CtwingFacade | 返回原始值（上层处理） |
| `executeRebind()` | CtwingKeywordRouter | ✅ JSONTokener 多层 unpeel |

**⚠️ 新增调用 evaluateJavascript 或 pollDshResult 返回值时，必须先 strip 再解析 JSON！**

---

## 五、查询/诊断回复格式化规则

### formatCardInfo (查询)
```
行序: header → cardID → machineRebind(IMEI) → scardMainStatusDOS → 激活/网络 → APN/DNN → 在线状态 → 机卡绑定
```
- **SIM 状态**: `project：conclusion icon`（如 `SIM卡状态：在用 ✅`）
- **APN/DNN**: 专用 `appendApnDnn()` — 拆 `,;\\n` 成 key:value，空值跳过，两两一行
- **图标位置**: 结论后面（`conclusion icon`）
- **机卡绑定**: conclusion 为 `0`/null 时不输出

### formatDiagnosis (诊断)
```
header(cust+product) → 5项单项诊断 → scardMainStatusDOS → cardIDs → 在线状态
```
- **图标位置**: `项目：结论 icon`（非 `icon 项目：结论`）
- **judgment 空值跳过**: `key：value` 中 value 为空/0/null/- 不显示
- **inferIcon 兜底**: conclusion 含 正常/成功/在用/未断网→✅, 失败/异常/未知/过期→⚠️

### 图标映射 inferIcon()
```
status="绿色" → ✅
status="红色" → ❌  
status="橙色" → ⚠️
status 为空时 → 看 conclusion 关键词
正常/成功/在用/未断网 → ✅
失败/异常/未知/过期 → ⚠️
其他 → ·
```

---

## 六、SPA service 调用链

### callServiceAndWait(method, argJson, timeoutMs) 
```
1. ensureReady(20s)
   ├─ findForHost("tywlonestop.ctwing.cn")
   ├─ URL 含 web-apps/ 且非 wxLogin → forceReinject → waitForCtwingReady
   │   └─ 轮询 "(window.__ctwing && typeof window.__ctwing.queryCard==='function')?'ok':'no'"
   └─ 否则 → 等 3s 重检查，仍不行 → rebuildAndWait

2. acquireWakeLock (PARTIAL, 50s)

3. fireJs("window.__ctwing.${method}('${escaped}')")

4. pollDshResult(): 每 1s 轮询 window.__dshResult，直到结果 >20 字符

5. 空结果重试一次 (delay 1s + 再 poll 一轮)

6. releaseWakeLock
```

### ensureReady 关键时序
```
续期后立即查询的场景：
forceRebuild → reloadOAuthOnPool (loadUrl OAuth)
→ waitForSpaReady (轮询 URL 回到 web-apps/)  ← URL 就绪
→ pullToken 成功

→ 查询: ensureReady 被调用
→ findForHost 命中，URL 在 web-apps/
→ forceReinject(wv)  ← evaluateJavascript 异步注入 __ctwing
→ waitForCtwingReady(wv, 10s)  ← ★ 关键！轮询等 __ctwing.queryCard 可调用
    → 失败? fallback 到 rebuildAndWait（2026-12-21 修复：不再直接 return false）
→ fireJs 成功
```

---

## 七、并发模型与锁

### 两种锁
```
webViewMutex (Mutex)    — 串行化所有 SPA service 调用
rebuildMutex (Mutex)    — 串行化 WebView 重建
```

### 锁顺序（严格单向）
```
webViewMutex → rebuildMutex     ✅ 允许
rebuildMutex 单独                ✅ 允许 (TokenKeepAlive)
rebuildMutex → webViewMutex     ❌ 死锁！
```

### 解绑的特殊处理
```
收到解绑命令
├─ parseCards() → 回复"已收到 N 个号码"
│
├─ quickTokenCheck()           ← ★ 在 webViewMutex 外！
│   └─ NativeHttp.basicInfo 测 token
│       → 过期: forceRebuild(40s) + pullToken
│
├─ for each card: basicInfo + detectNonTaizhou  ← ★ 也在 mutex 外！
│   └─ 非台州直接拦截，不后续 operationCommit
│
└─ webViewMutex.withLock { executeRebind(card) }
```
**为什么不能放 mutex 里？** forceRebuild 需 40-60s + basicInfo 每张卡 ~1s，持锁期间所有命令卡死。

---

## 八、非台州卡统一检测

### detectNonTaizhou(raw) — 三层检测

```kotlin
// 第 1 层：错误码 + 错误消息
code != 0 且 (code 前缀 1009xxx 或 msg 含授权范围/客户范围/归属/5GCMP/非台州/未在您)
→ ⚠️ 该卡非台州电信开卡（不在查询范围内）（卡归属：<extractRegionFromMsg>）

// 第 2 层：成功返回里的归属地
data.simBasicInfoRespVO.commonRegionName 非「台州」
→ ⚠️ 该卡归属地非台州（<region>）

// 第 3 层（仅解绑路径）：isHtmlResponse(body)
basicInfo 返回 <html>...$_ts 反爬页面（非 JSON）
→ ⚠️ 该卡非台州电信开卡（不在查询范围内）
```

### 错误码覆盖（不要逐个穷举，用前缀 + 关键词双保险）

```
code 前缀: 1009003000..1009003999  ← 覆盖所有 1009003xxx 变体
显式: code == 1009010004           ← 5GCMP 未纳管

msg 关键词: 5gcmp / 未查询到卡实例 / 不在您的查询范围 / 非台州
            / 授权范围 / 客户范围 / 归属 / 未在您
```

### extractRegionFromMsg(msg)
```kotlin
Regex("属于\\s*(\\S+?)")  → 提取「杭州市」等
// 排除 台州/台州市（台州卡会走正常流程）
```

### isHtmlResponse(raw)
```kotlin
trimStart().startsWith("<html") || .startsWith("<!DOCTYPE") || .contains("\$_ts")
// $_ts 是 CTT 反爬标记（注意 Kotlin 字符串模板转义: "\$_ts"）
```

### 当前所有接入点

| 操作 | 检测位置 | 结果 |
|------|---------|------|
| 查询 | callServiceAndWait 返回 raw 后 | 非台州 → 直接回复，不格式化 |
| 诊断 | NativeHttp.diagnose 返回 body 后 | 同上 |
| 解绑 | 每张卡 basicInfo 返回后（mutex 外）| 拦截后跳过 operationCommit |
| 批量IMEI | 每张卡 basicInfo 返回后 | 标记该卡非台州 |

---

## 九、卡号提取 parseCards()

```kotlin
ICCID:  Regex("8986\\d{15}")   // 8986 开头，恰好 19 位
接入号: Regex("1\\d{12}")      // 1 开头，恰好 13 位
```
顺序保持输入顺序。ICCID 覆盖的区域不再被接入号匹配（去重）。

---

## 十、已知问题清单

| # | 问题 | 状态 |
|---|------|------|
| 1 | CTWing 回复有人工延迟 2~5s | 已去掉（2026-12-21）并真机验证「果然很快」：`MainHook.kt` 两处 `(2_000L..5_000L).random()` 全删（①CTWing 关键词路由分支 ②帮助/默认回复分支），另加了「秒回🔄已收到」即时回执。**以后不要再加人工 delay** |
| 2 | 黑名单:已订购无图标（用户确认不改）| 不改 |
| 3 | 覆盖安装后必须 kill -9 双开进程，**并验证主进程注入**：kill 后 LSPosed 可能漏注入主进程（只注入 appbrand1 等子进程），表现为发命令无反应。⚠️ 验证注入**不能**用 `grep autoreply /proc/PID/maps`（模块从 LSPosed 路径加载，maps 不含 autoreply 字面量，会误报 NOT INJECTED）。**正确判据**：`root_exec "logcat -d | grep <pid> | grep dev.example.autoreply"` 有无输出 | 已知 |
| 4 | 本机到 GitHub TLS 经常断（需走 10808 代理 push）| 已知 |
| 5 | Maven Central 偶尔 429 限流导致 CI 失败 | 重新触发即可 |
| 6 | `$_ts` 是 Kotlin 字符串模板关键字 — isHtmlResponse 里必须转义 `"\$_ts"` | 已修复（2026-12-17） |
| 7 | CTWing 非台州错误码有 1009003003/1009003004/1009010004 等多种，不能穷举 | 已改前缀匹配（2026-12-17） |
| 8 | WebView 运行久了带病活（X5 sandbox 被杀但 Java 壳还在，TokenKeepAlive 误判存活） | 已修复：JS 探针验证 V8 存活 + ensureReady fallback（2026-12-21） |
| 9 | `1009010004`（5GCMP 未纳管）被误判为"非台州"——卡号输错/未纳管也触发该码，语义≠授权范围不一致 | 已修复（2026-12-21）：detectNonTaizhou 仅按 `1009003000..1009003999` 判定非台州；1009010004 落到下游展示原始错误，并清洗 `接口:prodInstQueryByAuth,返回结果:` 前缀。真机验证：8986111920703322038→"查询失败：未查询到卡实例信息…"；8986112520308954891→"非台州" |
| 10 | 「微信后台时群里 @ 不操作，切前台才操作」——不是代码问题，是**双开容器（user 999）后台被 HyperOS 冻结/限流**：push 进程收到消息后主进程不响应，消息积压，切前台解冻才批量写库触发 hook | 已解决（2026-12-23）：模块改挂主空间 user 0，主空间微信后台调度正常，后台 1.5s 内实时入库+回复（logcat 证据：message INSERT → debounce fire → CTWing reply 全程 <3s，且前台是 u999 双开、u0 主空间在后台）。**结论：以后模块必须挂主空间，双开后台必冻，勿再回退** |
| 11 | 多模块重构（2026-12-26）CI 连续失败：core 的 `PopupMenuHook` 引用了 loader 的 `WhitelistLauncher`，违反「core 不依赖 loader」分层 | 已修复（commit 09e1b94）：PopupMenuHook → loader/hook，WhitelistLauncher → loader/ui。**教训：跨模块引用 UI/启动类（Activity、Launcher）必须先归到 loader，core 只放纯业务逻辑** |
| 12 | 「自动回复白名单」菜单入口的三种方案先后走错：①跳独立 Activity → 双开进程里 `Activity class {com.tencent.mm/dev.example...} does not exist`（类名被解析到微信包内）；②补全包名后跳 Activity → 用户指出「跳到模块应用里去了」，要**微信内直接弹出**；③TYPE_APPLICATION_OVERLAY 系统浮窗 → 返回键不关面板、微信却收到返回；退出到桌面手势后面板还浮在上层，用户判定「像浮窗不像微信内打开」 | 已修复（commit be7d427）：注入微信 Activity 的 `android.R.id.content` 视图层级 + hook dispatchKeyEvent/onBackPressed 消费返回 + onDestroy 随微信销毁。**教训：微信内 UI 一律注入微信视图层级，不要 startActivity、不要系统浮窗** |
| 13 | 现代化白名单页把旧「添加会话」功能弄丢了（只显示已选白名单，无法从微信 DB 勾选添加） | 已修复（commit f07bd6c）：白名单页加「添加会话」按钮 → `ConversationPicker` 勾选模式，`WhitelistLauncher.queryConversationsBlocking()` 后台查 `WeDatabaseApi.queryConversations()`，勾选后合并进 WhitelistStore。**教训：重构 UI 时先盘点旧页面的全部功能再动手** |
| 14 | 注入微信视图层级后 BACK 键无脑关整个面板——用户在「添加会话」子页面按返回应回到白名单主页，实际直接全关了 | 已修复（commit f71c0fd）：`WhitelistLauncher.backHandler` 由 Compose 层注册——子页面注册 `{ pickerMode=false; true }` 消费返回回上级，根页面注册 null → 外层 dismissPicker 关面板。**教训：hook Activity dispatchKeyEvent 消费返回时，必须让面板内部决定层级语义，外层只兜底关闭** |
| 15 | 「添加会话」页勾选后没有保存按钮——嵌套 Scaffold（外层 SettingsScreen + 内层 ConversationPicker）的 topBar/bottomBar 在注入面板里不渲染，只剩列表内容 | 已修复（commit 327ef2f）：picker 模式由 SettingsScreen **顶层直接渲染**（if pickerMode { ConversationPicker(); return }），不再套外层 Scaffold；ConversationPicker 纯 Column 布局（顶栏 Row + 搜索框 + LazyColumn weight(1f) + 底部按钮行）。**教训：注入微信的 Compose 面板里避免任何嵌套 Scaffold，内层 Scaffold 的 chrome 可能不渲染；需要切换子页面就在顶层 if 分支直接渲染** |

---

## 十一、Git 操作与 push

```bash
# 正常推送（本机到 GitHub 经常 TLS 断）
git -c http.proxy=http://127.0.0.1:10808 -c https.proxy=http://127.0.0.1:10808 push origin master

# Remote（已配 token 免密码）
# https://sleep1234:<GH_TOKEN>@github.com/sleep1234/autoreply-webui.git
```

---

**★ 设置面板浮层（2026-12-26 最终方案，commit be7d427）**：`WhitelistLauncher.showSettingsPicker` 把 ComposeView `addView` 到微信 Activity 的 `android.R.id.content`（**注入微信自己的视图层级**），**不是** TYPE_APPLICATION_OVERLAY 系统浮窗。行为差异（用户实测对比参考仓库）：①返回键：Xposed hook 宿主 Activity 的 `dispatchKeyEvent`/`onBackPressed`，面板显示时消费 BACK 先关面板，关闭后正常透传微信；②退出到桌面手势：面板是 DecorView 子视图，随 Activity onDestroy 一起销毁，整个微信退到桌面。**教训：微信内 UI 必须注入微信视图层级，系统浮窗在返回键/手势语义上和微信完全脱节，用户一眼能看出是浮窗**

| 16 | 仓库名 `autoreply-webui` 误导（webui 早已废弃）；模块名 `app`/`loader` 不达意；WhititelistLauncher 400+ 行混杂注入/BACK/DB 三职责；FIX_*.md 散在根目录 | 已重构（commit 28e9ba4→e47580e）：GitHub 仓库与本地目录改名 `autoreply`（旧链接自动重定向）；模块 `app→module`（APK 壳）、`loader→panel`（面板层）；loader 拆为 `panel/PanelInjector.kt`（注入+生命周期 hook）、`panel/BackRouter.kt`（BACK 层级）、`db/WeChatDb.kt`（会话查询）、`ui/SettingsScreen+WhitelistTab+ConversationPicker+AboutTab` 四文件；`WhitelistLauncher` 瘦身为 facade 保持调用方 API 不变；文档收进 `docs/`。**教训：①gradle 模块改名后 APK 文件名同步变（app-debug.apk→module-debug.apk），CI artifact 路径和 install 脚本都要同步；②settings.gradle.kts 的 rootProject.name 也要一起改；③core 的 WhitelistStore 被 core/panel 共用，不能挪进 panel（依赖反转）** |

> 最后更新: 2026-12-26（picker 顶层渲染修复 + 仓库更名 autoreply + 三模块重组，实测通过）