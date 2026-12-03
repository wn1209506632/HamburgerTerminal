# HamburgerTerminal — 汉堡管理器

一款面向高级用户的 Android 双栏文件管理器，内置终端模拟器与 Root 权限深度集成，采用 C++ 原生扫描引擎，支持 SELinux 受限目录操作与多层归档解压。

## 功能特性

**文件管理**
- 双栏 / 单栏布局自由切换，Material Design 3 风格
- C++ 原生高速目录扫描引擎，万级文件秒开
- 左滑多选：滑动手势选中条目，上下滑动连续批量选择
- 智能缓存 + 增量变更检测，大目录极速刷新
- FileObserver 实时监听文件变更，自动刷新列表
- 后台切回自动刷新，无需手动返回上级目录
- Android 11+ 受限目录（`Android/data`、`Android/obb`）完整访问支持

**归档解压**
- 支持 ZIP / RAR / 7Z / TAR 系列等主流归档格式
- APK 文件自动识别，无需手动配置
- 四层 SELinux 降级解压链路，`/data/adb/` 等受限目录亦可正常解压
- Root 环境下通过 su 进程直接写入，绕过应用沙箱限制

**终端模拟器**
- 内嵌类 Termux 运行时（bash + busybox）
- 支持 Root shell（KernelSU / Magisk / APatch 自动探测）
- 点击空白区域即可唤起键盘输入，交互更自然
- 终端命令执行后自动通知文件列表刷新

**APK 安装**
- Root 静默安装（pm install）
- 非 Root 回退：SD 卡 / OTG 等外部存储上的 APK 也能正常安装
- 安装结果实时反馈与错误提示

**其他**
- APK 提取（已安装应用导出为 .apk）
- DFM 下发工具
- 书签 / 最近访问目录

## 下载

最新版本：[GitHub Releases](https://github.com/wn1209506632/HamburgerTerminal/releases)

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
