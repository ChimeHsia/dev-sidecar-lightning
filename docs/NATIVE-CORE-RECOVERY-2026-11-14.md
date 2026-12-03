# 原生内核恢复修复（2026-11-14）

本轮修复内核 review 中复现的四项问题。

- HTTP 交换 watchdog 改为检查最后一次传输进度。响应开始前使用 `exchangeTimeoutMillis`，响应实体使用 `readTimeoutMillis` 空闲预算。流式上传、重放前缓冲上传和实体读取都更新活动时间；持续传输不再受固定 60 秒总期限截断，停滞仍会断开。
- CONNECT 和 HTTP Upgrade 在握手成功后交给独立的有界双向转发线程池，普通请求 worker 随即释放。`maxDuplexConnections` 默认 32，范围 1–256；容量耗尽在发送成功握手前返回 503。原有 duplex 空闲/生命周期选项仍生效，服务停止会关闭已移交的 socket。
- 显式启用 `allowSystemDnsFallback` 后，自定义 DNS 无地址或所有候选已排除时也允许有界系统解析，保留地址族约束及请求内失败 IP 排除。该选项默认仍关闭；ECH 必需策略仍由 TLS dialer 强制执行。
- 备用目标 DNS/ECH 准备阶段抛出 IOException 后，在剩余重试预算内继续下一目标。准备失败计入预算，不会绕过次数限制。

回归位于 `NativeStreamingRegressionTest`、`NativeRecoveryRegressionTest` 和 `NativeProxyCompatibilityTest`，覆盖响应持续传输/停滞、流式和缓冲上传、空闲隧道/WebSocket 不阻塞 HTTP、容量拒绝、停服清理、DNS 空结果/预设失效兜底、失败 IP 排除及备用目标预算。

主机验证使用 JDK 21、缓存 Kotlin 2.4.21、Conscrypt Android 2.8.0 classes.jar 和 BC 1.79，直接编译当前生产源码并运行 JVM 测试；该路径不执行 Android Conscrypt native 握手，不替代完整 ECH 对端套件或真机验收。

最终 202 项 JVM 测试全部通过，包含迁移、runtime 集成、导航、端口与清理、DNS resolver、HTTP 编解码、代理服务和兼容性测试，以及新增的 8 项回归测试。原 review 的四项复现探针也已恢复正常。

Android `:native-core:compileDebugKotlin :native-core:compileDebugJavaWithJavac` 离线编译通过。`:native-core:assembleDebug` 的 annotation extraction 因缺少缓存的 lint 32.5.0 依赖而失败，未完成 AAR 打包。
