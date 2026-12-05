# 天翼物联一站式服务工具 — 技术架构文档

> 更新：2026-12-05 | 微信 8.0.76 | Xiaomi 14 Pro KernelSU | sbu1 加密通道

---

## 一、整体架构

```
┌─────────────────────────────────────────────────────────────────┐
│  MainHook (Xposed entry)                                         │
│    ├─ TinkerGuard: 热更新清理                                     │
│    ├─ 进程路由: 主进程→引擎, xweb/tools→WebView hook               │
│    ├─ DexKit 加载 libdexkit.so                                    │
│    │                                                              │
│    ├─ WeChatHook: WCDB insertWithOnConflict → message 表捕获     │
│    │    └→ IncomingMessage(msgSvrId, type, talker, content,       │
│    │        isSend, createTime, lvBuffer)                         │
│    │                                                              │
│    ├─ BufferedMessageTrigger (1.5s 聚合, 5条上限, 5s 最大等待)     │
│    │    └→ onFlush: 去重 → 白名单 → @过滤 → CTWing路由 → 兜底回复  │
│    │                                                              │
│    ├─ PopupMenuHook: "+"菜单注入白名单入口                         │
│    ├─ TokenKeepAlive: 30s tick + 30min token 刷新                │
│    └─ 静默启动 (NEW_DOCUMENT+MULTIPLE_TASK + onResume moveTaskToBack) │
└─────────────────────────────────────────────────────────────────┘
```

### 1.1 进程路由策略

| 进程 | 初始化内容 |
|------|-----------|
| `com.tencent.mm` (主) | DexKit + TinkerGuard + 引擎 + 白名单 + TokenKeepAlive + H5预初始化 |
| `:xweb_*` / `:tools` | 仅 CtwingWebViewHook + CtwingNetworkHook + CtwingBundleCapture |
| `:push` / `:appbrand*` | 跳过（仅打日志） |

原因：DexKit 原生库多进程加载会 SIGSEGV。

---

## 二、完整消息处理链路

```
WCDB message 表 INSERT
  │  ContentValues → IncomingMessage
  ▼
MessageTrigger 过滤
  ├─ type != 1 → 跳过
  ├─ isSend == 1 → 跳过 (防回环)
  └─ content/talker 匹配
  ▼
BufferedMessageTrigger (debounce 1.5s, maxWait 5s, batch≤5)
  │  去重: messages.asReversed().distinctBy { talker to content }.reversed()
  ▼
onFlush → 逐条处理:
  │
  ├─ ① 内容剥离
  │     content.replaceFirst("^wxid_\\w+:", "")
  │
  ├─ ② 群聊 @ Gate
  │     talker.endsWith("@chatroom") →
  │       lvBuffer → AtParser.isAtMeOrAll() → 检查 atuserlist
  │
  ├─ ③ CTWing 关键词路由
  │     CtwingKeywordRouter.tryHandle() → webViewMutex.withLock
  │       query   → callServiceAndWait("queryCard") → formatCardInfo
  │       diagnose → callServiceAndWait("diagnoseCard") → formatDiagnosis
  │       rebind   → callServiceAndWait("operationCommit") → 解析
  │       renew    → forceRebuild + pullToken
  │       status   → basicInfo 真实验证
  │
  └─ ④ 兜底回复（非 CTWing 命令统一回复欢迎帮助）
```

### 2.1 @ 解析流程 (AtParser)

```
lvBuffer (ByteArray, 361 bytes)
  → parseMsgSource()
     提取 <msgsource>...</msgsource>
  → parseAtUserList()
     提取 <atuserlist> 内容 → 剥 CDATA → split(",")
  → isAtMeOrAll()
     atUserList.contains(selfWxId) || contains("notify@all")
```

### 2.2 selfWxId 获取

```kotlin
val ctx = ActivityThread.currentActivityThread().application
val prefs = ctx.getSharedPreferences("com.tencent.mm_preferences", Context.MODE_PRIVATE)
val wxId = prefs.getString("login_weixin_username", null)
```

---

## 三、CTWing sbu1 加密通道（核心）

### 3.1 请求方式

所有 CTWing API 请求走 **SPA 自己的 service**（sbu1 动态加密），不再用 NativeHttp 明文。

| 操作 | 关键词 | 方法 | SPA service 方法 | 端点 |
|------|--------|------|------------------|------|
| 查询 | 查询/查卡/query | GET | `qureyCardInfo` | `querySimBaseInfo` |
| 诊断 | 诊断/diagnose | GET | `intelegenceDiagnose` | `intelligentDiagnosis` |
| 重绑 | 重绑/rebind/解绑 | POST | `rebindCard` | `operationCommit` |

### 3.2 sbu1 加密原理

SPA 前端 `service-55ca0717.js` 导出工厂函数 `u()`，返回含全部 API 方法的对象。
每个方法内部调用 `t()`（即 index bundle 里的 `a6`），触发 sbu1 拦截器：

1. **加密请求体/参数**（CTROBF1 动态加密）
2. **补全浏览器头**：`platform: app`、`tenant-id: 1`、`ctl-dync-ct-bond`、`sec-ch-ua` 等
3. **解密响应体**（`\u001eCTROBF1\u001f` 密文 → 明文 JSON）

### 3.3 service 定位（CtwingJsInjector）

```
__findServiceWith(methodName):
  遍历 Vue 3 组件树（BFS）
  ├─ 检查 comp.setupState[每个key] 是否含 methodName 方法
  ├─ 检查 comp.ctx[每个key]
  └─ enqueue subTree.children / dynamicChildren
```

关键坑：service 按页面懒加载，不同页面有不同实例，所以**每个操作按自己的方法名独立查找**，
不能共享缓存（否则可能匹配到只有部分方法的实例）。

### 3.4 统一调用流程（CtwingFacade.callServiceAndWait）

```
callServiceAndWait(method, argJson):
  ensureReady(20s)          → 确保 SPA 已加载
  acquireWakeLock()         → PARTIAL_WAKE_LOCK（保 CPU，不亮屏）
  fireJs(window.__ctwing.<method>)
  poll __dshResult (1s间隔, 30s超时)
  releaseWakeLock()
```

---

## 四、WebView 保活与静默

### 4.1 WebView 偷取（WebViewPool）

CTWing H5 被偷取到透明 overlay（alpha=0, FLAG_NOT_TOUCHABLE | FLAG_NOT_FOCUSABLE），
锁屏/后台都不冻结 X5 渲染器。

### 4.2 静默 OAuth（首次 + 续期）

- **首次**：微信启动 8s 后 `preInitH5()` → `rebuildH5()` 打开 MMWebViewUI（NEW_DOCUMENT+MULTIPLE_TASK）
- **续期**：`reloadOAuthOnPool()` 在后台池 WebView 直接 `loadUrl` OAuth，不新建 Activity
- **静默关键**：`MMWebViewUI.onResume` hook 检测到 CTWing OAuth intent 立即 `moveTaskToBack(true)`

### 4.3 Token 保活（TokenKeepAlive）

```
每 30s tick:
  ├─ WebView 死了 → forceRebuild + pullToken
  └─ WebView 存活且距上次刷新 ≥ 30min → reloadOAuthOnPool + pullToken
```

### 4.4 Wake Lock

`PARTIAL_WAKE_LOCK`（保 CPU 不休眠让 JS 引擎运行，屏幕不亮），每次操作 50s 后释放。

---

## 五、文件结构

```
app/src/main/java/dev/example/autoreply/
├── hook/
│   ├── MainHook.kt              — Xposed entry, process routing
│   ├── WeChatHook.kt            — WCDB hook, sendText, selfWxId
│   ├── IWeChatHook.kt           — IncomingMessage 数据类
│   ├── PopupMenuHook.kt         — "+"菜单白名单入口
│   ├── WeDatabaseApi.kt         — rconversation rawQuery
│   ├── AtParser.kt              — lvbuffer → msgSource → atuserlist
│   ├── AtMentionHook.kt         — 真实 @ 通知
│   ├── WhitelistLauncher.kt     — ComposeView contact picker
│   └── TinkerGuard.kt           — 热更新三层防护
├── ctwing/
│   ├── CtwingKeywordRouter.kt   — 关键词路由 + 格式化
│   ├── CtwingFacade.kt          — pullToken/callServiceAndWait/ensureReady
│   ├── NativeHttp.kt            — GET 兜底（仅 query/diagnose/basicInfo）
│   ├── CtwingWebViewHook.kt     — WebView hijack + 静默 moveTaskToBack
│   ├── CtwingJsInjector.kt      — JS 注入 + Vue 组件树遍历
│   ├── CtwingJsBridge.kt        — addJavascriptInterface bridge
│   ├── CtwingNetworkHook.kt     — okhttp/Cronet network hook
│   ├── CtwingBundleCapture.kt   — SPA bundle capture
│   ├── TokenKeepAlive.kt        — 30s tick + 30min refresh
│   └── WebViewPool.kt           — WebView steal + overlay
├── ui/
│   ├── WhitelistScreen.kt       — Compose contact picker
│   └── WhitelistStore.kt        — JSON file storage
└── trigger/
    ├── MessageTrigger.kt        — Regex filter + cooldown
    └── BufferedMessageTrigger.kt — Debounce aggregation
```

---

## 六、关键坑

1. **lvbuffer** 在 INSERT 时捕获，无需 DB fallback
2. **atuserlist** 被 CDATA 包裹 — 需剥离 `<![CDATA[`/`]]>`
3. **群消息格式**：`wxid_xxx:@昵称 正文`；@ 分隔符 U+2005
4. **selfWxId** 从 SharedPreferences 读，不用 CoreAccount
5. **service 按页面懒加载**：每个操作独立 `__findServiceWith(方法名)`
6. **重绑无 NativeHttp 兜底**：统一走 sbu1（明文必 403）
7. **pullToken 双重转义**：JSONTokener 剥一层
8. **instanceFollowRedirects=false**：防 302 死循环
9. **重复 ensureReady 会崩 WebView**：forceReinject 需节制
