# 重绑 POST 403 修复文档

> 更新：2026-12-04 | 微信 8.0.76 | Xiaomi 14 Pro KernelSU | 设备 shennong (23116PN5BC)

## 问题

用户发送「解绑 ICCID」后，模块回复「⚠️ 重绑结果异常，请稍后重试」。日志显示：

```
[CTWing-Router] rebind: WebView XHR stalled, fallback NativeHttp
[NativeHttp] POST operationCommit → 403 (10954B) head: <!DOCTYPE html>
[CTWing-Router] rebind parse failed: not object after 0 peels
```

两条路径都失败：WebView XHR 在后台 stalled（回调不触发），NativeHttp fallback 被服务器 403。

## 根因分析

CTWing 的 `/operationCommit` 端点有两层防护，缺一不可：

| 防护层 | 之前模块 | 用户手动 H5 操作 |
|--------|---------|-----------------|
| **sbu1 加密** | ❌ 明文 JSON | ✅ CTROBF1 密文 |
| **浏览器头** | ❌ 只有 Bearer token | ✅ platform / tenant-id / bond / sec-ch-ua / X-Requested-With |

之前模块通过 `NativeHttp.operationCommit()` 发送明文 JSON，永远 403。

已有的 `CtwingCrypto`（从 WX H5 Auto 逆向移植的瑞数加密实现）使用的是 `{ciphertextB64, key, meta}` 信封格式，与 SPA 前端实际使用的加密格式不一致，无法直接用。

### 抓包分析过程

通过 Proxypin MCP 抓取用户手动在微信 H5 里操作重绑的成功请求，发现：

1. **请求体是 base64 密文**（非 JSON 信封），密钥与 `ctl-dync-ct-bond` 头关联
2. **请求头**包含 `platform: app`、`tenant-id: 1`、`ctl-dync-ct-bond`、`sec-ch-ua`、`X-Requested-With: com.tencent.mm` 等浏览器特有头
3. **响应**是 `\u001eCTROBF1\u001f` 密文，解密后才得到完整数据

进一步从 SPA 的 JS bundle（`service-55ca0717.js`）逆向了前端实际的服务调用链：

```js
// service-55ca0717.js (SPA 前端服务模块)
import {a6 as t} from "./index-3593c9c8.js";

function T() {
    return {
        rebindCard: e => t({url:"/webapp-font/admin-api/bpm/service-assistant/operationCommit",
                           method:"post",
                           data: e}),
        // ... 其他方法
    }
}
export {T as u};
```

`t`（即 a6）是 sbu1 请求函数，会：
- 自动加密请求体
- 补全 `platform`、`tenant-id`、`bond`、`sec-ch-ua` 等头
- 解密响应体

SPA 中重绑页面的调用方式（来自 `basicInfo-e625fb38.js`）：

```js
const s = H();           // service 实例（H 是 service-55ca0717.js 的 u() 导出）
const t = reactive({     // payload 对象
    type: "", id: "", imei: "", source: "", orderNumber: "",
    sessionId: "", comment: "", bindType: "",
    file: {ids: []}, operation: "JKCB"
});

function D() {
    s.rebindCard(t).then(o => {
        const {code, data, msg} = o;
        // code === 0 → 成功
    })
}
```

`rebindCard` 返回 Promise，resolve 出来的是已解密的纯 JSON 对象 `{code, data, msg}`。

## 修复方案

**不走 NativeHttp，不走原生 XHR。遍历 Vue 3 组件树找到 SPA 自己的 service 实例，直接调它的 `rebindCard` 方法。**

改动在 `CtwingJsInjector.kt` 的 `operationCommit` 函数中：

```js
operationCommit: function(payloadStr) {
    // 1. 遍历 Vue 3 组件树（BFS，深度 ≤ 30）
    //    在 setupState 和 ctx 中找持有 rebindCard 方法的对象
    var root = document.querySelector('#app').__vue_app__._instance;
    // BFS 遍历 subTree.children / dynamicChildren...

    // 2. 找到后直接调用
    var promise = rebindFn(payload);

    // 3. 结果写入 __dshResult（Kotlin 侧同通道读取）
    promise.then(function(resp) {
        window.__dshResult = JSON.stringify(resp);
        window.__ctwingRecon._queryStatus = 'operationCommit-ok';
    }).catch(function(e) {
        window.__dshResult = JSON.stringify({error:true, ...});
        window.__ctwingRecon._queryStatus = 'operationCommit-err';
    });

    // 4. 兜底：找不到 rebindCard → 退回原生 XHR
}
```

### 为什么这个方案有效

1. **自动加密**：sbu1 拦截器拦截 `rebindCard` → `t()` 的调用，自动完成 CTROBF1 加密
2. **自动补头**：sbu1 给请求加上 `platform`、`tenant-id`、`bond` 等所有浏览器原生头
3. **自动解密**：响应密文由 sbu1 自动解密，`rebindCard` resolve 出来的就是明文 JSON
4. **复用登录态**：service 实例已经持有 SPA 的完整 Cookie/Token 上下文

### 为什么之前的尝试都没用

| 尝试 | 方法 | 为什么失败 |
|------|------|-----------|
| 补 Cookie | CookieManager + document.cookie 合并 | 缺少 ACCESS_TOKEN（JS 设的 cookie 没同步到系统层） |
| 补 Sec-Fetch 头 | 加 Sec-Fetch-Site/Mode/Dest | 请求体仍是明文 JSON，sbu1 不认 |
| CtwingCrypto 加密 | 用逆向出来的加密模块 | 加密格式不同（信封 JSON vs 裸 base64） |
| 走 SPA axios | discoverVueService() 找 axios 实例 | SPA 不用 axios，用自定义 service 工厂 |

## CI/CD

为支持云端编译，新增 GitHub Actions workflow（`.github/workflows/build.yml`）：

- **触发器**：push 到任意分支 + 手动触发
- **环境**：ubuntu-latest（x86_64），JDK 17，Android SDK 35
- **输出**：`app/build/outputs/apk/debug/app-debug.apk` 作为 artifact 可下载

本地环境中的幂等编译限制（JDK 25 非 17、aapt2 x86_64 无法在 arm64 运行）都不影响 CI。

## 验证结果

```
17:34:15  → sbu1 加密 → 200 → code:401 "账号未登录" → 自动续期
17:34:41  → sbu1 加密 → 200 → code:0 status:"成功"
         → ✅ 机卡重绑成功（工单：2128785069064658945）
```

用户收到回复：
```
✅ 机卡重绑成功（工单：2128785069064658945）
处理成功
ICCID：8986112420204217131
```

## 待清理

以下中间尝试已还原，无需保留：

- ~~`NativeHttp` 的 `Sec-Fetch-*` 请求头~~（5407e2a 清理）
- ~~`NativeHttp` 的 ACCESS_TOKEN Cookie 拼装~~（5407e2a 清理）
- ~~`CtwingFacade.syncCookieFromManager()`~~（5407e2a 清理）
- ~~`CtwingKeywordRouter` 中的 Cookie 同步调用~~（5407e2a 清理）