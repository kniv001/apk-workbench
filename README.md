# APK Workbench

面向自有或获授权 APK 的 Android 工程维护工具。阶段 0 提供可独立安装的 Compose 应用、版本信息和启动测试。当前没有 APK 导入、解析、编辑或模型接入功能。

## 本地构建

使用 JDK 17、Android SDK Platform 36、Build Tools 36.0.0 和 Platform Tools。将 `JAVA_HOME` 指向 JDK，`ANDROID_HOME` 指向 SDK 根目录，或在本地 `local.properties` 中设置 `sdk.dir`。首次构建需要访问 Gradle 发行站、Google Maven、Maven Central 和 Gradle 插件仓库。

```powershell
.\gradlew.bat check assembleDebug assembleDebugAndroidTest
```

在 macOS 或 Linux 上使用 `./gradlew`。Wrapper 固定 Gradle 版本与发行包摘要，插件和 AndroidX 版本见 [版本目录](gradle/libs.versions.toml)。应用使用单个 [app 模块](app/build.gradle.kts)，最低 API 26，目标 API 36。无需其他项目、NDK、CMake、运行壳或模型密钥。

| 产物 | 相对路径 |
| --- | --- |
| 调试安装包 | `app/build/outputs/apk/debug/app-debug.apk` |
| 仪器测试包 | `app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk` |

## 在 MuMu 验证启动

启动模拟器并开启 ADB。运行上述构建后，在仓库根目录执行以下命令。脚本始终指定设备序列号，多台设备同时在线时也只操作给定目标。

```powershell
.\scripts\verify-mumu.ps1 -Serial 127.0.0.1:7555
```

脚本使用 `ANDROID_HOME` 下或 PATH 中的 ADB，将调试应用和测试包安装到目标设备，保留同签名版本的已有数据。测试检查启动页、版本信息和 Activity 重建。最后强制停止本应用并重新启动，检查前台 Activity，保留页面供手动查看。应用 ID 为 `io.github.kniv001.apkworkbench`。

[Android CI](.github/workflows/android.yml) 对 main 推送及拉取请求执行 Lint、构建应用和测试包，并验证 APK 签名、应用 ID、启动入口和离线权限。MuMu 的安装与交互验证在本地单独执行。

## 下一个可验证的任务

给定一份自建 APK 和指定的屏幕密度，找出启动图标对应的实际文件，解释选中它的原因，并列出其他共享引用。

1. 只读打开单个 APK，按需浏览可信条目，保持原件不变。
2. 从应用入口或别名追踪到资源 ID、命中的配置和文件。
3. 显示静态对照。缺少证据时标明未知范围，允许继续浏览无关条目。

这条路径应能在离线、未配置模型的情况下完成，全程无需安装或执行目标 APK。之后再按需求评估隔离草稿、资源修改、撤销和候选产物验证。
