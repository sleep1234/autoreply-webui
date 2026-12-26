# 台州电信物联网服务工具 — 技术架构文档

> 更新：2026-12-14 | 微信 8.0.76 | Xiaomi 14 Pro KernelSU | sbu1 + NativeHttp 双通道

---

## 一、整体架构

```
┌─────────────────────────────────────────────────────────────────┐
│  MainHook (Xposed entry)                                         │
│    ├─ TinkerGuard: 热更新清理                                     │
│    ├─ 进程路由: 主进程→引擎, xweb/tools→WebView hook               │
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
  │  ContentValues → IncomingMessage (每个消息绑定自己的 talker)
  ▼
MessageTrigger 过滤
  ├─ type != 1 → 跳过
  ├─ isSend == 1 → 跳过 (防回环)
  └─ content/talker 匹配
  ▼
BufferedMessageTrigger (debounce 1.5s, maxWait 5s, batch≤5)
  │  去重: messages.asReversed().distinctBy { talker to content }.reversed()
  ▼
onFlush → 逐条处理 (串行迭代，不并发):
  │
  ├─ ① 内容剥离
  │     content.replaceFirst("^wxid_\\w+:", "")
  │
  ├─ ② 群聊 @ Gate
  │     talker.endsWith("@chatroom") →
  │       lvBuffer → AtParser.isAtMeOrAll() → 检查 atuserlist
  │
  ├─ ③ CTWing 关键词路由 (CtwingKeywordRouter.tryHandle)
  │     │ 卡号提取：统一用 parseCards() — 8986\d{15} (ICCID) + 1\d{12} (接入号)
  │     │
  │     ├─ 查询    → webViewMutex + callServiceAndWait("queryCard") → formatCardInfo
  │     ├─ 诊断    → NativeHttp.diagnose() — HTTP GET, 不走 SPA
  │     ├─ 解绑    → webViewMutex + executeRebind() 批量自适应
  │     ├─ 续期    → webViewMutex + forceRebuild + pullToken
  │     ├─ 状态    → NativeHttp.basicInfo 真实验证 + 白名单展开
  │     └─ 批量IMEI → NativeHttp.basicInfo 逐个卡片 → bindImei/lastImei 双值显示
  │
  └─ ④ 兜底回复（非 CTWing 命令统一回复欢迎帮助）
```

### 2.1 并发安全（三层保护）

| 层 | 位置 | 作用 |
|----|------|------|
| 消息缓冲 | BufferedMessageTrigger | 1.5s 内合并同对话消息，减少并发 |
| 顺序迭代 | onFlush 内 `for (target in deduped)` | 逐条串行，不并发处理多个命令 |
| 资源互斥 | webViewMutex | 查询/解绑/续期共用 WebView 排他锁 |

- `talker` 跟消息走，不会串——每条消息从 INSERT 就绑定了自己的 `talker`
- 诊断和批量IMEI 不走 webViewMutex（用 NativeHttp, 不碰 WebView 和 JS 变量）

### 2.2 @ 解析流程 (AtParser)

```
lvBuffer (ByteArray, 361 bytes)
  → parseMsgSource()
     提取 <msgsource>...</msgsource>
  → parseAtUserList()
     提取 <atuserlist> 内容 → 剥 CDATA → split(",")
  → isAtMeOrAll()
     atUserList.contains(selfWxId) || contains("notify@all")
```

### 2.3 selfWxId 获取

```kotlin
val ctx = ActivityThread.currentActivityThread().application
val prefs = ctx.getSharedPreferences("com.tencent.mm_preferences", Context.MODE_PRIVATE)
val wxId = prefs.getString("login_weixin_username", null)
```

---

## 三、CTWing 双通道架构（核心）

### 3.1 当前所有命令的实现方式

| 命令 | 关键词 | 接口 | 通道 | 大小 |
|------|--------|------|------|------|
| 查询 | 查询/查卡/query | `querySimBaseInfo` | **sbu1** (SPA service) | ~2.6KB |
| 诊断 | 诊断/diagnose | `intelligentDiagnosis` | **NativeHttp GET** | ~2KB |
| 解绑 | 解绑 | `operationCommit` | **sbu1** (SPA service) | ~1.2KB |
| 批量IMEI | 批量获取imei | `basicInfo` | **NativeHttp GET** | ~200B |
| 续期 | 续期/renew | OAuth → SPA | **sbu1** reload | — |
| 状态 | 状态/status | `basicInfo` | **NativeHttp GET** | ~200B |

### 3.2 sbu1 加密通道（查询/解绑用）

SPA 前端 `service-55ca0717.js` 导出工厂函数 `u()`，返回含全部 API 方法的对象。
每个方法内部调用 `t()`（即 index bundle 里的 `a6`），触发 sbu1 拦截器：

1. **加密请求体/参数**（CTROBF1 动态加密）
2. **补全浏览器头**：`platform: app`、`tenant-id: 1`、`ctl-dync-ct-bond`、`sec-ch-ua` 等
3. **解密响应体**（`\u001eCTROBF1\u001f` 密文 → 明文 JSON）

service 定位（`__findServiceWith`）:
```
遍历 Vue 3 组件树（BFS）
├─ 检查 comp.setupState[每个key] 是否含 methodName 方法
├─ 检查 comp.ctx[每个key]
└─ enqueue subTree.children / dynamicChildren
```

关键坑：service 按页面懒加载，**每个操作按自己的方法名独立查找**，不能共享缓存。

### 3.3 NativeHttp 通道（诊断/批量IMEI/状态用）

从微信进程内发 HTTP GET，带上 Bearer token + Cookie，不走 SPA/sbu1。
比 sbu1 快（无加密往返），但**必须在微信进程内执行**——proot/容器外直接 curl 会被瑞数 `$_ts` 拦截。

```
NativeHttp.basicInfo(token, type, id)    → /basicInfo?type=iccid&id=...
NativeHttp.diagnose(token, type, id)     → /intelligentDiagnosis?type=iccid&id=...
```

### 3.4 统一调用流程（sbu1 路径）

```
callServiceAndWait(method, argJson):
  ensureReady(20s)          → 确保 SPA 已加载
  acquireWakeLock()         → PARTIAL_WAKE_LOCK（保 CPU，不亮屏）
  fireJs(window.__ctwing.<method>)
  poll __dshResult (1s间隔, 30s超时)
  releaseWakeLock()
```

### 3.5 卡号提取统一规则

所有命令共用 `parseCards()`：

| 类型 | 精密正则 | 说明 |
|------|----------|------|
| ICCID | `8986\d{15}` | 8986 开头、恰好 19 位 |
| 接入号 | `1\d{12}` | 1 开头、恰好 13 位 |

- ICCID 优先匹配 → 占位区间 → 接入号只匹配未被 ICCID 覆盖的区域
- 查询/诊断取 `firstOrNull()`（单卡），解绑/批量IMEI 取全部（批量）

---

## 四、WebView 保活与静默

### 4.1 WebView 偷取 (WebViewPool)

CTWing H5 的 X5 WebView 被 `steal()` 移到透明 overlay（alpha=0, FLAG_NOT_TOUCHABLE）。
**steal 后绝不触碰宿主 Activity**（finish/finishAndRemoveTask/moveTaskToBack 都会扰动 X5 binder，
导致 evaluateJavascript 回调超时）。Activity 自然存活，下一个 rebuild 前统一清旧壳。

### 4.2 静默 OAuth

- **首次**：模块启动 8s 后 `preInitH5()` → `rebuildH5()`（NEW_DOCUMENT+MULTIPLE_TASK+NO_USER_ACTION）
- **续期**：`reloadOAuthOnPool()` 在池内 WebView 直接 loadUrl OAuth
- **静默关键**：MMWebViewUI.onResume hook 检测到 CTWing OAuth intent 立即 moveTaskToBack

### 4.3 Token 保活 (TokenKeepAlive)

```
每 30s tick:
  ├─ findForHost 失败 → 立即 forceRebuild + pullToken
  └─ 存活且距上次刷新 ≥ 30min → reloadOAuthOnPool + waitForSpaReady + pullToken
```

`lastRefreshAt` 初始值为当前时间（不是 0），避免启动时误触发 30min 刷新。

### 4.4 Wake Lock

`PARTIAL_WAKE_LOCK`（保 CPU 不休眠，屏幕不亮），每次操作 50s 后释放。

---

## 五、文件结构

```
module/src/main/java/dev/example/autoreply/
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
│   ├── CtwingKeywordRouter.kt   — 关键词路由 + 格式化 + parseCards/unmask/batch
│   ├── CtwingFacade.kt          — pullToken/callServiceAndWait/ensureReady/waitForSpaReady
│   ├── NativeHttp.kt            — basicInfo/diagnose/queryCard HTTP GET (微信进程内)
│   ├── CtwingWebViewHook.kt     — WebView hijack + 静默 + findForHost/finishAllShells
│   ├── CtwingJsInjector.kt      — JS payload + Vue 组件树遍历 + queryCard/rebind JS 函数
│   ├── CtwingJsBridge.kt        — addJavascriptInterface bridge
│   ├── CtwingNetworkHook.kt     — okhttp/Cronet network hook
│   ├── CtwingBundleCapture.kt   — SPA bundle capture
│   ├── TokenKeepAlive.kt        — 30s tick + 30min refresh
│   └── WebViewPool.kt           — WebView steal + overlay + reset()
├── ui/
│   ├── WhitelistScreen.kt       — Compose contact picker
│   └── WhitelistStore.kt        — JSON file storage
└── trigger/
    ├── MessageTrigger.kt        — Regex filter + cooldown
    └── BufferedMessageTrigger.kt — Debounce aggregation
```

---

## 六、关键坑（已踩全）

1. **lvbuffer** 在 INSERT 时捕获，无需 DB fallback
2. **atuserlist** 被 CDATA 包裹 — 需剥离 `<![CDATA[`/`]]>`
3. **群消息格式**：`wxid_xxx:@昵称 正文`；@ 分隔符 U+2005
4. **selfWxId** 从 SharedPreferences 读，不用 CoreAccount
5. **service 按页面懒加载**：每个操作独立 `__findServiceWith(方法名)`
6. **finishAndRemoveTask 会断 X5 binder**：steal 后绝不能动主人 Activity
7. **`\d{8,20}.findAll` 在长数字串上重叠匹配**：改用 `8986\d{15}` / `1\d{12}` 精确前缀
8. **`intelegenceDiagnose` SPA service 从未返回数据**：诊断已改为 NativeHttp GET
9. **webViewMutex 缺失导致诊断串扰**：解绑扩容时漏掉了互斥锁，修复后诊断暴露真面目
10. **WeakHashMap entries 可能 GC**：findForHost 加 `WebViewPool.webView` 兜底
11. **ICCID 20 位校验位 API 不接受**：正则只用 `8986\d{15}` 精确 19 位
12. **basicInfo 返回字段是直接 data.bindImei，不在 machineRebind 里**
13. **token 脱敏**：status/renew 回复里只显示前 8 位 + 总长
14. **reloadOAuthOnPool 后不能盲等 8s**：需 `waitForSpaReady` 等到 SPA 真正加载
15. **`pip3 install debugpy` 安装失败**