# 构建与安装

## 环境

安装 JDK 17、Android SDK Platform 36、Build Tools 36.0.0 和 Platform Tools。版本以[项目声明](../gradle/libs.versions.toml)为准。

- 设置 `JAVA_HOME` 和 `ANDROID_HOME`。Gradle 也可从本机 `local.properties` 的 `sdk.dir` 读取 SDK 路径。
- 使用仓库内的 Gradle Wrapper。首次构建需要联网下载依赖，无需安装 NDK 或 CMake。
- 下文使用 macOS 和 Linux 命令。Windows PowerShell 下将 `./gradlew` 换成 `.\gradlew.bat`。

## 构建和安装离线版

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

连接多台设备时，在 `adb` 后加 `-s 设备序列号` 指定目标。启动应用后选择「打开示例」即可体验。

| 版本 | 构建任务 | 联网权限 | 安装包 |
| --- | --- | --- | --- |
| 离线调试版 | `:app:assembleDebug` | 无 | `app/build/outputs/apk/debug/app-debug.apk` |
| API 测试版 | `:app:assemblePlan` | 有 | `app/build/outputs/apk/plan/app-plan.apk` |

两种版本可并存。测试版默认使用离线模型，可在模型菜单的「设置」中配置 API。选好在线模型后，点输入框旁的范围菜单。初次使用或更换模型、密钥后，默认为「仅消息」。

| 范围 | 发送到模型服务的内容 |
| --- | --- |
| 仅消息 | 本次输入的文字，不附带工程信息或历史。带引用的草稿需先移除引用或选择其他范围。 |
| 工程索引 | 工程名、类型、版本短标识、分组、相对路径、文件大小和相关对话。模型可以按需查目录和搜索路径。 |
| 只读文件 | 包含索引，并可请求文件片段，每次最多 1536 字节。文本用 UTF-8，二进制片段用十六进制。 |

引用会把本轮查询限制在所选文件和分组的并集。未加引用时，授权覆盖当前工程。每轮最多执行 6 次只读查询，不写入文件、不运行 APK。只复用同一会话、同一授权、同一模型、同一版本及相同引用范围内的近期完整问答，较长内容会截短。先用内置示例测试，避免向外部模型发送敏感工程数据。

## 只读资源溯源

导入单个 APK，在项目会话进入「项目结构 → 清单与资源溯源」。从启动入口、XML 里的资源引用，或资源表的搜索结果打开详情。切换目标密度可以核对命中的 ID、配置、表内偏移与文件路径。点路径可在结构树定位，再引用到会话。长按文件名仍可切换到原始文本或十六进制。无需模型或网络。

- 解析按需读取当前快照的文件。清单和 XML 各限 2 MiB，表限 12 MiB、10 万条配置记录。单次打开或溯源累计限 16 MiB，追踪限 12 层、32 次，最多展示 8 个静态图层。原件保持只读，超限、循环、缺失分包或未知格式提示未确认范围。
- 支持 UTF-8 源 XML、二进制 XML、常规及稀疏资源表、资源别名与直接文件引用。按 Android 版本及密度匹配，其他限定配置不作推断。复合资源只显示成员数。共同引用来自当前表、清单与实际读到的 XML，未扫描代码、其他分包或所有布局。
- 静态预览按内容识别 PNG、JPEG、WebP，也可显示纯色与简单填充矢量图层。不会加载目标应用的类或原生库，不模拟主题、系统遮罩、动画或桌面启动器合成。

### 复现六组图标查询

将 [无代码样本](../app/src/androidTest/assets/resource-probe.apk) 作为文件导入。样本由 [生成脚本](../scripts/resource_fixture.py) 使用本地 SDK 36 和 AAPT2 创建，运行 `python scripts/resource_fixture.py` 可重新生成。它只随设备测试包提供，不进入应用包。

| 启动入口 | 图标 ID | mdpi · 160 | xhdpi · 320 |
| --- | --- | --- | --- |
| Main | `0x7f010000` drawable/mark | res/blue | res/green |
| Alternate → Main | `0x7f020000` mipmap/mark | res/blue | res/green |
| Shortcut → Main | `0x7f010002` drawable/shortcut | res/blue | res/green |

第三个入口先引用 `0x7f010001`，经 `res/drawable/linked.xml` 的 `android:src` 回到 `0x7f010000`。两张图都没有扩展名。单测核对具体路径，设备测试另核对解码像素及导入前后的文件字节。

实现参考 [Android 资源二进制结构](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/libs/androidfw/include/androidfw/ResourceTypes.h)、[配置选择](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/libs/androidfw/ResourceTypes.cpp)和[组件别名说明](https://developer.android.com/guide/topics/manifest/activity-alias-element)。

## 检查与复现

```sh
./gradlew check :app:lintPlan assembleDebug assembleDebugAndroidTest assemblePlan
```

- 若缺少 SDK 组件，安装 Android 命令行工具并将 `sdkmanager` 加入 PATH。使用 Python 3.11 或更高版本运行 `python scripts/toolchain.py --install-sdk`，按需接受 SDK 许可。
- [Android CI](../.github/workflows/android.yml) 按提交中的版本声明准备构建环境，并检查[工具链下限](../gradle/toolchain-policy.toml)。升级 Gradle 时同步更新 [Wrapper](../gradle/wrapper/gradle-wrapper.properties) 和发行包校验值。
- Windows 上可运行 `.\scripts\verify-mumu.ps1 -Serial 127.0.0.1:7555` 安装调试包与设备测试包，执行交互测试并检查冷启动。序列号按实际设备调整。
