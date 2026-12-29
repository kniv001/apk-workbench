# APK Workbench

面向自有或获授权 APK 的 Android 工程维护工具。阶段 1 支持在设备上创建、关闭和重新打开只读目录工程。可离线查看文本与十六进制数据，尚未接入 APK 解析、编辑和模型。

## 使用只读工作区

1. 选择「打开示例」试用内存工程，或点「打开目录」，通过系统选择器授权测试目录。应用仅持久化读取权限。请选择本机目录，第三方文档提供方可能需要联网。
2. 手机文件列表默认左栏浏览根目录 `./`，右栏列出全部文件。两栏均按相对路径显示子目录，例如 `./tiles`。点任意一栏激活，底部可切换目录和全部文件、交换两栏或返回上一级。两栏都不会越出已授权工程，进入详情后用左上方列表按钮快速切换文件。宽窗口并排显示列表和预览。
3. 关闭后从最近工程搜索并重开。项目记录只保存标识、来源绑定、名称、快照版本和上次打开时间。移除记录会释放对应的持久授权，保留源文件。授权失效时请重新选择目录。

### 打开方式与对照

- TXT、JSON、Markdown、CSV 等已支持的文本格式在开头最多 4 KiB 数据符合 UTF-8 文本特征时直接显示正文。这里验证文本编码和控制字符，不校验 JSON 等格式的语法。BIN、未知类型、检测到非文本内容的文件，以及还没有专用查看器的 DEX、ARSC 等，先显示「打开方式」。只能手动选择「十六进制」。切换后重新打开文件仍按规则判断，不记为默认关联。
- 长按主列表或快捷文件栏中的文件，或长按预览页顶部文件名，选择「打开方式」可在文本和十六进制间切换。取消会保留原文件和阅读位置。选择十六进制后，手机并排显示偏移、字节和对应字符。点选字节或字符会同步高亮，标题下方显示从零开始的偏移和字节值。宽屏可以手动展开 UTF-8 对照。
- 点左上角列表按钮展开快捷文件栏。连续切换文件时列表保持展开，点正文、字节、内容空白处或跳转位置可收起。点文本不会自动进入十六进制或对照。再次点列表按钮或按返回也可收起。当前快照内切回文件时会重新验证来源并恢复阅读位置。
- 上下连续滚动。点按或拖动底部进度条松手后按字节比例定位，两端可直接抵达文件头尾。百分比近似反映可见区域的字节位置。Hex 每行按地址定位，字符列与同一行共用滚动位置。UTF-8 文本以 1 KiB 为分段基准，向后查找邻近换行，超长行在字符边界软换行。非法字节及跨 Hex 行的后续字节用 `·` 提示。所有视图均为只读。

### 契约与边界

- `core/project` 保存工程身份。`core/workspace` 通过 `ReadSource` 统一内存、应用自有本地目录和系统授权目录。Android 的文档 ID 与授权逻辑仅在 `data` 层处理。只读接口没有写入、删除或执行文件的操作。
- 工程上限 256 个条目（含目录）、16 层，引用绑定工程、来源、版本和相对路径。关闭工程会释放缓存。小目录（合计至多 256 KiB）仍校验排序后的路径、类型和完整内容摘要，每次取窗口会重新扫描。含未知长度条目的来源降级为原有的限额顺序扫描，最多 16 MiB。原严格接口 `open` 和 `openWithPreview` 的默认总量上限仍为 16 MiB，`read` 最多返回 4 KiB。
- 对已知大小且合计超过 256 KiB 的目录，`browse` 只索引元数据，单文件最多 2 GiB。窗口装入前后检查授权及目录版本，按文件标识、路径、大小和来源提供的版本判断变化。来源不支持定位时提示换用本地文件。索引预览无法检测标识、大小和版本都不变的原位替换，不能用于确认完整内容、编辑或导出。
- `window` 单次最多返回 64 KiB。索引预览以 64 KiB 对齐读取，沿滚动方向预取相邻一块，同一快照共享 4 MiB LRU 原始字节缓存。每个可见视图以 4 KiB 步长更新约 16 KiB 的独立解码窗口，屏外不创建整份文件的行列表。快速切换会取消旧任务，系统阻塞调用可能延迟返回。内存紧张、关闭和版本失效会清理原始块。
- 调试版通过 `adb -s 127.0.0.1:7555 logcat -s AW.Window:I` 记录索引预览窗口。计数按工程累计，`source` 是应用实际收到的文件字节，含 `prefetch`，不含目录元数据或系统预读。`hits` 只统计按需命中，`cache` 是当前原始块总量，不代表进程内存。可用 `dumpsys meminfo` 和 `dumpsys gfxinfo` 分别检查应用 PSS 和滚动帧。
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

脚本使用 `ANDROID_HOME` 下或 PATH 中的 ADB，将调试应用和测试包安装到目标设备，保留同签名版本的已有数据。设备测试覆盖工程首页、版本信息、双栏目录、跨窗口滚动和跳转、Activity 重建、搜索重开、窄屏导航及文本与 Hex 切换。系统目录授权、替换和重启恢复另用自建样本手动验证。最后强制停止本应用并重新启动，检查前台 Activity，保留页面供手动查看。应用 ID 为 `io.github.kniv001.apkworkbench`。

[Android CI](.github/workflows/android.yml) 对 main 推送及拉取请求执行工具链测试、JVM 测试和 Lint，构建应用和测试包，并验证 APK 签名、应用 ID、启动入口和离线权限。MuMu 的安装与交互验证在本地单独执行。

## 后续 APK 验证目标

给定一份自建 APK 和指定的屏幕密度，找出启动图标对应的实际文件，解释选中它的原因，并列出其他共享引用。

1. 只读打开单个 APK，按需浏览可信条目，保持原件不变。
2. 从应用入口或别名追踪到资源 ID、命中的配置和文件。
3. 显示静态对照。缺少证据时标明未知范围，允许继续浏览无关条目。

这条路径应能在离线、未配置模型的情况下完成，全程无需安装或执行目标 APK。之后再按需求评估隔离草稿、资源修改、撤销和候选产物验证。
