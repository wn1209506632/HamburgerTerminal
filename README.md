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

```bash
# 克隆仓库
git clone https://github.com/wn1209506632/HamburgerTerminal.git

# 构建 Release
./gradlew assembleRelease

# 产物位置
# app/build/outputs/apk/release/app-release.apk
```

## 技术栈

- Kotlin + Jetpack Compose
- C++ NDK（目录扫描核心）
- Compose LazyColumn + DiffUtil 式局部刷新
- Kotlin Coroutines + Flow（异步加载 + 数据流）
- FileObserver + 轮询双模式文件监听

## License

本项目仅供学习交流使用。
