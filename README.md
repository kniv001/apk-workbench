# APK Workbench

面向自有或获授权 APK 的 Android 工程维护工具。阶段 1 支持在设备上创建、关闭和重新打开只读目录工程。可离线查看文本与十六进制数据，尚未接入 APK 解析、编辑和模型。

## 使用只读工作区

1. 选择「打开示例」试用内存工程，或点「打开目录」，通过系统选择器授权一个小型测试目录。应用仅持久化读取权限。请选择本机目录，第三方文档提供方可能需要联网。
2. 横屏宽窗口同时显示文件和内容。窄窗口点文件进入预览，返回键先回文件列表。可切换文本与 Hex，长文件可翻页。文本按页解码 UTF-8，跨页字符可能显示不完整，精确字节以 Hex 为准。
3. 关闭后从最近工程搜索并重开。项目记录只保存标识、来源绑定、名称、快照版本和上次打开时间。移除记录会释放对应的持久授权，保留源文件。授权失效时请重新选择目录。

### 契约与边界

- `core/project` 保存工程身份。`core/workspace` 通过 `ReadSource` 统一内存、应用自有本地目录和系统授权目录。Android 的文档 ID 与授权逻辑仅在 `data` 层处理。只读接口没有写入、删除或执行文件的操作。
- 快照版本由排序后的相对路径、条目类型及文件的 SHA-256 决定。对象引用还绑定工程 ID、来源及相对路径。重开相同来源和内容可以复用定位。同名等长文件内容改变也会使旧引用失效。刷新或重开后才能使用新版本。
- 每次扫描最多 256 个条目（含目录）、16 层、16 MiB 文件数据，每页最多 4 KiB。首次扫描同时截取首屏，切换文件或翻页时会重新扫描整个小目录并核对摘要。不会缓存整个目录，也不提供文件系统级原子快照。取消在条目和读块之间生效，阻塞中的系统调用可能延后返回。
- 运行 `./gradlew :app:testDebugUnitTest` 可单独执行契约测试。新增来源时用相同样本验证重开、范围、取消、撤权、同名替换和原件摘要，另测该来源特有的授权与路径规则。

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

脚本使用 `ANDROID_HOME` 下或 PATH 中的 ADB，将调试应用和测试包安装到目标设备，保留同签名版本的已有数据。设备测试覆盖工程首页、版本信息、预览分页、Activity 重建、搜索重开、窄屏导航及文本与 Hex 切换。系统目录授权、替换和重启恢复另用自建样本手动验证。最后强制停止本应用并重新启动，检查前台 Activity，保留页面供手动查看。应用 ID 为 `io.github.kniv001.apkworkbench`。

[Android CI](.github/workflows/android.yml) 对 main 推送及拉取请求执行工具链测试、JVM 测试和 Lint，构建应用和测试包，并验证 APK 签名、应用 ID、启动入口和离线权限。MuMu 的安装与交互验证在本地单独执行。

## 后续 APK 验证目标

给定一份自建 APK 和指定的屏幕密度，找出启动图标对应的实际文件，解释选中它的原因，并列出其他共享引用。

1. 只读打开单个 APK，按需浏览可信条目，保持原件不变。
2. 从应用入口或别名追踪到资源 ID、命中的配置和文件。
3. 显示静态对照。缺少证据时标明未知范围，允许继续浏览无关条目。

这条路径应能在离线、未配置模型的情况下完成，全程无需安装或执行目标 APK。之后再按需求评估隔离草稿、资源修改、撤销和候选产物验证。
