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

## 检查与复现

```sh
./gradlew check :app:lintPlan assembleDebug assembleDebugAndroidTest assemblePlan
```

- 若缺少 SDK 组件，安装 Android 命令行工具并将 `sdkmanager` 加入 PATH。使用 Python 3.11 或更高版本运行 `python scripts/toolchain.py --install-sdk`，按需接受 SDK 许可。
- [Android CI](../.github/workflows/android.yml) 按提交中的版本声明准备构建环境，并检查[工具链下限](../gradle/toolchain-policy.toml)。升级 Gradle 时同步更新 [Wrapper](../gradle/wrapper/gradle-wrapper.properties) 和发行包校验值。
- Windows 上可运行 `.\scripts\verify-mumu.ps1 -Serial 127.0.0.1:7555` 安装调试包与设备测试包，执行交互测试并检查冷启动。序列号按实际设备调整。
