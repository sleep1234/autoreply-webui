# 台州电信物联网服务工具 — 项目记忆文档

> **⚠️ 每次开工第一件事：读本文的「速查区」。不要凭记忆猜。**

---

## ⚡ 速查区

### 构建与部署（唯一正确方式：云编译）

本地不直接 build。改完代码 → commit → push → GitHub Actions 自动出 APK。

```bash
cd /root/workspace/autoreply-webui
git add -A && git commit -m "fix: <what>"
git push   # remote 已内嵌 token，直接推
```

- 仓库：`sleep1234/autoreply-webui`，master 分支
- remote：`https://sleep1234:<token>@github.com/sleep1234/autoreply-webui.git`
- workflow：`.github/workflows/build.yml`（JDK 17、android-35、push 触发）
- 产物：Actions → Artifacts → `app-debug-apk`

### 真机 / 环境

| 项 | 值 |
|----|----|
| 设备 | haotian Xiaomi 14 Pro（2410DPN6CC）|
| 微信主包名 | `com.tencent.mm` |
| 双开微信 | user 999，数据在 `/data/user/999/com.tencent.mm` |
| 模块包名 | `dev.example.autoreply`，LSPosed 挂到微信 |
| 自聊 wxid | `wxid_ds691p7o98fg21`（昵称 Trunk）|
| ADB | `127.0.0.1:5555`，经常掉 |
| KernelSU | 已 root，`su -c` 可用 |

### 模块装在哪

**双开微信（user 999）**，不是主空间。主空间微信（user 0）只用于日常，模块不回复。

### ADB 速修

```bash
# 断连第一步
adb connect 127.0.0.1:5555
# 连不上才用 root
adb shell "su -c 'setprop persist.adb.tcp.port 5555'"
```

### 安装 APK 并重启双开微信

**绝对不要**用 `adb install` + `am force-stop` 那套——那只能操作主空间。双开微信必须：

1. 用手机自己的 curl 下载 artifact（本机网络到 GitHub 很慢，手机走 V2Ray 快得多）：
   ```bash
   adb -s 127.0.0.1:5555 shell "su -c 'curl -sL --retry 3 -o /data/local/tmp/app.apk \"GH_ARTIFACT_URL\" -H \"Authorization: token xxx\"'"
   ```

2. 解压 artifact zip 并用 pm 安装（设备内路径，不用 adb install）：
   ```bash
   adb -s 127.0.0.1:5555 shell "su -c 'cd /data/local/tmp && unzip -o app.apk -d apk-out/ && pm install -r apk-out/app-debug.apk'"
   ```

3. 杀双开微信所有进程（`am force-stop --user 999` 在 Xiaomi 上 Failed transaction，只能用 kill）：
   ```bash
   root_exec: for p in $(ps -A -o PID,USER | grep 'u999' | grep mm | awk '{print $1}'); do kill -9 $p; done
   ```

4. 等 5 秒后触发启动：
   ```bash
   root_exec: am start --user 999 -n com.tencent.mm/.ui.LauncherUI
   ```
   `am start` 会报 Failed transaction 但进程实际起来了，稍等即可。

### 看日志（必须用 root_exec！）

模块**没有**单独日志文件。全部通过 `XposedBridge.log("[...]")` 打到 logcat（tag = `LSPosedFramework`）。

⚠️ **adb shell su -c + logcat 经常超时**（logcat -d 在无过滤时 dump 全部缓冲区太慢）。
**正确做法：用 `root_exec` 直接读，加 `-t` 限制行数。**

```bash
# 正确：root_exec + -t 限制
root_exec: logcat -d -t 2000 2>&1 | grep "AutoReply" | tail -60

# 错误：adb shell su -c 无 -t（会超时）
# 错误：不加 grep 过滤直接 grep 全量（也会超时）
```

如果 root_exec 仍超时，缩小 `-t` 值（500/1000），或仅 grep 关键进程 PID。

### 架构快照（2026-12-15）

| 操作 | 通道 | 说明 |
|------|------|------|
| 查询 | SPA `callServiceAndWait("queryCard")` | WebView，走 `webViewMutex` |
| 解绑 | SPA `callServiceAndWait("operationCommit")` | WebView，走 `webViewMutex` |
| 解绑前置 | `quickTokenCheck()` → NativeHttp `basicInfo` | **在 mutex 外**先探活，token 过期就 `forceRebuild` |
| 诊断 | `NativeHttp.diagnose()` | HTTP GET `intelligentDiagnosis` |
| 批量 IMEI | `NativeHttp.batchBasicInfo()` | HTTP GET `basicInfo` 逐张查 |
| 状态自检 | `NativeHttp.basicInfo()` | 真实验证 token |
| 续期 | `forceRebuild()` + `pullToken()` | 强制 OAuth 重建 |

**核心原则**：
- GET 走 NativeHttp 直连（无 CSRF），POST 走 WebView（浏览器内核自带 CSRF token）
- 解绑前的 token 探活在 mutex 外完成，避免 40-60s 重建占着锁卡死其他命令
- 卡号提取统一 `parseCards()`：ICCID = `8986\d{15}`，接入号 = `1\d{12}`

### 诊断回复结构陷阱

```json
{"code":0, "data": {"simBasicInfoRespVO": {...}, "scardMainStatusDOS": [...], ...}}
```

解析时必须先 `root.getJSONObject("data")` 再读字段——`simBasicInfoRespVO` 不在根级别。

**formatDiagnosis 显示规则（2026-12-15 已修）**：
- 图标：优先 `status`（绿色✅/红色❌/橙色⚠️），空则看 `conclusion` 关键词（正常/成功/在用/未断网→✅，失败/异常/未知/过期→⚠️）
- judgment：`<br/>` 拆行后，`key：value` 空值/0/null/- 的行跳过（达量断网有一堆空字段）
- 「黑名单限制：已订购」保持 `·`（用户确认不改）

### 网络陷阱

- 手机上同时存在 Clash（7890）和 V2Ray（10808）两种代理
- CTWing 国内域名必须直连。Clash 的 `GEOSITE,cn` 不覆盖 `ctwing.cn` → 走节点 → 8s+ 延迟
- V2Ray 会把国内 IP 直连，所以 WiFi+V2Ray 正常；WiFi+Clash 则慢
- 用户**现在用 V2Ray**（`free.v2ray.proxy.VPN.fdroid`）

### 已知注意事项

- CTWing 回复有人工延迟 `(2_000L..5_000L).random()`（MainHook.kt L176），对所有命令生效
- 偷取 WebView 后**绝不能** finish/finishAndRemoveTask/moveTaskToBack 宿主 Activity（会断 X5 binder → evaluateJavascript 回调超时）
- Token 缓存于 `{dataDir}/dsh_ctwing_bundles/ctwing_token.json`
- `forceRebuild` 现在调用 `waitForSpaReady(wv, timeoutMs)`，不再盲等 8s
- 覆盖安装 APK 后双开微信必须**彻底杀进程重启**（kill -9 所有 u999 的 mm 进程），否则消息捕获 hook 不生效（handleLoadPackage 只在进程首次创建时触发）
- 本机网络到 GitHub 慢（~11KB/s），手机走 V2Ray 下载快得多 → artifact 下载统一用手机的 curl

### 系统 JAVA_HOME

构建脚本自动选 JDK 17。**手动跑**需设置：
```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64
export ANDROID_HOME=/opt/android-sdk
```
Java 25 的四段版本号 `25.0.5.0.3` Kotlin 解析不了。

---

## 一、解决的问题总览

| # | 问题 | 根因 | 修复 |
|---|------|------|------|
| 1 | ~~诊断/重绑返回空或超时~~ | ~~同步 XHR 在 X5 内核被禁用~~ | → 已升级为 SPA service（2026-12-05） |
| 2 | 并发查询/重绑数据串扰 | CtwingJsBridge.lastApiResponse 全局单例 | webViewMutex 串行化 |
| 3 | H5 抢前台影响微信使用 | MMWebViewUI 默认进入前台任务栈 | 方案A：NEW_DOCUMENT+MULTIPLE_TASK + moveTaskToBack |
| 4 | 自建 WebView 绕开微信 | pinus.sdk.WebView 冷启动 NPE | 验证不可行，详见 SELF_CREATE_WEBVIEW_RESEARCH.md |
| 5 | 非台州卡查询返回 raw JSON | 无业务错误码友好提示 | extractQueryError 友好提示 |
| 6 | 非命令消息回复太随意 | 旧的在吗/帮助/兜底回复 | 统一欢迎帮助信息 |
| 7 | **诊断 401 账号未登录** | 诊断分支漏 pullToken | 补 pullToken（与查询一致） |
| 8 | **白名单双开无法保存** | createPackageContext 跨包无写权限 | 改用微信 lpparam.appInfo.dataDir |
| 9 | **白名单空列表语义** | 旧逻辑空列表=回复所有人 | 改为空列表=不回复任何人 |
| 10 | **白名单保存按钮残留** | 清空只清内存，保存时预勾选复写 | 清空立即写文件 |
| 11 | 模块更名/去图标/静态scope | 产品化需求 | 台州电信物联网服务工具 |
| 12 | **白名单保存后重开不显示勾选** | 排查旧数据时把 selected 改成永远空集合 | selected 恢复从 list() 初始化 |
| 13 | **群聊回复 @ 发起者 + 真实 @ 通知** | 普通 sendText 无 @；纯文本 @ 无服务器提醒 | AtMentionHook 注入 atuserlist + wrapReply 加 @昵称 |
| 14 | **重绑结果回显卡号** | 结果只显示工单号 | 结果末尾追加 ICCID/接入号/IMSI |
| 15 | **手动 @ 不被识别** | 微信 @ 靠 atuserlist，手动打 @ 无此数据 | 兜底检测 content 含 @自身昵称 |
| 16 | **WebView 被杀后无自动恢复** | pullToken/fireJs 失败只抛异常 | pullTokenOrRebuild 兜底 + TokenKeepAlive 重建 |
| 17 | **死代码清理** | queryCardSync/diagnoseCardSync/operationCommitSync 同步 XHR 不可用 | 删除三个 Sync 方法 |
| 18 | **重绑 XHR 回调不触发（双开）** | X5 后台 JS 事件循环被挂起 | 6 秒轮询超时后 fallback NativeHttp POST |
| 19 | **并发重建多窗口叠加** | pullTokenOrRebuild 与 KeepAlive 同时重建无锁 | rebuildMutex + 二次检查 |
| 20 | **旧 MMWebViewUI 空壳堆积** | NEW_DOCUMENT 每次建新窗口 | 偷取后清理多余旧壳 |
| 21 | **命令容错** | startsWith 匹配 | contains 匹配 + 号码/命令词任意位置 |
| 22 | **重绑缺少幂等保护** | 无防重复机制 | 30s 幂等窗口（ConcurrentHashMap） |
| 23 | **版本号手动维护** | 手写 versionCode/versionName | 编译时 Unix 时间戳自动生成 |
| 24 | **重绑失败分类错误** | 所有失败同等对待 | isPermanentBusinessError 区分永久/临时 |
| 25 | **401 token 过期无自动刷新** | pullTokenOrRebuild 只在 WebView null 时重建 | 查询/诊断 401 → forceRebuild → 自动重试 |
| 26 | **查询/诊断无命令空格容错** | startsWith 要求精确格式 | contains 匹配 |
| 27 | **状态自检只是字符串判空** | 有 token 就报"正常" | basicInfo 真实验证 + 过期自动续期 |
| 28 | ~~401 重试重复~~ | ~~三处各写一遍~~ | → 已升级为 callServiceAndWait 统一处理 |
| 29 | **NativeHttp 自动重定向死循环** | token 为空时 302 循环 21 次 | instanceFollowRedirects=false |
| 30 | **forceRebuild 不换 token** | rebuildAndWait 二次检查跳过 OAuth | forceRebuild 直接 reloadOAuthOnPool |
| 31 | **死代码堆积** | formatRebind 等无调用 | 删除 ~80 行 |
| 32 | **forceRebuild 递归风险** | reloadOAuthOnPool 内部 null 调 forceRebuild | findForHost 为判据 + fallback 断环 |
| 33 | **续期/状态不回显 token** | 只显示"成功"/"正常" | 回显完整 token + 新旧对比 |
| 34 | **diagnose SPA 不返回数据** | SPA `intelegenceDiagnose` service 从未正常返回 | → 切换为 NativeHttp.diagnose() HTTP GET（2026-12-13） |
| 35 | **解绑死锁** | executeRebind 在 webViewMutex 内做 forceRebuild（40~60s） | quickTokenCheck 在 mutex 外探活，解绑只消耗 ~5s |
| 36 | **diagnose 返回「无诊断项」** | formatDiagnosis 从根读 simBasicInfoRespVO，实际在 data 下 | 先 `root.getJSONObject("data")` 再解析（2026-12-15） |
| 37 | **卡号提取碎片化** | 三处各自用不同正则提取卡号 | 统一 parseCards()，ICCID `8986\d{15}` + 接入号 `1\d{12}` |
| 38 | **ForceRebuild 盲等 8s** | Thread.sleep(8000) 浪费 | waitForSpaReady(wv, timeoutMs) 用 evaluateJavascript 探活 |
| 39 | **token 掩码泄露** | status/renew 回复打印完整 token | maskToken() 只显示前 8 字符+长度 |
| 40 | **MMWebViewUI 偷后宿主被 finish** | finish/removeTask 断 X5 binder | 偷后完全不碰宿主，多壳清理改到 rebuild 失败时 finishAllShells |

---

## 二、核心技术洞察

### 2.1 进程模型

最初以为 CTWing H5 的 WebView 在 `:tools` 进程，实现了 IPC 桥（CtwingIpcBridge）。
**真相**：WebView 的 Java 对象都在主进程。X5 渲染进程只负责 JS 执行和页面渲染，binder 透明转发。
JEP：**先验证进程模型再设计跨进程方案。**

### 2.2 同步 XHR 在 X5 中不可用

X5/Chromium WebView 默认禁用主线程同步 XHR。请求能发出但返回 `status:0, body:""`。
JEP：**WebView 内 JS 只能用异步 fetch/XHR + 结果回传机制。**

### 2.3 NativeHttp vs WebView JS 分流

| 接口 | 方法 | 方案 | 原因 |
|------|------|------|------|
| /querySimBaseInfo | GET | NativeHttp | GET 无 CSRF 校验 |
| /intelligentDiagnosis | GET | NativeHttp | 同上 |
| /operationCommit | POST | WebView XHR | POST 有 CSRF 校验，必须浏览器内核上下文 |

CSRF 校验不靠 Origin/Referer header——加了也 403。浏览器内核自带页面级 CSRF token。
JEP：**GET 走纯 HTTP，POST 走 WebView。**

### 2.4 自建 X5 WebView 不可行

`com.tencent.xweb.pinus.sdk.WebView` 裸 new 可以构造，但内部 `reflectInterface` 为 null。
参与 View 树布局时 NPE 崩溃。Pinus 内核初始化是微信私有流程，无法独立复现。
JEP：**不要自建 X5 WebView。让微信创建，然后偷取。**

### 2.5 pullToken 的 JSON 双重转义

evaluateJavascript 的 ValueCallback 把 JS 返回的 JSON 字符串再 JSON-encode 一层。
修复：先 `JSONObject(raw)` 解析，失败则 `JSONTokener(raw).nextValue()` 剥一层。
JEP：**所有 evaluateJavascript 的返回结果都可能双重转义，用 JSONTokener 容错。**

### 2.6 Activity finish vs moveTaskToBack

finish MMWebViewUI 会暂停 WebView 渲染器 → pullToken 超时。
**偷取后不仅不能 finish，连 finishAndRemoveTask/moveTaskToBack 都不能碰宿主 Activity**——X5 binder 跨进程，碰宿主 Activity 会断连接 → evaluateJavascript 回调永久超时。
JEP：**偷取后完全不碰宿主 Activity。**

### 2.7 每次 NativeHttp 请求前必须验证 token

查询每次先 pullToken 再请求。诊断漏了 pullToken 直接用 `cachedToken` → 401。
JEP：**所有需要登录态的 HTTP GET 请求，先确保 token 有效。**

### 2.8 forceRebuild vs TokenKeepAlive.doRefresh

| | forceRebuild | doRefresh |
|------|------|------|
| 触发 | 命令 401 / 空 token / 续期 | 定时（25min）/ 过期自愈 |
| 策略 | 强制 reloadOAuthOnPool | 温和 onResume → 不行才重建 |
| token | 一定换新 | 可能复用旧值 |
| 代价 | ~10s | ~3s |
| 等待 | waitForSpaReady 探活 | 同左 |

核心坑：rebuildAndWait 的二次检查发现 WebView 在 web-apps/ 就跳过 OAuth。
修复：forceRebuild 直接 reloadOAuthOnPool，不走 rebuildAndWait。

### 2.9 NativeHttp 禁用自动重定向

token 为空时 CTWing 返回 302 → 登录页 → 302 … 死循环 21 次。
修复：`instanceFollowRedirects=false`，手动判断 401/3xx。

### 2.10 白名单存储路径跨包权限

`createPackageContext("dev.example.autoreply")` 拿 filesDir → 微信进程无写权限 → 静默失败。
正确：用微信 `lpparam.appInfo.dataDir` 下的子目录。

### 2.11 白名单语义

- 空列表 = 不回复任何人
- 非空列表 = 只回复列表内会话
- 无敌模式（紧急关闭）：删 `autoreply_whitelist.json` 文件

### 2.12 群聊真实 @ 通知

微信 @ 提醒靠 msgSource 的 `<atuserlist>` 节点，不是 text 里的 "@昵称"。
链路：`AtMentionHook.pend()` → Hook `MsgInfoStorage.insert` → 注入 atuserlist。
手动 @（普通空格）不写入 atuserlist，需要 content 兜底匹配 @自身昵称。

### 2.13 锁顺序（关键）

| 情况 | 说明 |
|------|------|
| webViewMutex → rebuildMutex | ✅ 持有 webViewMutex 可调用 rebuildAndWait |
| rebuildMutex 单独 | ✅ TokenKeepAlive 等可单独获取 |
| rebuildMutex → webViewMutex | ❌ **死锁！禁止！** |

**解绑额外约束**：token 探活（`quickTokenCheck` + `forceRebuild`）必须在 `webViewMutex.withLock` **之前**完成。强重建 40-60s 占着 mutex = 所有命令卡死。

### 2.14 网络请求线程模型

- NativeHttp（HttpURLConnection）不能在主线程
- WebView loadUrl/evaluateJavascript 必须在主线程
- `fireJs` → `evaluateJs` 内部已处理线程，调用方不用管

### 2.15 卡号提取（parseCards）

统一入口，不再各命令自己写正则：
- ICCID：`8986\d{15}`（19 位）
- 接入号：`1\d{12}`（13 位）

旧版 `\d{19,20}` 会重叠匹配，一张 19 位 ICCID 被拆成 5 段——已废弃。

---

## 三、并发模型（dual-channel）

```
收到命令
  ├─ status / diagnose / batchIMEI
  │    └─ withContext(IO) → NativeHttp GET → 直接回复（不接触 WebView）
  │
  ├─ query
  │    └─ webViewMutex.withLock → callServiceAndWait("queryCard") → formatCardInfo → 回复
  │
  └─ rebind（解绑）
       ├─ 解析卡号 parseCards()
       ├─ 发送"已收到 N 个号码，开始解绑…"
       └─ webViewMutex.withLock {
            ├─ 逐张：quickTokenCheck() ← 不在 mutex 里做（避免死锁）
            ├─ basicInfo → 格式化
            ├─ callServiceAndWait("operationCommit")
            └─ 发送结果
          }
```

`quickTokenCheck()` 在**进入 mutex 之前**执行一次：用 NativeHttp basicInfo 测 token → 过期就走 forceRebuild 先建好新的 → 后续 mutex 内只做解绑操作（每次 ~4s 即可完成）。

---

## 四、版本号规则

编译时自动生成（`app/build.gradle.kts`），无需手动改：

| 字段 | 计算方式 |
|------|----------|
| versionCode | `System.currentTimeMillis() / 1000L` |
| versionName | `SimpleDateFormat("yyyyMMddHHmmss")` |

---

## 五、当前文件清单与修改风险

| 文件 | 风险 | 注意 |
|------|------|------|
| `CtwingKeywordRouter.kt` | 🟡 中 | 命令路由、格式化、parseCards |
| `CtwingFacade.kt` | 🔴 高 | pullToken、callServiceAndWait、ensureReady、forceRebuild |
| `CtwingWebViewHook.kt` | 🔴 高 | WebView 定位、偷取、finishAllShells |
| `WebViewPool.kt` | 🔴 高 | overlay 创建、stealMain |
| `CtwingJsInjector.kt` | 🔴 高 | SPA service 调用 |
| `NativeHttp.kt` | 🟡 中 | GET 请求、redirect 处理 |
| `TokenKeepAlive.kt` | 🟡 中 | 保活循环 |
| `BufferedMessageTrigger.kt` | 🟢 低 | 1.5s debounce、5s max-wait |
| `AtMentionHook.kt` | 🔴 高 | atuserlist 注入 |
| `MainHook.kt` | 🟢 低 | 入口、欢迎回复、延迟 |
| `WhitelistStore.kt` | 🟢 低 | 已稳定 |

---

## 六、调试经验

1. **不要反复 force-stop 微信**：可能触发安全模式
2. **先读日志再动手**：部署后等 20s → 读完整链路日志 → 确认状态再测
3. **不要猜，要验证**：自建 WebView 做了 4 次尝试才确认不可行
4. **分析问题时逐层隔离**：白名单"不生效"其实是 UI 按钮逻辑问题，不是过滤逻辑
5. **APK 卸载后再装**：改 manifest 后旧 shortcut 残留，必须 `pm uninstall` 清干净

---

## 七、Git 操作速记

```bash
# 查看状态
git log --oneline -5
git diff

# 提交
git add -A && git commit -m "fix: xxx"

# 推送（remote 已配 token，直接 push）
git push
```

> 文档最后更新：2026-12-15（新增 diagnose 修复、解绑死锁修复、parseCards 归一化、速查区强化；双开微信安装/重启流程 + root_exec 读日志 + 诊断显示规则）