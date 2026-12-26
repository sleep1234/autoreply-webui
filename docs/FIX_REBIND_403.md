# sbu1 加密修复与架构优化

> 更新：2026-12-04 | 微信 8.0.76 | Xiaomi 14 Pro KernelSU | 设备 shennong (23116PN5BC)

## 概述

本次修复解决了 CTWing API 的三个核心问题：

| 问题 | 原因 | 修复 |
|------|------|------|
| 重绑 403 | NativeHttp 发明文，sbu1 要求加密 | 调 SPA service 的 `rebindCard` |
| 查询失败 | `__findService` 找不到 `qureyCardInfo` | 按方法名遍历 + 同 service 复用 |
| 屏幕无故亮起 | `SCREEN_DIM_WAKE_LOCK + ACQUIRE_CAUSES_WAKEUP` | 改 `PARTIAL_WAKE_LOCK` |
| 首次启动切前台 | `rebuildH5` 缺 `NO_USER_ACTION` 标志 | 加上标志位 |

## 技术背景

CTWing 前端 SPA 使用 **sbu1**（瑞数动态加密）保护所有 API 请求：

- **查询/诊断**：GET 参数需 sbu1 加密（如 `?YzwqXipQQNehuzWXyn...`）
- **重绑**：POST 请求体需 CTROBF1 加密
- **加密头**：`ctl-dync-ct-bond`、`platform: app`、`tenant-id: 1` 等由浏览器 XHR 自动附加
- **响应解密**：返回 `\u001eCTROBF1\u001f` 密文，需 sbu1 自动解密

之前的实现通过 `NativeHttp` 发明文请求，全被 403/HTML 拦截。

## 修复方案：调用 SPA 原生 service

通过 Proxypin 抓包逆向 SPA 源码（`service-55ca0717.js`、`basicInfo-e625fb38.js`），定位到：

```js
// service-55ca0717.js — SPA 前端服务模块
function T() {
    return {
        rebindCard: e => t({url:".../operationCommit", method:"post", data: e}),
        qureyCardInfo: e => t({url:".../querySimBaseInfo", method:"get", params: e}),
        intelegenceDiagnose: e => t({url:".../intelligentDiagnosis", method:"get", params: e}),
    }
}
```

改动在 `CtwingJsInjector.kt` 中：

1. **`__findServiceWith(methodName)`** — 遍历 Vue 3 组件树 BFS，在 `setupState` 和 `ctx` 中查找持有指定方法的 service 实例
2. **`queryCard` / `diagnoseCard` / `operationCommit`** — 统一走 SPA 的 service 方法，sbu1 自动加密+补头+解密
3. **`callServiceAndWait`** — Kotlin 侧统一入口：`ensureReady` → `fireJs` → poll `__dshResult`

### 关键改动文件

| 文件 | 改动 |
|------|------|
| `CtwingJsInjector.kt` | 新增 `__findServiceWith`、重写 `queryCard`/`diagnoseCard`/`operationCommit` |
| `CtwingFacade.kt` | 新增 `callServiceAndWait`、`ensureReady` 前检验、`PARTIAL_WAKE_LOCK` |
| `CtwingKeywordRouter.kt` | 查询/诊断改走 `callServiceAndWait`，重绑加 `ensureReady` |
| `.github/workflows/build.yml` | CI 自动构建 |

### 为什么之前的尝试都没用

| 尝试 | 方法 | 失败原因 |
|------|------|---------|
| CookieManager 补 Cookie | 系统 CookieManager + doc.cookie | JS 设的 cookie 没同步到系统层 |
| 补 Sec-Fetch 头 | 加 Sec-Fetch-Site/Mode/Dest | 请求体仍是明文 JSON |
| CtwingCrypto 加密 | 用逆向的加密模块 | 加密格式不同（信封 JSON vs 裸 base64） |
| SPA discoverVueService | 找 axios 实例 | SPA 不用 axios |
| 缓存 service | `__findService` 共享缓存 | service 按页面懒加载，不同页面不同实例 |

## 启动续期优化

首次启动时 `preInitH5()` 走 `rebuildH5()` → `startActivity` 打开 MMWebViewUI，即使加了 `NEW_DOCUMENT+MULTIPLE_TASK` 仍会短暂抢前台。

修复：`rebuildH5` 的 intent flags 增加 `FLAG_ACTIVITY_NO_USER_ACTION`（0x40000），Android 不会把新 Activity 推到前台，配合 `moveTaskToBack` 偷取到透明 overlay，用户全程只看微信首页。

## Wake Lock 优化

`acquireWakeLock()` 从 `SCREEN_DIM_WAKE_LOCK | ACQUIRE_CAUSES_WAKEUP` 改为 `PARTIAL_WAKE_LOCK`，保持 CPU 不休眠让 WebView JS 引擎运行，但屏幕不会亮。

## 验证结果

```
查询 → code:0 📱查询结果·台州市公安局交通管理支队·乐通（流量）   ✅
诊断 → code:0 🔍诊断报告·台州市公安局交通管理支队·乐通（流量）   ✅
重绑 → code:0 ✅机卡重绑成功（工单：2128838869683085314）       ✅
```