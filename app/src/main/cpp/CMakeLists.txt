cmake_minimum_required(VERSION 3.22.1)

project("hamburger_native")

# ---------------------------------------------------------------------------
# 16KB 页对齐（Android 15+ / targetSdk 36 硬要求）
#
# 4KB 页设备上 4KB 对齐的 .so 照常能加载，但 16KB 页设备会直接拒绝加载：
# Android 15+ 上 targetSdk >= 35 的应用默认不开 16KB backcompat，
# 结果就是每次冷启都弹「Android 应用兼容性 · 16 KB 对齐」系统弹窗。
#
# NDK r28+ 默认已按 16KB 链接（本仓库 NDK 29.0.14206865），这里仍显式写死，
# 避免哪天换回旧 NDK 或有人改 cppFlags 时静默退回 4KB。
# ---------------------------------------------------------------------------
set(HAMBURGER_16KB_LINK_OPTIONS
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384")

# 添加 C++ 源文件
add_library(
        hamburger_native
        SHARED
        native_file_scanner.cpp
)

target_link_options(hamburger_native PRIVATE ${HAMBURGER_16KB_LINK_OPTIONS})

# 查找并链接 Android 日志库
find_library(
        log-lib
        log
)

# 链接库
target_link_libraries(
        hamburger_native
        ${log-lib}
)

# ---------------------------------------------------------------------------
# libtermux.so —— termux terminal-emulator 的 JNI PTY 层
#
# 依赖 com.termux.termux-app:terminal-emulator:0.118.0 的 AAR 自带一份
# lib/arm64-v8a/libtermux.so，但那份是 4KB 页对齐（LOAD Align = 0x1000），
# 16KB 页设备加载失败。上游没有可直接替换的 16KB 版本（0.118.1 / 0.118.3 /
# 0.119.0-beta.* 在 JitPack 上都取不到可下载的 AAR），所以这里用**同一份上游源码**
# （thirdparty/termux/termux.c，v0.118.0，GPLv3，逻辑未改）本地重编一份同名库，
# 由 APK 的 jniLibs 合并按 pickFirst 覆盖 AAR 里的旧文件（见 app/build.gradle）。
#
# 导出符号必须与 com.termux.terminal.JNI 的 native 方法一一对应：
#   Java_com_termux_terminal_JNI_createSubprocess / setPtyWindowSize /
#   setPtyUTF8Mode / waitFor / close
# ---------------------------------------------------------------------------
add_library(
        termux
        SHARED
        thirdparty/termux/termux.c
)

target_link_options(termux PRIVATE ${HAMBURGER_16KB_LINK_OPTIONS})
# 与上游 Android.mk 等价：-fPIC + 常规优化，不额外引 STL
target_compile_options(termux PRIVATE -fPIC -O2)
