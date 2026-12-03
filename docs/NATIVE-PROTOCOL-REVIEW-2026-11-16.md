# 原生内核协议边界 Review（2026-11-16）

本轮基于当前工作树继续审查，保留既有内核修复及界面修改。检查规则执行、DNS 路由、TLS/ECH、备用目标、上传与响应流、HTTP 消息边界和配置生命周期；修复以下五类已复现问题。

## 上游参考

通过远程 HEAD 查询确认两个上游仍为：

- ds-core：`09523722fb9f6e2ff2922ff548dae04ff1a6f224`。
- ds-core-go：`f62b35fe00d283350cd088bcc496ddc4c16b8593`。

参考 ds-core 的 `mitmproxy/src/lib/interceptor/impl/req/proxy.js`、`sni.js`、`retry.js`，以及按上述提交读取的 ds-core-go `proxy/proxy.go`。重点比较目标重建、SNI 与证书校验分离、失败地址轮换、HEAD 实体处理和重试约束。上游实现用于判断意图，协议错误仍按原生引擎自身边界处理。

## 修复

1. **IPv6 失败地址排除采用地址身份。** DNS/预设可返回压缩、大写或 IPv4 映射 IPv6；socket 反馈的文本可能不同。旧逻辑按字符串排除，会重复尝试相同失败地址，也可能阻止已开启的系统 DNS 兜底。现在只对已通过 literal 验证的地址转换为 `InetAddress`，统一比较地址身份；候选预检与最终选择共用该判断，不对域名隐式解析。
2. **HEAD 错误响应没有实体。** 已解析 HEAD 请求在 Host 校验、Expect 协商或路由失败时，旧错误生成器仍写入状态文本实体。现在把原始请求方法传给错误生成器，HEAD 保留表示长度而不写实体。
3. **合法 HTTP token 方法可以透传。** 引擎允许 `M-SEARCH`、小写扩展方法等合法 token，但规则规划与动作执行只允许大写字母，导致请求变为 502。两层现在使用引擎相同的 token 校验，保持方法原文。重试方法授权仍按原策略比较。
4. **OPTIONS 星号目标可以透传。** `OPTIONS *` 原先被动作执行的 origin-form 限制拒绝，即使放行也会被 runtime 错建为 `Origin("*")`。现在仅为 OPTIONS 接受星号，并构建 `Http1Target.Asterisk`。
5. **Connection 不能隐藏实体编码。** 原先请求或上游可通过 `Connection: content-encoding` 让代理移除 `Content-Encoding`，同时原样转发压缩实体，造成接收方误解码。现在把该字段与 framing 字段一起保护：客户端请求拒绝为 400，上游响应在提交前拒绝为 502。

新增 `NativeProtocolEdgeRegressionTest` 的六项测试覆盖上述问题。修复前四项初始测试全部失败；追加的请求/响应编码头测试也在修复前分别失败。测试覆盖 IPv6 多种写法、IPv4 映射地址的系统兜底、HEAD 的 400/417/502、真实 TCP 上游收到的原始方法/星号目标，以及编码头不能被 Connection 隐藏。

## 验证

- 最终生产及测试 Kotlin 源码重新编译，78 个 JVM suite 共 1021 项：1019 通过，2 项 opt-in live 假设跳过，0 失败、0 ignored，运行耗时 49.351 秒。
- 使用官方 `conscrypt-openjdk-uber:2.8.0`，SHA-256 为 `4022024808c54211275c7d58ed81e4e13ed8ba170351588cba19f6b947478668`。实际加载 Windows JNI，包含独立 Go ECH/TLS/HTTP 对端握手、required/fail-closed、证书验证及 Java package adapter 测试。
- `:native-core:compileDebugKotlin :native-core:compileDebugJavaWithJavac --offline --no-configuration-cache -Dorg.gradle.unsafe.isolated-projects=false` 通过。
- `git diff --check` 通过。

本机运行器和证据位于 `C:/Users/HONOR/AppData/Local/Temp/core-review-edge-20261116/`：`run.py`、`final-tests.log`、`junit-summary.json`、`ech-proof.txt`、`ech-integration.txt`、`android-final-compile.log`。运行器使用 JDK 21、缓存 Kotlin 2.4.21、BC 1.79、Brotli 0.1.2 及 Kotlin test 2.0.21，测试工作目录为 `netcore`。原生 JNI 不可用和夹具工作目录错误导致的初始试跑失败，已在最终试跑前解决。

本轮复查未再确认其他可复现问题。此结论限于审查与测试范围；未构建 APK、未运行 Android 真机验收，两个公网 live 测试未启用。
