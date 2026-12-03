# 上游 Go 核心接入（2026-11-27）

Kotlin 网络核心重写暂缓。浏览器改为通过 gomobile AAR 调用
[Blue-Frontier/ds-core-go](https://github.com/Blue-Frontier/ds-core-go)，浏览器 UI 仍使用 Kotlin。
固定源码版本见 `scripts/go-core.lock.json`，当前为 `0b40142e6b3adc8caba459e66ca6f7e0f6ec56ff`。

## 接入边界

- `DshaAccel` 保留普通/隐身进程的服务绑定、就绪等待和 WebView 代理设置。
- `GoCoreRuntime` 只管理文件、Android 系统 DNS、核心句柄和生命周期。
- DNS、MITM、TLS/ECH、规则和配置文件热更新交给上游 Go。
- 监听优先使用 127.0.0.1:31181，地址占用时顺序尝试到 31200。
- CA 从现有本地 assets 复制到 Go 专用目录，保持与 App 信任资源一致。
- Go 使用 `files/go-sidecar/`。首次启动复制原生/Node 配置，原文件保留；
  `config.json` 优先于 `config.json5`，对应 Go 的 `user_config.json5`。
- APK 不再依赖 `:native-core`。共享 Kotlin 源码仍保留在 `netcore/`；
  旧配置适配器与测试保留于未启用的 `app/src/kotlinCore/`、`kotlinCoreTest/`。

## 构建

需要 Go 1.26 以上、JDK 21、Android SDK 和 NDK。PowerShell 示例：

```powershell
$env:GOPROXY = 'https://goproxy.cn'
.\scripts\build-go-core.ps1 -GoExe <go.exe> -JavaHome <jdk21> `
  -AndroidHome <sdk> -NdkHome <ndk> -Proxy http://127.0.0.1:31181
cd lightning-browser
.\gradlew.bat assembleLightningPlusRelease testLightningPlusDebugUnitTest --write-locks
cd ..
python scripts/verify-go-browser-apk.py --apk lightning-browser/app/build/outputs/apk/lightningPlus/release/app-lightningPlus-release.apk
```

脚本默认在忽略目录 `port/.run/go-core-upstream/` 检出固定提交；支持
`-SourceDirectory` 指定已有干净 Git 检出，并复用其中的提交对象。
使用稀疏检出跳过上游大型 `goproxy/` 缓存，依赖由 Go 模块工具下载。
AAR、源码 JAR、许可证和版本记录生成于忽略目录 `lightning-browser/go-core/libs/`。
升级上游时先更新锁定提交与 gomobile 版本，再重建 AAR、运行测试和设备验收。

## 验证与待验收项

- 上游 `go test ./...` 已通过（Windows 主机；mobile 包使用 cgo，通过 Android AAR 构建检查）。
- Android arm64、API 24 的 `kernel.aar` 已生成，约 4.6 MiB。
- Release APK 构建成功，28,220,657 字节（约 26.9 MiB）；浏览器 JVM 225 项测试全部通过。
- APK 检查通过：包含 arm64 Go JNI、适配器、服务和上游许可证，不含 Kotlin 网络核心、Conscrypt 或 Node。
- 本机 CLI 加载项目 56 组规则成功，使用临时测试 CA 的 GitHub HTTPS 冒烟返回 200。
- 当前无 adb 设备，普通/隐身 WebView、端口冲突、后台退出/重启、真实 ECH 页面待真机验收。
- Go 的配置契约和行为以上游为准，不能将 Kotlin 历史测试结果作为 Go 的等价性证明。
- 远程官方配置刷新使用上游 `UpdateConfig`；个人配置缓存会迁移，个人 URL 自动下载尚未接入。
- 原 Kotlin `navigation-rules.json` 不由上游 mobile 接口加载，尚未迁移该扩展功能。
- 上游 mobile 目前仅公开更新 URL，未暴露旧配置的 `remoteConfig.enabled`；
  本次接入按上游 URL 执行刷新，旧更新开关的兼容仍需后续处理。

Release 仍沿用本地 debug 签名。CA 私钥和生成产物不得提交。

本机验证使用 Gradle 9.6.0、31181 代理和忽略目录下的临时 Maven/Robolectric 镜像配置；
因临时 init 脚本跨项目配置测试任务，验证命令关闭了 isolated projects 和 configuration cache。
日志见忽略目录 `port/.run/go-browser-acceptance.log`。仓库 wrapper 已从不可用的 9.8.2 镜像改为可下载且满足 AGP 要求的 9.6.0。
Git 使用 Windows Schannel 且代理 CA 缺少吊销服务时，可给构建脚本加
`-SkipCertificateRevocationCheck`，仅影响此次 Git 命令，证书链校验仍启用。
