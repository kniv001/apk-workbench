# APK Workbench

面向自有或获授权 APK 的 Android 工程维护工具。阶段 0 提供可独立安装的 Compose 应用、版本信息和启动测试。当前没有 APK 导入、解析、编辑或模型接入功能。

## 本地构建

安装 [版本目录](gradle/libs.versions.toml) 中 `jdk` 指定的 JDK 和 Android SDK。将 `JAVA_HOME` 指向 JDK，`ANDROID_HOME` 指向 SDK 根目录。直接使用 Gradle 时也可在本地 `local.properties` 中设置 `sdk.dir`。首次构建需要访问 Gradle 发行站、Google Maven、Maven Central 和 Gradle 插件仓库。

```powershell
.\gradlew.bat check assembleDebug assembleDebugAndroidTest
```

在 macOS 或 Linux 上使用 `./gradlew`。应用使用单个 [app 模块](app/build.gradle.kts)，最低 API 26，目标 API 36。无需其他项目、NDK、CMake、运行壳或模型密钥。

### 升级和复现工具链

| 要调整的内容 | 修改位置 |
| --- | --- |
| 运行 Gradle 的 JDK 主版本、编译平台、Build Tools | 修改 [版本目录](gradle/libs.versions.toml) 的 `jdk`、`compileSdk` 和 `buildTools`。前两项用整数，后者使用三段稳定版本。 |
| Android Gradle 插件与 Kotlin Compose 编译插件 | 在同一目录调整 `agp` 和 `kotlin`，检查插件与 JDK、Gradle 的兼容性。 |
| Gradle 发行包 | 使用 Wrapper 升级，提交 [发行地址和对应的 SHA-256](gradle/wrapper/gradle-wrapper.properties) 及生成的 Wrapper 文件。 |
| 停止支持旧工具 | 更新 [最低版本策略](gradle/toolchain-policy.toml) 并验证整套组合。正常升级保留下限即可。 |

CI 按提交中的声明选择 JDK 主版本，补齐缺少的 SDK 组件，使用同一版本的 Build Tools 验证 APK。仅更新本机工具不会改变 CI。低于下限的声明会在安装前被拒绝。普通 Gradle 构建也检查下限，允许使用符合要求且兼容的更新 JDK。Java 编译目标和应用的 `targetSdk` 独立维护。

以下辅助命令需要 Python 3.11 或更新版本，仅使用标准库。日常 Gradle 构建不依赖 Python。使用 `--install-sdk` 时设置 `ANDROID_HOME`，安装 Android 命令行工具并将 `sdkmanager` 加入 PATH，按需接受 SDK 许可。已经具备所需组件时可离线检查。

```powershell
python scripts/toolchain.py
python scripts/toolchain.py --install-sdk
python -m unittest discover -s scripts -p "test_*.py" -v
```

缺少指定版本时核查 SDK 仓库与许可，或明确更新声明。不要用其他版本冒充成功。接入原生模块时，在版本目录和策略中同时加入 `ndk` 或 `cmake`，并将原生模块的版本绑定到同一声明。当前应用没有原生构建任务。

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
