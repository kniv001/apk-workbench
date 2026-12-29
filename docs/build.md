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

两种版本可并存。测试版默认使用离线模型，可在模型菜单的「设置」中配置 API。在线请求仅发送本次输入的文字，工程引用查询仅在离线模型中可用。

## 检查与复现

```sh
./gradlew check :app:lintPlan assembleDebug assembleDebugAndroidTest assemblePlan
```

- 若缺少 SDK 组件，安装 Android 命令行工具并将 `sdkmanager` 加入 PATH。使用 Python 3.11 或更高版本运行 `python scripts/toolchain.py --install-sdk`，按需接受 SDK 许可。
- [Android CI](../.github/workflows/android.yml) 按提交中的版本声明准备构建环境，并检查[工具链下限](../gradle/toolchain-policy.toml)。升级 Gradle 时同步更新 [Wrapper](../gradle/wrapper/gradle-wrapper.properties) 和发行包校验值。
- Windows 上可运行 `.\scripts\verify-mumu.ps1 -Serial 127.0.0.1:7555` 安装调试包与设备测试包，执行交互测试并检查冷启动。序列号按实际设备调整。
