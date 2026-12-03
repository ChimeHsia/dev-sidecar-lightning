# 原生内核目标策略修复（2026-11-16）

本轮修复内核 review 确认的五项问题，保留已有工作树中的修复。

- ECH 要求根据 proxy 或 backup 最终选择的 HTTPS 主机重新计算。普通域名重写到 ECH 域名时必须先准备 ECH 配置；ECH 域名重写到普通镜像时不再错误要求镜像支持 ECH。最终目标的显式 SNI 与 ECH 冲突仍按既有配置错误处理。
- 连接或 TLS 失败后，在原重试预算内先尝试当前主机未失败的 IP，候选耗尽后再进入下一备用目标。状态码重试保留原有策略；流式请求体、方法授权和响应提交限制继续生效。
- `setting.allowTls12` 只有显式为 `true` 时才允许普通上游 TLS 1.2；否则仅允许 TLS 1.3。ECH 仍要求 TLS 1.3。
- 响应头超时按实际读取进度刷新。持续到达的合法头部可以超过单个空闲超时窗口，停止传输的头部仍会超时关闭。
- `setting.timeoutMapping` 使用现有域名匹配规则，匹配最终 proxy/backup 主机，并作用于上游响应头、实体读取和响应空闲看门狗。有效的正数超时沿用默认超时的 100–120000 毫秒范围；未匹配或未设置时使用默认值。映射较长时，响应头等待不再被较短的全局交换空闲预算截断。

新增 `NativeTargetPolicyRegressionTest`，覆盖目标与备用目标的 ECH、ECH 准备失败、TLS 版本策略及 TLS 1.2 对端握手、主目标和备用目标的多 IP 恢复与共享预算、响应头进度与停滞、域名超时对响应头和实体的作用，以及重写和通配符匹配。

本机隔离 JVM 运行器与日志位于 `C:/Users/HONOR/AppData/Local/Temp/core-review-20261116/`。该运行器使用 JDK 21、本机缓存 Kotlin 2.4.21、Conscrypt Android 2.8.0 classes.jar、BC 1.79 和 Brotli 0.1.2；不替代独立 Go ECH 对端握手套件或 Android 真机验收。

验证结果：26 个相关测试类共 390 项 JVM 测试全部通过（24.124 秒），其中新增 10 项目标策略回归；最终生产源码的 `:native-core:compileDebugKotlin :native-core:compileDebugJavaWithJavac --offline --no-configuration-cache -Dorg.gradle.unsafe.isolated-projects=false` 通过；`git diff --check` 通过。未构建 APK、未执行真机验收。
