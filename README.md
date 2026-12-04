# HamburgerTerminal — 汉堡管理器

[![version](https://img.shields.io/badge/version-4.0.6-blue.svg)](https://github.com/wn1209506632/HamburgerTerminal/releases)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20%C2%B7%20arm64--v8a-3ddc84.svg)](#系统要求)
[![License](https://img.shields.io/badge/license-GPL--3.0-orange.svg)](LICENSE)

一款面向高级用户的 Android 双栏文件管理器，内置真 PTY 终端与 Root 权限深度集成，采用 C++ 原生扫描引擎，支持 SELinux 受限目录操作与多层归档解压。交互按 MT 管理器的手册规格对齐。

## 功能

### 文件管理

- **双栏布局**：左右两栏各自独立导航，可切换单栏；后退 / 前进与「返回上级」是三个独立动作，互不串味。
- **滑选多选**：在文件行上左右滑动都能起选，上下滑连续选中，纵向滚动不误触；区间按真实行索引计算，长文件名不会选错行。
- **五键工具条**：多选态底栏为「全选 / 反选 / 取消 / 类选 / 连选」。类选按第一个选中项的后缀整类选中；连选先定起点再定终点，闭区间整段选中。
- **过滤条**：顶部内联输入，边输边筛当前目录，不走对话框。
- **搜索对话框**：文件名表达式（MT 通配符：`*` 任意长度、`?` 单字符、首尾自动补 `*`、`.后缀` 特例、`!` 否定）、可勾选搜索子目录、按文件大小范围过滤、按文件内容包含（可选区分大小写）；结果页显示进度，可随时取消，点条目直接跳到所在目录。
- **路径跳转**：长按「返回上级」弹出路径输入框直达目标目录，带最近 10 条历史记录；顶栏、文件属性、错误条上的路径均可长按复制。
- **书签**：拖动排序、右滑删除，拖到列表边缘自动滚屏，重启后保留。
- **归档**：ZIP / RAR / 7Z / TAR 系列解压；压缩支持 7 档级别（最好 / 更好 / 好 / 标准 / 快 / 最快 / 存储）外加 APK 模式（已压缩后缀按 STORED 写入、其余按 deflate 6）；更新方式 3 种；ZIP 内重命名按完整路径处理，根目录条目不会写出 `"/"` 垃圾项。
- **受限目录归档**：`/data/adb` 这类 SELinux 受限目录里的压缩包，打开时自动经 `su` 拷一份只读副本到应用私有缓存再解析（按路径 + mtime + size 复用，超 50MB 淘汰）；删除 / 重命名 / 文本回写仍作用于原路径。压缩到这类目录时先在缓存里打好包，再由 `su` 搬运并 `restorecon`，不依赖目录权限。
- **ZIP 内文本直编**：直接打开归档内的文本文件编辑，保存时选择写回包，只替换该条目，其余条目按原字节搬运。
- **APK 安装**：优先 Root 静默安装（`pm install`），失败回退系统安装器；SD 卡 / OTG 上的 APK 也能装。
- **安装包提取**：默认列出用户 app，可切换系统应用，按安装时间 / 包名排序并支持升降序，选择结果持久化；导出为独立 `.apk`。
- **其他**：DFM 下发工具、最近访问目录、FileObserver 实时刷新与后台切回自动刷新、Android 11+ 受限目录（`Android/data`、`Android/obb`）访问。

### 终端

- **真 PTY**：接入 Termux `terminal-emulator` / `terminal-view`，走 `libtermux.so` 的 `forkpty`（fork + `/dev/ptmx` + setsid + dup2），不是逐行执行的伪终端；`htop`、`vi` 等全屏 TUI 可正常跑。
- **MT 风格两行快捷键栏**：`Esc Tab PgUp Home ▲ End ⋮` / `Ctrl Alt PgDn ◀ ▼ ▶ ⤢`。方向键与翻页键直接往 PTY 写控制序列；`Ctrl` / `Alt` 为粘滞修饰键；`⤢` 全屏。
- **启动候选链 8 级**：每一级都覆盖「带 `-i` / 不带 `-i`」两种形态 —— 自定义 su、`/system/bin/su`、`/system/xbin/su`，最后两级是无条件兜底的 `/system/bin/sh -i` 与裸 `/system/bin/sh`。某些 ROM 的 sh 拿不到控制终端或不认 `-i` 时会立即退出，最后一及不依赖任何参数约定。逐级失败原因会打到终端和日志里。
- **内置 shell 自带解压与自救**：APK 内打包 bash + busybox（arm64-v8a），首次进终端自动解压到应用私有目录；缺失时自动重试一次并给中文提示，设置页提供「重新解压内置 shell」入口。`pm clear` 或重装后不用重装 APK 也能恢复。
- **脚本执行**：自动识别三种真身 —— ELF 二进制改名、无 shebang 纯脚本、shebang 指向不存在解释器（如未安装的 Termux bash）；按「ELF 魔数 → shebang 方言 → 扩展名」判定后选执行方式。脚本在子 shell 中隔离运行，脚本里的 `exit` 不会带走交互 shell；结束回显 `[脚本退出码=N 耗时=Ms]`。

### ROOT

- **三候选探测**：KernelSU（`/data/adb/ksu/bin/su`）、Magisk（`/data/adb/magisk/su`、`/data/adb/magisk/magisk`）、APatch（`/data/adb/ap/bin/su`），外加 `/sbin/su`、`/system/bin/su` 等常规路径；区分「展示路径」与「实际执行命令」，KernelSU 这类不能直接 exec 的方案走 PATH 上的 `su`。首次授权给 8 秒窗口，没点授权不会被当成永久无 root。
- **只读分区 SELinux 降级链**：写 `/system`、`/vendor` 等只读分区时按「直接写 → chmod 后 Java 写 → cache + su cp → 临时 SELinux 宽容窗口」逐层降级，失败会明确报错而不是静默吞掉；su 优先带 `-mm` / `--mount-master` 进全局 mount namespace，避免只改到应用私有挂载。
- **`/data/adb` 强制 root**：目标在 `/data/adb` 等 SELinux 高度受限目录时跳过普通写入，直接走专用四层链路（含 su 侧解压），不依赖 app 进程自身权限。

### 诊断日志

- 顶栏 `⋮` → **日志**：倒序等宽显示，顶部显示文件路径、行数、大小，支持复制全部 / 清空 / 分享。
- 落在应用私有目录 `files/logs/`，按天分文件，单文件 2 MB 滚动，保留 7 天；异步写入，不阻塞界面。**Release 版本同样记录**。
- 关键路径都有埋点：脚本执行（判定类型 / 解释器 / 完整命令 / 退出码 / 耗时）、终端启动候选链逐级结果（含退出前收到的原始输出前 512 字节）、root 探测（命中路径 / 耗时 / 是否走缓存）、压缩解压、权限失败（只读分区 / 拒绝访问 / SELinux）。
- 遇到问题时长按复制整段日志即可定位。

### 交互与反馈

- **统一反馈层**：操作结果与错误统一走 Snackbar，不再用一闪而过的 Toast；错误条目停留 6 秒、带「复制」按钮，**长按整条可复制全文**（路径 / 权限 / 失败原因都能完整带走）。
- **平板 / 大屏**：声明 `resizeableActivity` 与 `supports-screens`，避免部分厂商平板把应用信箱化（居中一块、两侧留白）；横屏铺满整个屏幕，双栏各占一半。
- **深浅主题**：跟随系统深浅色，语义色令牌统一管理；动态取色关闭，保证目录蓝与文件类型色不被系统主题打乱。
- **状态栏自适应**：显式 `SystemBarStyle.auto`，深色主题下状态栏图标转浅色、浅色主题下转深色，ColorOS 等定制系统上图标不会和背景糊在一起。

## 下载

最新版本 **4.0.6**：[GitHub Releases](https://github.com/wn1209506632/HamburgerTerminal/releases)

逐版本改动见 [CHANGELOG.md](CHANGELOG.md)。

QQ 交流群：[1072179103](https://qun.qq.com/universal-share/share?ac=1&authKey=T9UJtDnspq6p44MX1MlmwU0qpUD4bU3RKHCiJkTnbGhDX0KtMvU57uz3Rp41yExy&busi_data=eyJncm91cENvZGUiOiIxMDcyMTc5MTAzIiwidG9rZW4iOiJmb2QwSEwwbHBEaitVa3BTM2RqbTRneVoxeUMxSzJRd0M2VkREcElWMUJ3MWIxUHFPaHBlYW01ejV6anRaMlNOIiwidWluIjoiMTIwOTUwNjYzMiJ9&data=4jpd0xV_AcBstVSA-GHhFSnjjFL1HqC9-oE1RaBPfLbikEvNBWFdIEO580jxemIihn3XFuG_gnGzSms-8KqdtQ&svctype=4&tempid=h5_group_info)

## 系统要求

- Android 8.0+（API 26）
- arm64-v8a 架构
- Root 功能需要已授权的 Root 环境（可选）

## 构建

环境：JDK 17 + Android SDK（platform 36 / build-tools 36 / CMake 3.22.1 / **NDK 29.0.14206865**，用 SDK Manager 装即可，工程内不再写死 NDK 路径）。

```bash
# 克隆仓库
git clone https://github.com/wn1209506632/HamburgerTerminal.git
cd HamburgerTerminal

# 配置 SDK：二选一
#   1) 复制 local.properties.example 为 local.properties，改 sdk.dir
#   2) 或设置环境变量 ANDROID_HOME
cp local.properties.example local.properties

# 构建 Debug（无需任何密钥）
./gradlew assembleDebug

# 构建 Release（需要签名，见下）
./gradlew assembleRelease

# 产物位置
# app/build/outputs/apk/debug/app-debug.apk
# app/build/outputs/apk/release/app-release.apk
```

**Release 签名**：口令不写在 `build.gradle` 里。在 `local.properties`（已 gitignore，绝不入库）填写：

```properties
release.storeFile=release.keystore
release.storePassword=你的store口令
release.keyAlias=你的key别名
release.keyPassword=你的key口令
```

四项缺失时构建不会失败，只会打一条 `[signing]` warning 并产出**未签名** APK；`assembleDebug` 完全不受影响。

**内置 bash / busybox**：`app/src/main/assets/embedded_termux/arm64-v8a/usr/bin/` 下的 bash 与 busybox 已随仓库入库（约 4 MB），构建**不需要联网**。`preBuild` 会自动跑 `verifyEmbeddedAssets` 校验这两个文件存在且大于 4096 字节，缺了直接构建失败，避免打出没有 shell 的 APK。需要重新拉取时：

```bash
./gradlew downloadEmbeddedTermuxAssets -PdownloadEmbeddedTermux
```

（仅 arm64-v8a 入库；其他 ABI 需再加 `-PallEmbeddedAbis`，且不会被 git 跟踪。）

## 技术栈

- Kotlin + Jetpack Compose
- C++ NDK（目录扫描核心）
- Compose LazyColumn + DiffUtil 式局部刷新
- Kotlin Coroutines + Flow（异步加载 + 数据流）
- FileObserver + 轮询双模式文件监听

## License

Copyright (C) 2026 wn1209506632

本项目以 **GNU General Public License v3.0** 发布，全文见 [LICENSE](LICENSE)。

### 第三方组件

- **Termux `terminal-emulator` / `terminal-view`**（`com.termux.termux-app`）——GPL-3.0，
  用于终端 PTY（`libtermux.so` 的 forkpty）与 VT 仿真渲染。上游：https://github.com/termux/termux-app
- 其余依赖见 `gradle/libs.versions.toml`。
