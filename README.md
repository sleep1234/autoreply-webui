# 台州电信物联网服务工具 — Xposed 免登自动回复（LSPosed 模块）

Target: WeChat 8.0.76 (`com.tencent.mm`), Xiaomi 14 Pro, KernelSU root.

微信双开（user 999）中的 LSPosed 模块，通过 WCDB hook 捕获群聊消息，白名单 + @ 过滤后，
调用台州电信物联网（CTWing）SPA 的 **sbu1 加密 API**，自动回复查询/诊断/机卡重绑结果。

## 核心能力

| 命令 | 功能 | 实现 |
|------|------|------|
| `查询 <iccid>` | 卡片基本信息 | SPA `qureyCardInfo`（sbu1 加密 GET） |
| `诊断 <iccid>` | 智能诊断报告 | SPA `intelegenceDiagnose`（sbu1 加密 GET） |
| `解绑/重绑 <iccid>` | 机卡重绑（JKCB） | SPA `rebindCard`（sbu1 加密 POST） |
| `续期` | 刷新登录态 | forceRebuild + pullToken |
| `状态` | 自检 token 有效性 | basicInfo 真实验证 |

## 架构

```
消息 INSERT (WCDB hook)
  │  lvbuffer → msgSource → atuserlist
  ▼
BufferedMessageTrigger (1.5s debounce, dedup by talker+content)
  │
  ▼
onFlush:
  ├─ Whitelist gate  (/data/data/com.tencent.mm/files/autoreply_whitelist.json)
  ├─ Group @-mention gate  (atuserlist → isAtMe)
  ├─ CTWing keyword router (查询/诊断/重绑/续期/状态)
  │    ├── 全部走 SPA service（sbu1 自动加密+解密，不再走 NativeHttp 明文）
  │    └── CtwingFacade.callServiceAndWait（ensureReady → fireJs → poll __dshResult）
  └─ Fallback reply (欢迎帮助信息)
```

### 关键技术：sbu1 加密绕过

CTWing 前端所有 API 请求体/参数由 **sbu1**（瑞数动态加密）保护。之前用 NativeHttp
发明文会 403。现在模块在 JS 注入器里遍历 Vue 组件树，找到 SPA 自己的 service 实例
（`service-55ca0717.js` 的 `u()` 工厂返回），直接调用 `rebindCard`/`qureyCardInfo`/
`intelegenceDiagnose`，让 sbu1 拦截器自动完成：

1. 加密请求体/参数（CTROBF1）
2. 补全 `platform`/`tenant-id`/`ctl-dync-ct-bond`/`sec-ch-ua` 等浏览器头
3. 解密响应体

详见 [FIX_REBIND_403.md](FIX_REBIND_403.md)。

### 静默续期（不抢前台）

- 首次启动 8 秒后 `preInitH5()` 静默完成 OAuth（NEW_DOCUMENT+MULTIPLE_TASK）
- `MMWebViewUI.onResume` 检测到 CTWing OAuth intent 立即 `moveTaskToBack`
- Token 保活：`TokenKeepAlive` 30s 探测 + 30min 刷新（reload OAuth 换新 token）
- Wake Lock：`PARTIAL_WAKE_LOCK`（保 CPU 不休眠，屏幕不亮）

## 文件结构

```
app/src/main/java/dev/example/autoreply/
├── hook/
│   ├── MainHook.kt              — Xposed entry, process routing, filter chain
│   ├── WeChatHook.kt            — WCDB hook, sendText, selfWxId
│   ├── IWeChatHook.kt           — IncomingMessage data class, interface
│   ├── PopupMenuHook.kt         — "+" 菜单注入（仅白名单入口）
│   ├── WeDatabaseApi.kt         — rconversation rawQuery
│   ├── AtParser.kt              — lvbuffer → msgSource → atuserlist
│   ├── AtMentionHook.kt         — 真实 @ 通知：atuserlist 注入
│   ├── WhitelistLauncher.kt     — ComposeView contact picker
│   └── TinkerGuard.kt           — 热更新三层防护
├── ctwing/
│   ├── CtwingKeywordRouter.kt   — 关键词路由 + 结果格式化
│   ├── CtwingFacade.kt          — pullToken/pollDshResult/ensureReady/callServiceAndWait
│   ├── NativeHttp.kt            — GET 请求兜底（query/diagnose/basicInfo）
│   ├── CtwingWebViewHook.kt     — WebView hijack + evaluateJs + 静默 moveTaskToBack
│   ├── CtwingJsInjector.kt      — window.__ctwing.* JS 注入 + Vue 组件树遍历
│   ├── CtwingJsBridge.kt        — addJavascriptInterface bridge
│   ├── CtwingNetworkHook.kt     — okhttp/Cronet network hook
│   ├── CtwingBundleCapture.kt   — SPA bundle capture
│   ├── TokenKeepAlive.kt        — 30s tick + 30min refresh
│   └── WebViewPool.kt           — WebView steal + transparent overlay
├── ui/
│   ├── WhitelistScreen.kt       — Compose contact picker UI
│   └── WhitelistStore.kt        — JSON file storage
└── trigger/
    ├── MessageTrigger.kt        — Regex filter + cooldown
    └── BufferedMessageTrigger.kt — Debounce aggregation
```

> 已删除：`web/`（WebAdminServer）、`tunnel/`（内网穿透）、`CtwingCrypto.kt`、
> `CtwingIpcBridge.kt`、`StatusScreen/TunnelScreen/StatusLauncher/TunnelLauncher`。

## 微信 8.0.76 混淆映射

| Role | Class |
|------|-------|
| PlusSubMenuHelper | `com.tencent.mm.ui.HomeUI` |
| Inner helper | `com.tencent.mm.ui.rg` |
| MenuItemData | `pg` (ctor: int,String,String,int,int) |
| MenuItemWrapper | `og` (wraps pg) |
| handleClick | `onItemClick` (in rg) |
| MMKernel | `hm0.j1` |
| getStorage | `u` |
| NetSceneSendMsg | `y11.r0` |
| NetSceneQueue | `com.tencent.mm.modelbase.r1` |

## 构建与部署

### CI（推荐）

推送后 GitHub Actions 自动构建，APK 作为 artifact 可下载。

### 本地构建

```powershell
$env:JAVA_HOME="C:\JDK\jdk-17.0.2"
$env:ANDROID_HOME="C:\Android\Sdk"
.\gradlew assembleDebug
```

版本号自动生成：`versionCode` = Unix 时间戳，`versionName` = `yyyyMMddHHmmss`。

### 安装

```powershell
adb -s <serial> push app\build\outputs\apk\debug\app-debug.apk /data/local/tmp/autoreply.apk
adb -s <serial> shell pm install -r /data/local/tmp/autoreply.apk
adb -s <serial> shell am force-stop --user 0 com.tencent.mm
adb -s <serial> shell am force-stop --user 999 com.tencent.mm
# 手动在桌面点开双开微信
```

## 设备

| Serial | Model | User |
|--------|-------|------|
| 2410DPN6CC | Xiaomi 14 Pro (haotian) | 999 |
| 23116PN5BC | Xiaomi 14 Pro (shennong) | 999 |

## 关键规则

1. **锁顺序**：`webViewMutex` → `rebuildMutex`（单向，无死锁）。
2. **所有 CTWing 操作走 SPA service**（sbu1 加密），禁止复制 NativeHttp 明文逻辑。
3. **重绑无 NativeHttp 兜底**：统一走 `callServiceAndWait("operationCommit")`。
4. **首次续期静默**：MMWebViewUI.onResume 检测到 OAuth intent 立即 moveTaskToBack。
5. **不要用 PowerShell Set-Content 编辑含中文的 .kt**（会破坏 UTF-8）。

## 已知坑

1. **lvbuffer** 在 INSERT 时捕获，无需 DB fallback。
2. **atuserlist** 被 CDATA 包裹 — 需剥离 `<![CDATA[`/`]]>`。
3. **群消息格式**：`wxid_xxx:@昵称 正文`；@ 分隔符是 U+2005。
4. **selfWxId** 从 `com.tencent.mm_preferences` 的 `login_weixin_username` 读取。
5. **SparseArray 存 wrapper(og)**，不是 data(pg) — 用单参构造器。
6. **pullToken 双重转义**：`callJs` 返回 JSON.stringify，需 JSONTokener 剥一层。
7. **service 按页面懒加载**：`__findServiceWith(方法名)` 按需遍历 Vue 组件树。

## License

GPL-3.0 (derived from WeKit).
