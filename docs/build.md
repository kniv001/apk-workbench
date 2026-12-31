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

回复默认跟随最新内容。上滑阅读前文时，正在生成的内容会继续追加，阅读位置保持不动。滑到底部或点下箭头可恢复跟随。

每次在线请求的输出预算为 4,096 个 token，每次网络响应最多 2 MiB。单条回复累计最多保存 16,384 个 UTF-16 代码单元。达到上限、连接中断或超时会保留已接收的正文和对应状态，不会自动续发。旧记录没有保存详细原因，无法回溯具体故障。

| 范围 | 发送到模型服务的内容 |
| --- | --- |
| 仅消息 | 本次输入的文字，不附带工程信息或历史。带引用的草稿需先移除引用或选择其他范围。 |
| 工程索引 | 工程名、类型、版本短标识、分组、相对路径、文件大小和相关对话。模型可以按需查目录和搜索路径。 |
| 只读文件 | 包含索引，并可请求文件片段，每次最多 1536 字节。文本用 UTF-8，二进制片段用十六进制。 |

引用会把本轮查询限制在所选文件和分组的并集。未加引用时，授权覆盖当前工程。每轮最多执行 6 次只读查询，不写入文件、不运行 APK。只复用同一会话、同一授权、同一模型、同一版本及相同引用范围内的近期完整问答，较长内容会截短。先用内置示例测试，避免向外部模型发送敏感工程数据。

## 工程对象、依赖图与 Overlay

从项目结构进入「依赖图」，搜索名称、路径或完整地址。单 APK 默认使用 `base` 命名空间。可用 `base:xml/AndroidManifest.xml` 找清单，用 `base:resource/0x7f040000` 或 `base:res/dimen/notification_action_icon_size` 找测试资源。DEX 方法和字段使用完整描述符，SO 用 `base:native/lib/arm64-v8a/libbridge.so` 区分 ABI。没有唯一声明时保留候选。同名对象以物理来源消歧。

- **版本与证据。** 依赖图读取已提交的版本链，按路径和字段取最近一次修改。草稿不进入图。撤销和恢复会更新修订号，旧对象引用随之失效。原始归档与字节查看保持只读。方法编辑后的边标注 Overlay 行号，原始指令的偏移仍指向导入时的 DEX。
- **关系。** 查看资源配置、属性引用、别名、文件来源、清单启动类、直接调用、字段读写、JNI 名称和动态库依赖。被引用数量按实际位置统计，影响范围按对象去重并包含所属文件。JNI 与动态库均为静态候选，无法证明运行时装载。
- **配置与来源。** 资源 ID 对应资源组。每个配置值都有独立地址，例如测试样本中的 `base:variant/0x7f010000/d160-v0#1080`。最后一段包括密度、SDK 和当前快照的表内偏移，未知限定符带 `-other`。省略偏移可能匹配多个变体。点「查看来源」可回到该行。XML 属性指向资源组，变体再指向别名或文件，单独编辑一个变体不会把其他配置标为已改。
- **分页。** 「加载更多」展开当前段的对象或关系。「继续扫描」进入下一段，资源组详情可保留「被引用」等视图。每段覆盖至多 256 个资源配置、48 个 XML、4 个 DEX、8 个 SO 和 128 个其他条目。普通浏览的依赖、被引用和计数按段展示。点「影响范围」会单独读取跨段关系。屏幕每批 32 个对象或 24 条关系，工具每页至多 12 条。来源、版本或引用范围发生变化后须重新查询。
- **按需展开。** 进入依赖图后才开始解析。自动读取代码条目每个至多 6 MiB，合计 12 MiB，按未压缩尺寸估算。较大条目可单独选择「加载此文件的依赖」。已修改条目优先，校验编译产物来源时可能需要整包校验。概览最多 4096 个对象和 8192 条关系，资源、XML、DEX 和 SO 另有各自的扫描预算。标有「部分解析」时，零项结果不能证明没有引用。
- **会话。** 离线示例可输入 `依赖图`、`变更层`、`谁引用 dimen/notification_action_icon_size`、`影响范围 base:resource/0x7f040000` 或 `依赖闭包 base:xml/res/layout/first.xml`。指定引用后仅查询这些文件。外部模型仅在只读文件授权下获得 `inspect_objects`，支持 `search`、`changes`、`incoming`、`outgoing`、`impact` 和 `closure`。把 `next_cursor` 原样传入 `cursor`，保持查询、模式、路径及授权范围不变。空页也可能有下一段，不要同时传 `offset`。离线按回复末尾的命令续查，例如 `谁引用 dimen/notification_action_icon_size @1.0`。原始文件和原始 DEX 指令仍由已有工具查看。

### 跨段影响分析

从项目结构打开「依赖图」，选择一个对象，点「影响范围」。切换方向时复用同一份已解析的图。点结果可以继续查看对象、回到来源或引用到会话。

- **受影响对象**对应 `impact`，沿引用反向查找使用者和所属文件。**依赖闭包**对应 `closure`，沿正向边查找依赖，也包括文件、类或资源组包含的成员。
- 按最短距离排列，同一对象只出现一次，不把环路起点计为结果。第 1 层是直接对象，后续层是间接对象。关系数量与去重后的对象数量可以不同。工具返回 `depth`、`via`、`via_path` 和边证据，可沿中间对象追溯到查询起点。作用域、快照或 Overlay 修订变化后需重新查询。
- 只在当前可见范围内解析。每类输入合并至多 16 段，合计至多 12,288 个对象、24,576 条边和 约 210 万个索引字符。各段 XML 读取预算 4 MiB，合计 32 MiB。代码按未压缩大小计入预算，自动解析单个最大 6 MiB，跨段合计最多 64 MiB，含显式展开和已修改的代码条目。资源表只解析一次。完整读入且不超过 64 KiB 的压缩 XML 可以直接在内存里解压并核对长度与 CRC。
- 结果中的段数表示合并的输入范围。待展开文件、未解析边和歧义边分别计数。未解析和歧义的边不参与遍历。命中预算或单个工厂解析不全时只展示已确认的静态证据。结果不能证明运行时可达性。
- `CrossSegmentTest` 默认使用小型自建样本。大文件复测在已有 `access-compressed-mixed.apk` 夹具的前提下运行 `python scripts/graph_impact_fixture.py`。将生成的 `.gradle/large-dex/impact-probe.apk` 放入 Debug 应用私有缓存，向 AndroidJUnitRunner 传入 `-e class io.github.kniv001.apkworkbench.CrossSegmentTest -e impactProbe true`。按需添加 `-e expandCode true` 展开 `classes8.dex`，或另跑 `-e sampleMemory true` 采样内存。查看日志标签 `AW.Impact`。计时从完成挂载后的建图开始，不包含 APK 导入、网络推理或屏幕绘制。

### 依赖图增量索引

首次查询按需解析可见的 APK 条目，在应用私有缓存中保存 XML 引用、资源表与变体、DEX 声明与指令引用、SO 导出和依赖。重开工程仍可复用。跨段查询可在相同授权范围内增量更新关联和影响范围。目录工程和内置样本不写入这份缓存。

- 提交后，下一次查询按条目重建变更的部分。改动同一 XML 的两个属性只重建一条。已修改的编译 XML 还依赖校验所用的资源表版本。未修改的 XML 只保留原始名称或 ID，随当前资源表重新解析目标。草稿不参与索引，撤销和恢复可复用保留的旧内容。旧游标和对象引用仍然失效。
- 索引可由系统回收。删除工程时清理对应记录。按最早写入顺序淘汰，最多 24,000 条、32 MiB 有效载荷。SQLite 页、路径和日志另占空间。每条最多 768 KiB，每次查询暂存写入最多 6 MiB。超限结果当次照常使用。损坏记录按需重建，存储不可用时退回即时解析。原有解析预算、快照验证及编译修改的整包来源校验仍然生效。
- 用上节的大文件夹具，连续两次启动 AndroidJUnitRunner。两次均传入 `-e class io.github.kniv001.apkworkbench.IncrementalGraphTest#reopenChangeUndoAndRepair -e impactProbe true`，第一次加 `-e phase cold`，第二次加 `-e phase resume`。测试只清空专用工程的索引和编辑记录，显式展开 `classes8.dex`。单独采样时两次均追加 `-e sampleMemory true`。连续重查可在第二次追加 `-e repeats 30`，测试支持 1 到 50 次。查看 `AW.Index` 日志，`us` 从挂载后读取版本计至影响范围遍历完成，`commit_us` 单列提交耗时。堆与 PSS 单位为 KiB，`read`、`archive`、`inflated` 分别是工作区交付量、归档读取量和解压量，单位为字节，不含 SQLite 读写。

### 同一工作区的增量关联

- 工作区只保留最近一次跨段查询的图和最近一次遍历。再次查询先核对快照、当前授权、焦点、展开项、提交版本与条目内容。匹配时可以直接复用。关闭工作区或释放内存时丢弃这份图，SQLite 条目索引仍可复用。
- 提交、撤销或恢复后，按当前版本重建对象引用。声明候选、操作数和证据一致的边可继续使用。有序关联列表发生变化时，广度优先遍历从最早受影响的一层重新展开。若变化触及起点，则从头遍历。资源表覆盖完整、条目未改且引用证据齐全时，可复用 XML 的引用记录。重新排序仍须保持与完整建图一致的跳转顺序。
- 同一挂载内，读图可复用完整校验产生的 SHA-256。每次重新检查读取授权、文件设备号、inode、大小、修改及状态变更时间。时间戳精度不足时仍逐次计算。重新挂载或释放内存后首次读取已修改的编译条目，会重新核对整包。提交、候选复读及导出继续使用完整校验。
- 使用同一大文件夹具向 AndroidJUnitRunner 传入 `-e class io.github.kniv001.apkworkbench.IncrementalGraphTest#mountedGraphUpdatesMatchStrictRebuilds -e impactProbe true -e repeats 30`。对照组追加 `-e reuse false`，保留磁盘索引并禁用跨请求图和摘要复用。两组均可单独追加 `-e sampleMemory true` 采样。日志标签 `AW.Join` 中，`live` 表示直接复用整图，`replay`、`bound`、`kept` 分别记录重新组图时复用的 XML 条目数、沿用的绑定数和保留的遍历步数。性能用例额外做禁用依赖缓存的对照建图，逐一核对节点、边和影响范围。

### 跨文件提交

1. 编辑后直接返回，保留两份或更多草稿。打开「草稿箱与版本 → 批量提交」，勾选基于当前工程版本的草稿。旧草稿须先另存。同一文本文件、XML 字段、资源配置或 DEX 方法不能重复选择。
2. 点「预检所选改动」，逐项检查前后值，点「合并为一个版本提交」。预检按合并后的修改检查，每次提交再核对基线、草稿修订和来源。提交只移除选中的草稿。单项失败时整批保留，原件不变。
3. 在版本记录里整批撤销或恢复。需要 APK 时另行「验证候选 APK」，只包括已提交的二进制 XML、ARSC 和 DEX 方法修改。普通文本保留在工程内。

单元测试 `core.objects.ProjectGraphTest` 覆盖命名空间、歧义、循环与草稿分支。设备测试 `ProjectGraphTest` 在临时目录组合自建资源、多 DEX、双 ABI ELF 夹具，验证共享引用与分页、变体定位、批量预检、SQLite 写入中断、整批恢复、候选复读、方法调用替换、AI 授权和界面跳转。可选传入 `-e graphProof true` 保留截图，并在调试应用缓存中已有 `access-probe.apk` 大 DEX 夹具时复测首次建图与单文件展开。

## DEX 只读浏览

- 在项目结构点「DEX 类浏览」，多个 DEX 时先按文件路径选择。也可在文件列表直接打开有标准文件头的 `.dex`。对不匹配、损坏或暂不支持的格式，可手动选择「打开方式 → 十六进制」。结构树只按路径列出候选，尚未核对内容。
- 支持标准小端 [DEX 格式](https://source.android.com/docs/core/runtime/dex-format) 035、037、038、039、040。每个文件最多 128 MiB。041 容器、CompactDex 和优化产物暂不支持。按需检查索引、范围、变长整数和字符串，浏览时不做全文件校验、反编译、加载或执行。方法编辑另行校验目标 DEX。
- 搜索包名和类名，点开查看父类、接口、字段和重载方法签名。点方法查看访问标志和可用的代码项信息，最多展示开头 64 个 16 位代码单元。顶部方法 ID 数包括引用，类内仅列声明。字符串按 MUTF-8 解码。点版本号额外核对映射表，大压缩条目可能因此展开到文件尾。
- 工作区按 64 KiB 窗口读取，单次解析只读借用最多 8 个窗口，限制 256 次窗口取用与约 419 万个 UTF-16 单元。DEX 的压缩前缀和未压缩页在同一工作区内复用，窗口读取量与顺序解压量分别计量。滑动按 32 行调整范围，一次最多取 96 行。筛选按游标继续读取，滚动时只加载附近的结果。单类最多 8,192 个声明。超限时给出提示。
- 文件引用限定文件范围。「引用类」再附带该文件的类定义序号，点会话标签可回到对应类。离线模式可以问「有哪些 DEX 类」或引用类后问「有哪些方法」。在线工具 `inspect_dex` 只在「只读文件」权限和范围内存在 DEX 时开放，按相对路径查询类或用 `class_index` 查询成员。省略 `class_index` 时可用 `section=methods` 或 `section=fields` 查询当前文件的成员 ID 和符号，结果可能包含外部引用。此工具不返回字符串池或方法体。每次最多检查 512 项、返回 16 条，空页也可用 `next_offset` 续查。类序号用来定位，读取授权仍以文件为单位。
- 构建时传入 `-PdexBrowser=false` 可关闭专用入口与 DEX 查询，保留文件索引和通用查看器。运行 `python scripts/dex_fixture.py` 可重建测试用的 `browse-probe.dex`。先运行 `python scripts/export_probe.py` 再生成 DEX 样本，会额外得到 `.gradle/dex-browser.apk`，包含未压缩、压缩和截断的 DEX，仅供静态浏览。

### DEX 索引搜索

- 默认在当前 DEX 的「类」「字符串」「方法」「字段」之间切换。输入最多 128 个字符，按忽略大小写的子串匹配。类名可按包名搜索，方法和字段可按成员名、类型描述符或完整签名搜索，例如 `score(I)I`。搜索对象是当前导入版本的原始索引。未提交草稿和方法指令正文不在搜索范围。
- 每批最多扫描 512 个物理 ID，返回最多 48 项。游标是所选表的下一个物理位置。命中稀疏时自动续查，结果多时随滚动追加。进度显示已查、命中和跳过数量。切换标签、文件或关键字会取消之前的读取。坏记录单独跳过，读取预算耗尽时换新读取器从该条继续。
- 搜索只读索引及其引用的名字和原型。保留当前查询的数字 ID，每 1,024 项分配一次，最近 160 条预览各最多 384 个 UTF-16 单元。长字符串展示匹配附近的内容，点击后读取完整支持范围内的字符串。纯 ASCII 长串可在复用缓冲区内匹配，遇到其他编码回到 MUTF-8 解码器。
- 点击方法或字段后在可见 DEX 中定位声明，核对类描述符、种类和完整签名。返回时保留筛选和滚动位置。只在明确打开 Smali 或启动预生成时写入 Smali 缓存。
- 要复现大文件搜索，用下文随机访问脚本中的样本将 `access-stored-mixed.apk` 或 `access-compressed-mixed.apk` 复制至调试版缓存的 `access-probe.apk`，使用同一组 `$serial`、`$pkg` 变量运行以下命令。测试记录静态索引扫描用时和增量读取量，验证跳转第 609 条命中、查看 Smali、返回和快速改词。单文件扫描后，复用当前缓存，跨三个 DEX 查找 `Payload1335;->calc0(I)I`。`scanUs` 和 `resolveUs` 分别记录跨文件扫描和声明核对耗时，`window` 为两者合计的工作区窗口增量字节。

```powershell
adb -s $serial shell am instrument -w -e dexSearchUi true -e class "$pkg.SmaliTest#largeDexSearchAndRestoreScroll" "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb -s $serial exec-out run-as $pkg cat cache/dex-search.txt
```

### 跨 DEX 搜索和声明跳转

- 多文件项目中，点「当前 DEX」切到「全部 DEX」，输入关键词。四个标签共用按文件和物理 ID 续查的游标。结果显示路径和文件内编号。同一符号可能出现在多个文件中，点击任意一条都按所属类和签名重新查声明。坏文件和坏记录分别计数。
- Smali 里的方法调用、字段读写行可点。查看目标后关闭可回到调用处。最多连续进入 6 层。方法匹配参数和返回类型，字段匹配字段类型。类中无直接声明时只沿明确的父类链检查，构造方法不继承。接口顺序、虚调用实际分派和运行时加载的类超出静态索引范围。
- 一次定位最多查 32 个可见文件、16 层父类和 64 次类查询，最多列 32 个候选。重复定义时列候选，文件损坏、范围超限或继承关系无法确认时提示检查不完整。只有扫描完整且结果唯一时自动进入。此处是浏览预算，写回仍按编辑器的限制执行。
- 在声明或 Smali 里点「引用」，会话会记录文件、类序号、成员种类和文件内编号。离线可问「查找方法 Worker;->scale(I)I」或「搜索字段 VALUE:I」，最多查 8 页、定位 4 项，点来源可回到成员。会话引用限定文件范围，只引用调用文件时，其他文件里的声明不可见。
- 在线工具 `inspect_dex` 沿用「只读文件」授权。跨文件查询省略 `path`，传 `query` 和 `file_index=0`。默认查类，`section=methods` 或 `fields` 查成员。续页同时使用 `next_file_index` 和 `next_offset`，空页也可能有后续。定位仅传 `path`、`section`、`resolve_id`。结果含状态和最多 4 条声明的文件、类序号与编号。只有 `FOUND` 表示范围内唯一，另有 `MISSING`、`AMBIGUOUS`、`PARTIAL`。
- 用 `python scripts/method_fixture.py --links` 重建自有三 DEX 样本 `links-probe.apk`。安装调试版及测试包后运行以下用例。它会挂载样本、点击搜索结果和 Smali 指令、验证会话引用及重复声明，不调用外部模型。

```powershell
adb -s $serial shell am instrument -w -e class "$pkg.CrossDexNavigationTest" "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
```

### 从声明反查跨 DEX 引用

- 在方法或字段详情点「查找引用」。Smali 底栏也能反查当前方法。结果逐条列出调用、读取或写入、操作码、调用方和原始路径。同一调用方重复使用同一成员会保留多条。点结果直接进入 Smali，滚动并高亮对应指令，关闭后保留结果列表。偏移 `+0x…` 从调用方法第一条指令算起，单位为 16 位代码单元。
- 反查和标记只读取导入版本。草稿、已保存的编辑正文和无指令位置的缓存不会覆盖原始定位。只确认指令中显式引用相同所属类和完整签名的调用及字段读写。通过其他类名继承访问、运行时分派、反射、动态调用点、常量内联以及字段的编码初值不计入直接使用。声明重复或不能唯一核对时停止查询。无法解码的记录单独计数，扫描不完整时不据此断言没有引用。
- 按文件核对本地 ID，无对应符号就跳过整份 DEX。有对应 ID 时只查类中的代码位置，命中后再解析调用方签名。按指令宽度跳过操作数、switch 表和数组载荷。每页限一个文件、32 个类、128 个方法体，累计达到 65,536 个代码单元后换页，单方法仍限 16,384 个单元。界面每页最多取 24 条，按滚动位置继续。关闭窗口会取消扫描。
- 可以直接问离线会话「谁调用了 Worker;->scale(I)I」「谁读取 Worker;->VALUE:I」或「谁写入 Worker;->VALUE:I」。也可先引用声明，再问「查找引用」。有引用时只查其文件范围，跨文件需同时引用相关文件或代码分组。通过文字匹配声明最多查 12 页，反查最多 32 页、列出 8 处，点来源可还原指令位置。
- 在线工具 `inspect_dex` 使用已确认声明的 `path`、`section`（`methods` 或 `fields`）和 `usages_id`，后者是声明在该文件中的成员 ID。每页最多 4 处，用 `next_usage_cursor` 作为 `usage_cursor` 续查，空页也要检查游标。结果含调用方路径、类和方法编号、访问类型、操作码、位置及跳过数。沿用只读授权，不返回整段方法体。
- 上面的 `CrossDexNavigationTest` 覆盖重复调用、字段读写、无命中、会话来源和权限。大样本用例 `largeDexSearchAndRestoreScroll` 还会反查没有调用方的目标，并记录 `reversePages`、方法数、耗时、窗口读取、归档读取与解压增量。Java 堆在每页结束采样，进程 PSS 只记录起止值，这两项都可能漏掉短时峰值。

### Smali 方法预览与后台缓存

在有代码的类中点「Smali」，或打开指定方法的详情再点「Smali」。按方法显示签名、寄存器、指令、引用、分支、数据区和支持的异常处理，底部可切换当前类的上一方法和下一方法。已提交的方法显示相应版本的编辑正文。未保存的草稿留在编辑器中。

- 只生成当前方法的只读预览。单节最多 16,384 个 16 位代码单元、256 KiB UTF-8，单个字符串最多 65,536 个 UTF-16 单元。沿用 DEX 读取、引用和异常表预算。暂不展开注解、调试行号、动态调用点等信息。无法生成时仍可查看方法详情里的原始代码单元。编辑、预检与候选复读各自读取原件，不依赖预览结果。
- 应用缓存目录中的 `smali-sections.db` 按项目快照、条目路径与大小、已提交版本、渲染器版本、类和方法编号区分内容。每节单独压缩，读取时检查长度、解压完成状态和 CRC，坏节按需重建。命中仍核对工作区快照。限制为 8,192 节、32 MiB 压缩负载，数据库页、索引和日志另计。淘汰时优先回收用户未打开的预生成结果。
- 「缓存此 DEX」启动一个进程内任务。关闭预览后可继续浏览，回到 Smali 可查看进度、暂停或继续。每完成一个类写一次断点，最多保留 64 个断点。中途暂停后从未完成的类继续，已落盘的方法可复用。「清除进度」只清断点。完成后会报告跳过的项数，缓存仍可能按容量被淘汰。
- 关闭工作区或系统回收进程后，重新打开同一版本的 DEX，手动点「继续」。系统清理应用缓存也会清掉断点，届时可重新生成。移除项目时清理对应缓存和进度。

## DEX 方法编辑

1. 导入自有的单个 APK，打开 `./apk/classes.dex` 或 `classes2.dex` 等根目录 DEX。进入类，点有代码的方法，再点「编辑方法」。目标由文件路径、类描述符、方法名、参数和返回类型共同确定。代码偏移只用于查看原件。
2. 第一行 `.locals N` 声明局部寄存器数，`v0` 起为局部寄存器，`p0` 起为参数。实例方法的 `p0` 保留给自身。使用十进制整数和双引号字符串。支持的指令可在编辑页查看。修改后可从菜单查看差异，直接返回会保留草稿。
3. 「保存」会预检并提交到工程版本。原始指令、文件和会话引用仍取自导入快照。类页的「草稿箱」可恢复未完成的编辑、撤销、重做或验证候选 APK。旧草稿须先另存到当前版本。编辑器不加载或执行导入代码。
4. 仅支持限额内、可完整往返验证的短方法，参数和返回类型限 `int`、`String`、`long`、`double`，另允许 `void` 返回。最多 16 个寄存器、32 条可执行指令、64 个可执行代码单元，含分支表和填充共 192 个代码单元。字符串最多 512 个 UTF-16 单元，不支持控制字符、引号或转义。构造器、无方法体、超出支持范围的异常处理和未知指令保持只读。保留签名并移除被改方法的旧调试行号。
5. 目标 DEX 每份最多 16 MiB、8,192 个类、32,768 个方法 ID 和 65,535 个字符串，设备预算可能进一步缩小可编辑范围。预检核对来源、父版本、原文和寄存器类型，使用 [Google dexlib2](https://github.com/google/smali) 整体重写被选 DEX。浏览未修改的文件仍按窗口读取。
6. 验证时重新打开源包与候选。工作台的只读解码器按 [Dalvik 指令格式](https://source.android.com/docs/core/runtime/dalvik-bytecode) 解读选定方法，核对真实寄存器、操作数、常量与返回值类型。将原方法体放回候选的内存视图后，比较两边经 dexlib2 规范化的内容，核对其他方法、控制流及异常处理。再检查候选重序列化一致性，排除隐藏的额外字节。未选条目逐一比较摘要。签名前后重复复读，导出后核对文档摘要和证书。静态验证覆盖这些约束，运行结果仍需对照样本。

### 大型 DEX 的读取与编辑

- 仅浏览时复用工作区的 64 KiB 窗口。打开编辑器需要绑定原包摘要，校验 DEX 的 CRC、Adler-32 和 SHA-1，完整性检查需要一次顺序读取。对超过 512 KiB 的条目，未压缩时直接定位私有快照，压缩时流式解压到临时文件。索引使用 8 个 16 KiB 页，按类型描述符二分查找，用数字索引定位类定义，按需解码目标类与被调用类。临时文件在操作结束时删除。
- 每份 DEX 的初筛上限取应用最大堆的 1/12，最低档 2 MiB，最高档 16 MiB。48、96、192 MiB 堆分别对应 4、8、16 MiB。还按文件长度、类、字段、方法、字符串、注解条数估算成本，超过堆的一半则拒绝。超过 512 KiB 时，打开编辑器或分配整份输入前需有至少 12 MiB 加文件大小的 7 倍可用堆。各轮写回前再次检查余量，必要时请求回收。超限保留只读浏览。
- 写回时在原始字节上检查注解与静态数组所在节的边界，单个容器最多 16,384 项，最多嵌套 16 层，两节合计最多 4,194,304 项。超限时拒绝写回，不截断内容。只读打开类树无需扫描这些值。
- 同一进程仅运行一组重写。大文件仍需载入完整输入。重写输出和延后排列的代码段分别使用限长的私有临时文件，代码段用 64 KiB 缓冲复制。超过 512 KiB 时预检执行一次完整试写，独立解码新方法，核对版本、访问标志、指令、引用、类型和校验和。对小文件同时核对整个方法图。正式生成候选及签名前后始终完整核对。复读先保存原件的规范化摘要和所选方法体的独立副本，再读取候选，避免同时保留两份完整输入。
- 提交时重新核对原包摘要。仅当草稿、父版本和已提交修改全部一致时，才复用一次成功预检。生成候选及签名导出时仍从归档独立复读。候选可能因新增引用或重排而增大，结果也须满足预算。修改前请预留原包副本、候选和临时 DEX 的存储空间。

#### 随机访问和只读映射

- 打开 APK 只建目录。工作区的 64 KiB 页共用 4 MiB 内存缓存。DEX 解码器可直接读取完整缓存页，普通窗口调用仍返回私有副本。
- 大于 512 KiB 且不超过 128 MiB 的 `.dex` 以工作区挂载和 ZIP 条目为单位复用私有临时文件。未压缩条目按偏移读原包，把实际读到的页紧凑追加，复访按页号定位。私有存储不可用时，未压缩条目退回直接读取。压缩条目各自保留 DEFLATE 状态，首次跳到远处仍需顺序解压到目标，回跳只读已有前缀。只有展开至末尾并核对长度和 CRC 后才完成整条校验。
- 最多保留 3 个大 DEX 和 1 个普通压缩条目，合计最多 128 MiB 临时数据。空间不足时优先淘汰最近最少使用的其他条目。切换文件可以复用缓存，关闭工作区、收到内存回收通知、来源失效或权限撤销时释放。缓存不跨挂载持久化。
- 映射使用 `FileChannel.map(READ_ONLY)`，每段最多 256 KiB，每条目最多持有 8 段。只映射已写入的私有文件和编辑事务内的稳定快照，避免外部文档被截短后访问无效地址。映射不可用时退回按偏移读取。Windows JVM 直接按偏移读，以便及时删除临时文件。清空引用后实际解除映射的时间由运行时决定。
- 仅复用浏览数据。预检、候选检查和导出保持独立的来源校验和复读，修改不会写入映射或原 APK。

#### MuMu 随机访问复现

先安装离线调试版和测试包。以下脚本生成带相同 DEX 负载的未压缩与压缩归档。测试使用本地生成的样本，不运行其中的代码。

```powershell
python scripts/method_fixture.py --profile code --large 1336
python scripts/method_fixture.py --profile annotations --large 1049
python scripts/method_fixture.py --profile mixed --large 1336
python scripts/dex_access_fixture.py
python scripts/dex_access_fixture.py --mixed
$serial = '127.0.0.1:7555'
$pkg = 'io.github.kniv001.apkworkbench'
foreach ($variant in 'stored','compressed','stored-mixed','compressed-mixed') {
    $transfer = '/data/local/tmp/awb-' + [guid]::NewGuid().ToString('N') + '.apk'
    adb -s $serial push ".gradle/large-dex/access-$variant.apk" $transfer
    adb -s $serial shell "cat $transfer | run-as $pkg sh -c 'cat > cache/access-probe.apk'"
    adb -s $serial shell rm -f $transfer
    adb -s $serial shell am instrument -w -e dexProbe access -e class "$pkg.LargeDexTest" "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
    adb -s $serial exec-out run-as $pkg cat cache/access-stats.txt | Set-Content ".gradle/large-dex/access-$variant.txt" -Encoding utf8
}
```

每组重新挂载 3 次，保留系统页缓存。`first` 为首批 16 个类，`target` 为切回并定位一个方法，`repeat` 为重复定位 20 次，`random` 为 96 次随机类及指令读取，`alternate` 和 `revisit` 为相同顺序的 96 次跨 DEX 4 KiB 读取，`tail` 检查末尾映射表，`rebuild` 验证回收后能重建。每次读之前重新创建解码器或请求工作区窗口。挂载、界面渲染和文件选择耗时不计入首批类读取。

`us` 是阶段总微秒，`median` 和 `p95` 是本轮单次请求的微秒数。`archive`、`inflated`、`window`、`mapped`、`reused` 分别计原包读取、解压输出、工作区新加载、映射提供、复用私有文件的逻辑字节数。它们可能重叠，均无法直接换算成物理磁盘 I/O。`disk` 计当前有效临时内容，`resident` 计工作区缓存数据。堆和进程 PSS 记录起始和采样峰值（KiB），约 10 ms 采样一次，包含阶段首尾，可能漏掉短峰值。

#### MuMu 分节缓存复现

使用上一节的四组样本，把循环内的两条测试和取数命令替换为以下命令。最后保留 `compressed-mixed` 样本，运行额外的手机界面测试。

```powershell
# 循环内
adb -s $serial shell am instrument -w -e dexProbe smali -e class "$pkg.LargeDexTest" "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb -s $serial exec-out run-as $pkg cat cache/smali-stats.txt | Set-Content ".gradle/large-dex/smali-$variant.txt" -Encoding utf8

# 循环后
adb -s $serial shell am instrument -w -e smaliUi true -e class "$pkg.SmaliTest" "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
```

每种打包方式测试 3 轮。预取方法定位符后关闭原挂载，每轮重建工作区与空分节库。计时从请求方法到返回文本，包含快照核对、必要的解压和磁盘读写，不含挂载、定位符准备及排版。保留操作系统页缓存。

- `first` 首次生成，`repeat` 原位重复 20 次，`random` 以固定种子跳转 96 个新方法。`uncachedRepeat` 和 `uncachedRandom` 在原有 DEX 页缓存基础上绕过 Smali 库，核对相同顺序的文本散列。
- 关闭分节库并释放工作区窗口与临时映射，重建控制器后执行 `reopen` 和 `revisit`。检查命中次数，且工作区窗口、归档与解压量均不增长。`disk` 指分节库、WAL 和共享内存文件的总字节数。`heap` 和 `pss` 分别为进程 Java 堆及 PSS 的起始值与约 10 ms 采样峰值，单位 KiB。
- 末轮在第 10 个类后请求暂停，检查进度保持不变，关闭分节库、重建控制器并恢复。小样本测试清除断点，混合样本继续至扫描完成。`workerFrom` 记录恢复后开始采样的类位置，`packed` 是保留的压缩负载字节数，`afterWorker` 复查前台用过的 96 节。

#### MuMu 编辑复现

先构建并安装离线调试版及测试包。以下 PowerShell 命令在本地生成带 3,940 个额外类的测试包。样本和计量结果留在本地，常规设备回归使用内置小样本。

```powershell
python scripts/method_fixture.py --large 3940
$serial = '127.0.0.1:7555'
$pkg = 'io.github.kniv001.apkworkbench'
$transfer = '/data/local/tmp/awb-' + [guid]::NewGuid().ToString('N') + '.apk'
adb -s $serial push .gradle/large-dex/probe-3940-compressed.apk $transfer
adb -s $serial shell "cat $transfer | run-as $pkg sh -c 'cat > cache/dex-probe.apk'"
adb -s $serial shell rm -f $transfer
adb -s $serial shell am instrument -w -e dexProbe edit -e class "$pkg.LargeDexTest" "$pkg.test/androidx.test.runner.AndroidJUnitRunner"
adb -s $serial exec-out run-as $pkg cat cache/dex-stats.txt
```

生成器加 `--stored` 可将 DEX 保持为未压缩条目。将上面的样本路径换成下表中的文件（均位于 `.gradle/large-dex/`），把参数加在 `am instrument -w` 后。每次运行前重新传入匹配的样本。

| 场景 | 生成器参数 | 文件名 | 测试参数 |
| --- | --- | --- | --- |
| 密集指令 | `--profile code --large 1336` | `probe-1336-code-compressed.apk` | `-e dexProfile code` |
| 密集运行时注解 | `--profile annotations --large 1049` | `probe-1049-annotations-compressed.apk` | `-e dexProfile annotations` |
| 超过 16 MiB | `--profile annotations --large 1060` | `probe-1060-annotations-compressed.apk` | `-e dexProfile annotations`，改用 `-e dexProbe reject` |

`dexProbe` 取 `edit` 时测编辑、候选复读和撤销恢复，取 `sign` 时用临时工程证书额外导出两版自建样本，取 `reject` 时断言仍能浏览、编辑被拒绝且没有新版本。生成器依赖本机 SDK 的 D8，边界样本以实际输出字节数为准。测量使用真实工作区、编辑数据库和导出流程，不含键盘与界面操作耗时。

可加 `-e dexHoldMiB 96` 让测试进程实际占用并持有 96 MiB 堆，结束时释放引用。最大值为 128 MiB 且须给进程留出至少 48 MiB。192 MiB 堆下可用 480 个代码类或 384 个注解类测试压力下的编辑，用上表两份临界样本测试提前拒绝。它只模拟堆余量下降，无法覆盖系统回收进程或真实小堆设备的全部行为。

`archive` 为原包读取字节，`inflated` 为浏览时的顺序解压量，`window` 为窗口加载字节，`dexRead` 为从 ZIP 条目读出的 DEX 字节，`index` 为索引分页访问量，`written` 为各次重写输出字节。不同层的统计会重叠，不能直接相加。堆占用和进程 PSS 以 KiB 记录起始值和每约 15 ms 采样的最大值，可能漏掉短峰值。PSS 包含共享内存的按比例分摊。

### 双 DEX 运行对照

用 `python scripts/method_fixture.py` 可重建无权限的测试夹具 `app/src/androidTest/assets/method-probe.apk`。常规构建使用已提交的夹具。导入后选择 `classes2.dex` 内的 `Calculator.score(I)I`，将原来的加 2 改成下面的方法体。

```smali
.locals 1
mul-int/lit8 v0, p0, 3
add-int/lit8 v0, v0, 1
return v0
```

保存、撤销、恢复后验证候选，再签名导出。在隔离测试设备上分别启动同证书的原版和修改版，预期 `score(6)` 从 8 改为 19，重载 `score()` 保持 42。可将两包的 `classes2.dex` 分别解到临时目录，用 SDK 的 `dexdump -d` 核对。设备测试 `MethodWriteTest` 默认仅在应用私有目录验证导出并清理。传入测试参数 `-e methodProof owned` 可在离线版缓存保留两份已签名样本和界面截图，测试本身不安装样本。

### 分支、跳转与调用

- 标签单独占一行，形如 `:low`。标签名由字母、数字和下划线组成，首位不能是数字。支持 `if-eq/ne/lt/ge/gt/le` 和各自的零比较形式（如 `if-lez`），以及 `goto`、`goto/16`、`goto/32`。写回按指令长度计算相对偏移。复读从实际指令边界和有符号位移重建目标，按目标指令序号统一标签，单纯改标签名不会产生新版本。
- 支持 `invoke-static`，跨类仅允许同一 APK 内公开类的公开静态方法。实例方法可用 `p0` 调用本类的 `invoke-virtual` 和私有 `invoke-direct`。通常最多 5 个寄存器，连续区间用 `/range` 和 `{p0 .. p1}`。按完整类名、方法名、参数和返回值解析声明。若读取调用结果，`move-result`、`move-result-object` 或 `move-result-wide` 必须紧跟匹配的非 void 调用。拒绝未知引用、外部依赖、类归属冲突和未支持的分派方式。
- 预检沿条件分支、多路分支、异常边、跳转和顺序路径检查赋值与类型。循环回边重新参与合流。只有所有到达路径都赋予相容类型才允许读取寄存器。拒绝跳入指令中间或结果读取指令、不可达代码、越过方法末尾、缺失标签和没有返回或抛出路径的循环。检查不能证明循环一定终止，也不能证明被调用方法没有副作用。出错后保留草稿，编辑器标出出错行及原因。
- 复读按 [Android 指令格式](https://source.android.com/docs/core/runtime/instruction-formats) 解码分支、参数寄存器和调用引用，核对方法声明、结果读取、`outs_size` 和跳转拓扑，再对照提交计划。未选方法仍用规范化比较。涉及对象构造或其他未知指令的目标保持只读。

用 `python scripts/method_fixture.py --flow` 可重建 `app/src/androidTest/assets/flow-probe.apk`。在 `classes2.dex` 打开 `Calculator.choose(I)I`，将输入为正时的操作改为调用已有的 `twice(I)I`，其余输入取相反数。

```smali
.locals 1
if-lez p0, :low
invoke-static {p0}, Ldev/kniv001/workbench/flowprobe/Calculator;->twice(I)I
move-result v0
goto :end
:low
neg-int v0, p0
:end
return v0
```

先把第 5 行临时改为 `goto :absent`，确认预检指出第 5 行、版本未推进。修正后保存并验证候选。原版和修改版以同一测试证书签名，分别启动，正数 6 的结果从 8 变为 12，零从 2 变为 0，负数 −3 从 0 变为 3。`score()` 应保持 42。

### 三 DEX 分支与异常对照

用 `python scripts/method_fixture.py --dispatch` 生成 `app/src/androidTest/assets/dispatch-probe.apk`。导入后打开 `classes2.dex` 中的 `Calculator.route(I)J`。下面是编辑器的简写语法。完整例子见 [MethodWriteTest](../app/src/androidTest/java/io/github/kniv001/apkworkbench/MethodWriteTest.kt) 的 `routing`。

- `packed-switch p0, 0=:zero, 1=:one` 要求键连续。`sparse-switch p0, -3=:low, 99=:high` 允许间隔。每条最多 32 个严格递增的有符号整数键。未命中则顺序执行下一条。表放在指令末尾，写回器负责四字节对齐。复读独立检查表标记、大小、顺序、对齐和相对于分支指令的偏移。带内嵌表的原方法保持只读。
- `.catch Ljava/lang/ArithmeticException; {:start .. :end} :fail` 覆盖起点至终点前的指令。`.catchall {:start .. :end} :other` 放在该区间末尾。支持常见 Java 异常，详见 [MethodRegions](../app/src/main/java/io/github/kniv001/apkworkbench/core/edit/MethodRegions.kt)。最多 16 个不相交区间，合计 32 条处理规则，每区间最多 8 个带类型的处理器和一个兜底。异常边沿用指令写入前的状态。处理入口可用 `move-exception v2` 接收异常，再用 `throw v2` 重新抛出。普通控制流不能进入处理入口。
- `long` 和 `double` 占连续两格。宽常量按有符号十进制写入原始位模式。支持宽移动、算术、类型转换和比较。调用写出完整寄存器对，例如 `invoke-static {v0, v1}, Ldev/kniv001/workbench/dispatchprobe/Worker;->scale(J)J`。用 `move-result-wide v0` 接收结果。预检拒绝覆盖半对后继续读取，以及长整数与双精度值混用。
- 跨 DEX 解析按完整描述符查找唯一实现。检查根目录连续编号的最多 8 个 DEX，各文件受上述编辑限额约束。按被调用的类名查询其他 DEX，最多查询 64 个不同类名，累计解码最多 16,384 个成员，单次解析的其他 DEX 读取总量不超过 48 MiB。写回时由调用者的引用表记录目标。复读从候选包重建索引，独立解码 [DEX 异常表](https://source.android.com/docs/core/runtime/dex-format#code-item) 和调用者的实际方法引用，再核对提交计划与未改文件摘要。

运行 `MethodWriteTest#editDispatchAndExport` 可复现重复键拒绝、修复草稿、保存、撤销恢复与签名复读。运行对照用同一证书签名的两份样本。原版返回输入值，修改版输入 `0, 1, 2, -3, 99, 9` 依次得到 `-99, 6000000000, 42, 16, 148, -5`。两版 `score()` 均应为 42。静态校验只覆盖支持的指令与[字节码约束](https://source.android.com/docs/core/runtime/constraints)子集。

## SO 只读浏览

- 在项目结构点「原生库」，按相对路径选择不同 ABI 的文件。也可以从文件页打开 `.so`。概览显示 ELF 位数、机器架构、SONAME、依赖和加载段。架构与常见 [Android ABI 目录](https://developer.android.com/ndk/guides/abis)不符时会提示。这里只比较 ELF 机器类型和位数，不能证明能在设备上运行。
- 支持小端 ELF32 和 ELF64 的共享对象（`ET_DYN`）。用 [PT_LOAD](https://gabi.xinuos.com/elf/07-pheader.html) 把[动态表](https://gabi.xinuos.com/elf/08-dynamic.html)中的字符串地址映射到文件范围，按声明顺序展示依赖。点「导出符号」才查询[动态符号表](https://gabi.xinuos.com/elf/05-symtab.html)，支持名称过滤。仅显示已定义且可见的全局和弱符号。缺节表时保留可验证的概览。名称不代表运行时绑定或 JNI 注册关系。
- 不加载或执行原生库。文件不超过 128 MiB，每次解析最多读取 128 个 64 KiB 窗口，解码器最多保留 8 个窗口。最多 256 个程序头、256 个依赖、4,096 个节、65,536 项动态符号，最多显示 4,096 个导出名。单个名称最多 512 字节。压缩条目的尾部查询可能需要解压整个条目。结构无法识别时可手动选择十六进制。
- 在库页面点「引用」后可问「这个 SO 有哪些依赖」或「有哪些导出符号」。在线工具 `inspect_so` 仅在「只读文件」权限和引用范围内有库时提供，参数为 `path`、`section`（`needed` 或 `exports`）、`query` 和 `offset`。每次最多 16 条，用 `next_offset` 续查。
- 用 `-PsoBrowser=false` 可单独关闭 SO 入口和查询工具。测试包内含两份自建 ARM 夹具，可用 `python scripts/elf_fixture.py <NDK目录>` 从 NDK r29 复建。日常构建不需要 NDK。

## JNI 双向定位

1. 同一工程包含 DEX 和 SO 时，进入项目结构的「JNI 关联」，按方法、库、导出名或 ABI 筛选。库和方法分开定位，结果不会合并同名文件或重载。
2. 在 DEX 类中点带 `native` 标记的方法，选「查看 JNI 关联」，点结果的 SO 按钮定位到对应库的精确导出。反向可从 SO 页点「反查 JNI 声明」，也可从单个 `Java_` 函数进入，点 DEX 回到声明详情。
3. 「引用双方」一次加入两个文件引用和定位信息。离线可问「JNI 关联」，点会话中的方法或导出标签回跳。在线工具 `inspect_jni` 仅在「只读文件」权限、可见范围同时有 DEX 和 SO 时开放，可用 `path` 指定起点，`query` 过滤行，按 `next_offset` 续查。每次最多 8 行。授权单位仍是引用范围内的文件。
4. 按 [JNI 命名规则](https://docs.oracle.com/en/java/javase/24/docs/specs/jni/design.html) 区分短名和携带参数描述符的长名，除方法名外保留类、返回类型、静态标志和编号。多个声明命中同名符号时提示歧义。只检查定义在有效节内的可见 ELF 函数，数据符号不能作为候选。名称匹配不能证明库已加载、返回类型一致或运行时调用了该函数。未匹配时仍有[动态注册](https://developer.android.com/ndk/guides/jni-tips)的可能。
5. 按需扫描最多 8 个 DEX、32 个 SO、65,536 个类、2,048 条声明和 4,096 行结果，受各文件解析预算限制。部分失败、超过预算或缺少节表会标注结果不完整。可以直接从特定声明或库缩小范围。不会加载目标库或执行字节码。
6. `-PjniBrowser=false` 单独关闭 JNI。关闭 DEX 或 SO 也会停用此扩展。夹具用 `python scripts/jni_fixture.py <NDK目录>` 复建，要求 JDK 17、Android SDK 36、NDK r29。常规构建直接使用测试资源。

## 资源溯源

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

## 二进制资源编辑与候选复读

- 打开包内 `res/*.xml`，长按支持的 Android 尺寸或颜色属性。保存引用属性会将本处改为字面量，此后该处不再跟随共享值。
- 在资源表中按 ID、名称或路径搜索，选择具体配置。点尺寸或颜色可编辑，长按 drawable、mipmap 的图片配置可改用表内已有的 PNG、JPEG 或 WebP 路径。图片内容不变。不同 ID 即使共享同一文件也可单独改指向。
- 输入如 `28dp`、`27.5sp` 或 `#FF113355`。尺寸须能由 Android 复数格式精确表示。保留原资源 ID 与字符串池，不支持新增条目、改名、任意图片导入、复杂样式、语言变体或清单改写。
- 点保存自动复核原包摘要、父版本、草稿修订和目标。未保存的修改进入「草稿箱与版本」，可从 XML 或资源表右上角菜单进入。版本变化后旧草稿需另存再核对。共享影响统计只计直接引用该 ID 的 XML 属性，不等于所有运行时使用点或特定设备最终命中数。
- 在「草稿箱与版本」点「验证候选 APK」，核对列表后继续。只组装当前版本的已提交资源与 DEX 方法修改，排除普通文本与未提交草稿。候选不保留原签名，不会安装或发布。复读通过后原子替换应用私有缓存中的上次候选，验证失败时旧文件保留。系统可能清理缓存。

写入与验证支持单 APK，输入上限 128 MiB，条目声明的未压缩大小合计上限 256 MiB。预检、编辑检查和候选组装使用临时源副本。请留出原包、候选及上次缓存的空间。影响统计最多扫描 1,024 份 XML 和 16 MiB 内容，显示至多 256 处引用，未完整统计时提示。只读查看沿用上面的读取预算，有已提交资源时还会流式核对来源。

验证器重新打开源包和候选，核对条目集合、未选内容的摘要、选中资源中允许变化的字节位置、解析后的目标值及对齐。设备回归用新工作区再次解析。开发机可用 `aapt2 dump resources`、`aapt2 dump xmltree` 和 `zipalign -c -P 16 4` 交叉核对。实现参照 [Android 资源结构](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/libs/androidfw/include/androidfw/ResourceTypes.h) 和 [资源表打包要求](https://developer.android.com/about/versions/11/behavior-changes-11)。

运行 `python scripts/resource_fixture.py --edit` 可重建无代码的 `edit-probe.apk`。导入后长按 `res/layout/first.xml` 的宽度，或在表中搜索 `notification_action_icon_size`，分别从原版将尺寸改到 28dp。前者只变一处，后者在两份布局中共影响四处。标准回归见 `CompiledEditsTest` 和 `ResourceWriteTest`。

## 签名及独立导出

1. 在已保存修改的资源页打开「⋯ → 草稿箱与版本 → 验证候选 APK」。核对本次组装的修改。复读报告中的摘要对应未签名候选。
2. 在报告选择「签名并导出」，确认包名、工程版本和证书 SHA-256。首次进入时在 [Android Keystore](https://developer.android.com/privacy-and-security/keystore) 创建本机工程密钥，后续使用同一密钥并核对首次保存的证书指纹。密钥独立于工作台的应用签名和导入 APK 的原签名。移除工程、清除数据、卸载工作台会导致无法继续用该密钥签名，密钥不提供备份或导入功能。
3. 用[系统目录选择器](https://developer.android.com/training/data-storage/shared/documents-files)选择可写、可复读的子目录。取消选择不写文件。每次以包名、工程版本和随机后缀新建 APK，不申请长期目录权限。签名后再次检查资源与未选内容，关闭输出流并重新打开导出文件校对长度和 SHA-256。成功报告中的摘要对应已签名文件。失败时尝试删除本次新文件，提供方拒绝删除或进程中断时可能残留不完整文件。
4. 使用 Android apksig 生成并验证 [v2](https://source.android.com/docs/security/features/apksigning/v2) 和 [v3](https://source.android.com/docs/security/features/apksigning/v3) 签名，均须与已确认的工程证书匹配。仅面向 Android 7.0 及以上，导入包自身的系统、ABI 及运行环境要求仍然有效。保留包名和 Android versionCode，文件名中的 vN 仅代表工作台版本。不同签名通常无法覆盖安装，依赖原证书的功能可能受限。导出不会自动安装或启动应用。

### 本地独立运行验收

运行 `python scripts/export_probe.py` 生成无权限、未签名的 `.gradle/export-probe.apk`。样本仅用于本地测试，不进工作台安装包。在专用模拟器导入，搜索资源表的 `dimen/tile_size`，从 32dp 改为 56dp 并保存。导出后从选定目录取回文件，用 SDK Build Tools 的 `apksigner verify --verbose --print-certs` 和 `zipalign -c -P 16 4` 核对证书指纹和对齐，再用 ADB 安装该导出文件。关闭工作台，启动 `dev.kniv001.workbench.exportprobe/.Main`，检查控件实际宽高和点按计数。冷启动工作台，改为 88dp，再次导出，确认两次的证书相同、文件摘要不同，第一份文件仍可读。在同一测试设备用 `adb install -r` 更新刚才的样本并核对尺寸。

## 文本编辑与恢复

打开内置示例的 `config/palette.json`，或打开已授权目录、单个 APK 中的小型文本。轻触正文即可编辑。只查看不会创建草稿。

- **保存**会复读原条目，核对来源摘要、版本和草稿修订，成功后立即更新当前工程副本。右下角菜单可先对比改动。预检只验证编辑条件和文本编码，不检查 JSON 等格式的语义。
- **未保存**的输入会在停顿约 350 毫秒后暂存，离开或切换文件时也会请求暂存。重开文件显示已保存版本。通过右下角菜单的「草稿箱与版本」或长按文件的「草稿箱」继续编辑。进程在落盘前被终止，最后一段输入可能丢失。
- **版本记录**按整个工程撤销和恢复，每次显示受影响的路径和内容。版本前移或回退后，其他草稿仍可查看和比较。将旧草稿另存到当前版本时复制全文，保存前检查变化。撤销后再保存会建立新分支，旧记录仍可查阅。
- **范围**为单个不超过 16 KiB 的 UTF-8 文本文件，例如 TXT、Markdown、JSON、CSV。每个快照最多 32 份草稿、128 次提交，历史累计最多 256 项改动。APK 内的 `res/`、`META-INF/` 和二进制格式不走通用文本编辑器。原目录和 APK 不变，Hex、索引、引用与模型工具继续读原件。
- **隔离**按工程、来源和快照划分，SQLite 事务一起更新版本指针、变更内容与请求记录。校验失败停止写入。移除工程时一并清除本地版本和草稿。

设备回归见 `InlineEditTest` 和 `EditStorageTest`。额外的进程中断验证可在独立的 Debug 测试环境运行 `EditStorageTest#interruptedTransaction`，向 AndroidJUnitRunner 传入 `-e editProbe pause`。在 `AW.EditProbe` 出现写入标记后停止本应用的 Debug 进程，再向同一用例传入 `-e editProbe verify`。测试仅操作专用的 `edit-crash-probe.db`，应恢复原版本、保留草稿并允许重试。

## 检查与复现

```sh
./gradlew check :app:lintPlan assembleDebug assembleDebugAndroidTest assemblePlan
```

- 若缺少 SDK 组件，安装 Android 命令行工具并将 `sdkmanager` 加入 PATH。使用 Python 3.11 或更高版本运行 `python scripts/toolchain.py --install-sdk`，按需接受 SDK 许可。
- [Android CI](../.github/workflows/android.yml) 按提交中的版本声明准备构建环境，并检查[工具链下限](../gradle/toolchain-policy.toml)。升级 Gradle 时同步更新 [Wrapper](../gradle/wrapper/gradle-wrapper.properties) 和发行包校验值。
- Windows 上可运行 `.\scripts\verify-mumu.ps1 -Serial 127.0.0.1:7555` 安装调试包与设备测试包，执行交互测试并检查冷启动。序列号按实际设备调整。
