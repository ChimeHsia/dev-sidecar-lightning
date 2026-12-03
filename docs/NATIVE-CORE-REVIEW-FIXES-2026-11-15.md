# 原生内核 Review 修复（2026-11-15）

本次处理当前工作树 review 中的六项发现，保留此前的流式超时、双向转发线程池和恢复修复。

## TLS 配置

SNI 和 `verifyHost` 不再隐式关闭证书校验。即使浏览器启用了 `legacyTlsCompatibility`，未显式关闭校验的请求仍验证证书链和校验主机。显式 `verifySsl=false`、`unVerifySsl=true` 或 `ssl=false` 保留兼容行为；ECH 仍强制严格校验。

`proxy` 内的 `sni=""` 会禁止发送 SNI，`ssl=false` 与 `unVerifySsl=true` 独立处理。独立 SNI 动作完成后继续处理显式信任动作，支持二者组合。

这会使过去依赖 SNI 隐式跳过验证的规则开始拒绝不匹配或不可信的证书。如果证书使用另一个合法域名，应配置对应的 `verifyHost`；只有明确需要免校验时才使用显式开关。

旧 `UpstreamRuleOracle.kt` 与 JSON/hash 快照保持原样。`RulePlannerOracleTest.currentTlsDifferences` 明确列出六项旧 TLS 快照差异，其余字段继续全量比较。新行为参考 ds-core `09523722fb9f6e2ff2922ff548dae04ff1a6f224` 的 `sni.js`、`proxy.js` 和 `interceptorUtil.js`；ds-core-go `f62b35fe00d283350cd088bcc496ddc4c16b8593` 的 `proxy/proxy.go` 同样将 SNI 与信任开关分开。

## 解析与备用目标

- 主目标初始 DNS/ECH 准备失败会进入备用目标循环，准备失败与成功切换均计入原重试预算；方法授权和请求体重放限制继续由既有策略约束。
- 自定义 DNS 以可恢复的 I/O 异常结束时，可在剩余解析预算内使用显式启用的系统兜底，保留地址族和失败地址排除；关闭、取消、中断不触发此恢复路径。
- 规则显式指定非空 SNI 时，没有更高优先级 mapping、preset、ECH/NAT64 选择的域名使用 `ForSNI` provider。普通 HTTPS 的默认 SNI 不会激活该提供方。

## 可选脚本注入

206、Content-Range、no-transform、已声明 Trailer、不支持的编码或字符集在消费实体前直接透传。脚本不可用或 CSP 不允许注入时也保留原响应。

小实体在有界缓冲中检查；不能注入时原样发送实体并保留编码和验证头。未知长度、分块实体超过注入缓冲上限时，恢复已读取的原始字节后继续流式转发。分块扩展、Trailer、下一条消息的边界均保留。缓冲同时限制实体大小和分块开销，不把大下载读入无界内存。HTTP framing 错误仍按协议错误处理。

## 回归

新增 `NativeReviewRegressionTest`、`NativeScriptPassThroughTest` 和 HTTP reader 检查回退测试。覆盖严格及显式免校验策略、初始备用目标准备与预算、DNS 异常/取消/地址族、ForSNI 优先级、206、字符集、压缩、小实体回退、大实体三种 framing、分块扩展和 Trailer。

验证使用 JDK 21、本机缓存 Kotlin 2.4.21、Conscrypt Android 2.8.0 classes.jar、BC 1.79 和 Brotli 0.1.2。该 JVM 路径不运行 Android Conscrypt native ECH 握手，不替代独立 Go ECH 对端全量套件或真机验收。Android 内核 Kotlin/Java 编译另行验证。

最终结果：

- 当前生产源码重新编译，25 个相关测试类共 380 项 JVM 测试全部通过，耗时 21.167 秒。包含新增回归、旧恢复/流式回归、规则与脚本 oracle、HTTP action、真实 TLS/UDP/代理集成以及 Required ECH 策略测试。
- 原 review 探针确认：异常 DNS 可兜底；初始解析失败可选备用目标；SNI/verifyHost 保持 STRICT；空 SNI 得到 null；proxy ssl=false 得到 UNVERIFIED；ForSNI 实际查询；合法 HTML 206 保持 206。
- `:native-core:compileDebugKotlin :native-core:compileDebugJavaWithJavac --offline --no-configuration-cache -Dorg.gradle.unsafe.isolated-projects=false` 通过。
- `git diff --check` 通过。未构建 APK、未执行真机验收。

本机隔离运行器与日志保存在 `C:/Users/HONOR/AppData/Local/Temp/core-review-20261115/`；最终 JVM 输出为 `final-tests.log`，Android 编译输出为 `android-compile.log`。测试源码已放入正常的 `netcore/src/test` 目录；临时运行器用于适配本机缺失项目原 runner 所需缓存依赖的情况。
