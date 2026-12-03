#include <jni.h>
#include <string>
#include <vector>
#include <algorithm>
#include <dirent.h>
#include <sys/stat.h>
#include <cstring>
#include <cstdio>
#include <ctime>
#include <cerrno>
#include <unistd.h>
#include <cstdlib>
#include <cctype>
#include <android/log.h>

#define LOG_TAG "NativeFileScanner"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

/** native popen 默认 PATH 不含 KSU 注入，必须显式带上 */
static const char* kSuPathExport =
    "PATH=/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:"
    "/sbin:/su/bin:/system/bin:/system/xbin:/vendor/bin ";

static std::string wrapSuShell(const std::string& body) {
    return std::string(kSuPathExport) + body;
}

namespace {

/**
 * POSIX sh 单引号转义：把任意字符串变成**一个** shell 单词。
 *
 * 单引号内部不允许出现单引号，所以把 ' 写成 '\''（关引号 + 转义的单引号 + 重新开引号）。
 * 这样路径里的空格、双引号、$、反引号、换行、单引号都只会是普通字符，
 * 不会被任何一层 shell 当成命令分隔符。
 *
 * 用法约定（重要，分两层）：
 *   1) 完整脚本 script 用 shellQuote(script) 包成一个参数交给 `su -c`；
 *   2) 脚本内部的路径再用 shellQuote(path) 各自包成独立单词。
 * 外层 popen 的 sh 只剥掉第 1 层的引号，把脚本原样交给 su；
 * su 启动的 sh 再按第 2 层的引号解析。两层各自成立，互不干扰。
 *
 * 修复的漏洞（P0）：原先写成 `su -c 'cd "<path>" ...'`，路径里只要有一个
 * 单引号就能提前结束外层单引号，其后的内容被当成 root 命令执行。
 */
std::string shellQuote(const std::string& value) {
    std::string out;
    out.reserve(value.size() + 8);
    out += '\'';
    for (size_t i = 0; i < value.size(); i++) {
        const char c = value[i];
        if (c == '\'') {
            out += "'\\''";
        } else {
            out += c;
        }
    }
    out += '\'';
    return out;
}

} // namespace

// 全局 su 路径缓存
static std::string g_su_path;
static bool g_su_path_resolved = false;

// 是否使用 -mm（mount-master）标志 —— 由 Kotlin 侧同步
static bool g_use_mount_master = false;

// 文件信息结构体
struct FileEntry {
    std::string name;
    long long size;
    int mode;
    bool is_dir;
    long long modified;
};

/**
 * 探测并缓存 su 可执行文件路径
 * 支持多种 ROOT 管理器：KernelSU, Magisk, APatch 等
 */
static std::string resolveSuPath() {
    if (g_su_path_resolved) {
        return g_su_path;
    }
    
    // 按优先级尝试各种 su 路径
    const char* candidates[] = {
        "/sbin/su",
        "/data/adb/ksu/bin/su",           // KernelSU
        "/data/adb/ap/bin/su",            // APatch
        "/data/adb/magisk/su",            // Magisk
        "/data/adb/magisk/magisk",
        "/debug_ramdisk/su",
        "/system/bin/su",
        "/system/xbin/su",
        "/system/sbin/su",
        "/su/bin/su",
        "/magisk/.core/bin/su",
        nullptr
    };
    
    for (int i = 0; candidates[i] != nullptr; i++) {
        // 检查文件是否存在且可执行
        if (access(candidates[i], X_OK) == 0) {
            g_su_path = candidates[i];
            g_su_path_resolved = true;
            LOGI("Found su at: %s", candidates[i]);
            return g_su_path;
        }
    }
    
    // 如果都找不到，尝试使用 PATH 中的 su
    g_su_path = "su";
    g_su_path_resolved = true;
    LOGE("No su found in known locations, falling back to PATH");
    return g_su_path;
}

/**
 * 测试 su 是否可用（带参数）
 * 返回最佳的 su 调用方式
 */
static std::string testSuCommand(const std::string& su_path) {
    // 测试顺序：
    // 1. su -mm -c (Magisk mount master)
    // 2. su --mount-master -c (Magisk 完整参数)
    // 3. su -c (标准方式)
    
    const char* test_variants[] = {
        " -mm -c 'echo test'",
        " --mount-master -c 'echo test'",
        " -c 'echo test'",
        nullptr
    };
    
    for (int i = 0; test_variants[i] != nullptr; i++) {
        std::string cmd = wrapSuShell(su_path + test_variants[i]);
        FILE* pipe = popen(cmd.c_str(), "r");
        if (pipe) {
            char buffer[128];
            std::string result;
            while (fgets(buffer, sizeof(buffer), pipe)) {
                result += buffer;
            }
            int status = pclose(pipe);
            
            if (status == 0 && result.find("test") != std::string::npos) {
                // 提取参数部分
                std::string params = test_variants[i];
                size_t pos = params.find(" -c");
                if (pos != std::string::npos) {
                    params = params.substr(0, pos);
                    LOGI("Best su command: %s%s -c", su_path.c_str(), params.c_str());
                    return su_path + params + " -c";
                }
            }
        }
    }
    
    LOGE("No working su variant for: %s", su_path.c_str());
    return "";
}

/**
 * 获取最佳的 su 命令前缀（包含参数）
 */
static std::string g_su_command;
static bool g_su_command_resolved = false;

static void resetSuCommandCache() {
    g_su_command_resolved = false;
    g_su_command.clear();
}

static std::string getSuCommand() {
    if (g_su_command_resolved) {
        return g_su_command;
    }

    // Kotlin 侧已探测并同步了 su 路径 → 直接复用，不做任何 popen 子进程探测
    if (g_su_path_resolved && !g_su_path.empty()) {
        const std::string& su = g_su_path;
        if (g_use_mount_master) {
            g_su_command = su + " -mm -c";
        } else if (su == "su") {
            g_su_command = "su -c";
        } else {
            g_su_command = su + " -c";
        }
        g_su_command_resolved = true;
        LOGI("Using Kotlin-provided su command: %s", g_su_command.c_str());
        return g_su_command;
    }

    // 兜底：Kotlin 尚未同步路径时，做轻量 access() 探测（不 popen）
    const char* candidates[] = {
        "/sbin/su", "/data/adb/ksu/bin/su", "/data/adb/ap/bin/su",
        "/data/adb/magisk/su", "/data/adb/magisk/magisk",
        "/debug_ramdisk/su", "/system/bin/su", "/system/xbin/su",
        nullptr
    };
    for (int i = 0; candidates[i] != nullptr; i++) {
        if (access(candidates[i], X_OK) == 0) {
            std::string su = candidates[i];
            if (g_use_mount_master) {
                g_su_command = su + " -mm -c";
            } else {
                g_su_command = su + " -c";
            }
            g_su_command_resolved = true;
            g_su_path = candidates[i];
            g_su_path_resolved = true;
            LOGI("Fallback su command (access check): %s", g_su_command.c_str());
            return g_su_command;
        }
    }

    if (g_use_mount_master) {
        g_su_command = "su -mm -c";
    } else {
        g_su_command = "su -c";
    }
    g_su_command_resolved = true;
    LOGE("Falling back to su -c (no Kotlin path, no access match)");
    return g_su_command;
}

/**
 * 解析 ls -la 权限字符串转八进制
 * 例如：drwxr-xr-x -> 0755
 */
static int parsePermissions(const char* perm) {
    if (strlen(perm) < 10) return 0644;
    
    int mode = 0;
    // 用户权限
    if (perm[1] == 'r') mode += 0400;
    if (perm[2] == 'w') mode += 0200;
    if (perm[3] == 'x') mode += 0100;
    // 组权限
    if (perm[4] == 'r') mode += 0040;
    if (perm[5] == 'w') mode += 0020;
    if (perm[6] == 'x') mode += 0010;
    // 其他权限
    if (perm[7] == 'r') mode += 0004;
    if (perm[8] == 'w') mode += 0002;
    if (perm[9] == 'x') mode += 0001;
    
    return mode;
}

/**
 * C++ 原生目录扫描（最快）
 * 不判断权限，直接尝试
 */
static bool scanNative(const std::string& path, std::vector<FileEntry>& entries) {
    DIR* dir = opendir(path.c_str());
    if (!dir) {
        LOGD("Native opendir failed (errno=%d): %s", errno, path.c_str());
        return false;
    }

    struct dirent* entry;
    struct stat st{};
    int count = 0;
    int statFailures = 0;

    while ((entry = readdir(dir)) != nullptr) {
        if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0) {
            continue;
        }

        std::string fullPath = path + "/" + entry->d_name;
        
        FileEntry fe{};
        fe.name = entry->d_name;
        
        if (stat(fullPath.c_str(), &st) == 0) {
            fe.size = st.st_size;
            fe.mode = st.st_mode & 0777;
            fe.is_dir = S_ISDIR(st.st_mode);
            fe.modified = st.st_mtime * 1000LL;
        } else if (lstat(fullPath.c_str(), &st) == 0) {
            // stat 失败（可能是断开的符号链接），用 lstat 兜底
            fe.size = st.st_size;
            fe.mode = st.st_mode & 0777;
            fe.is_dir = S_ISDIR(st.st_mode);
            if (S_ISLNK(st.st_mode)) fe.is_dir = false;  // 符号链接不当目录
            fe.modified = st.st_mtime * 1000LL;
            statFailures++;  // 仍计入失败，但至少有基本信息
        } else {
            // stat 失败，使用 dirent 的类型信息
            statFailures++;
            fe.size = 0;
            fe.mode = 0;
            fe.is_dir = (entry->d_type == DT_DIR);
            fe.modified = 0;
        }
        
        entries.push_back(fe);
        count++;
    }

    closedir(dir);
    
    if (statFailures > 0) {
        LOGD("Native scan: %s (%d entries, %d stat failures)", path.c_str(), count, statFailures);
    } else {
        LOGD("Native scan SUCCESS: %s (%d entries)", path.c_str(), count);
    }
    
    return count > 0;
}

/** 单次 su 批量 stat，补全 ls -1Ap 缺少的时间/权限（条目少，对速度影响极小） */
static void enrichEntriesStatRoot(const std::string& dir, std::vector<FileEntry>& entries) {
    if (entries.empty()) return;

    std::string su_cmd = getSuCommand();
    std::string names;
    for (size_t i = 0; i < entries.size(); i++) {
        if (i > 0) names += ' ';
        names += "'";
        for (char c : entries[i].name) {
            if (c == '\'') names += "'\\''";
            else names += c;
        }
        names += "'";
    }

    // 使用 std::string 动态拼接，避免固定缓冲区截断（/data/data 可达 200+ 条目）
    // P0 注入修复：不再手工套单引号。脚本整体经 shellQuote 交给 su -c，
    // 目录路径单独 shellQuote 成内层一个单词（原先 cd "<dir>" 的形式，路径里
    // 一个 ' 就会提前结束外层单引号，把后面当成 root 命令执行）。
    std::string script;
    script.reserve(su_cmd.size() + dir.size() + names.size() + 64);
    script += "cd ";
    script += shellQuote(dir);
    script += " 2>/dev/null && stat -c '%n|%s|%Y|%F|%a' ";
    script += names;
    script += " 2>/dev/null";
    std::string cmd = wrapSuShell(su_cmd + " " + shellQuote(script));

    FILE* pipe = popen(cmd.c_str(), "r");
    if (!pipe) return;

    char line[4096];
    while (fgets(line, sizeof(line), pipe)) {
        size_t len = strlen(line);
        while (len > 0 && (line[len - 1] == '\n' || line[len - 1] == '\r')) {
            line[--len] = '\0';
        }
        char* p = strchr(line, '|');
        if (!p) continue;
        *p = '\0';
        const char* name = line;
        long long size = 0;
        long long sec = 0;
        char type[64] = {0};
        int mode = 0;
        if (sscanf(p + 1, "%lld|%lld|%63[^|]|%o", &size, &sec, type, &mode) < 2) continue;

        for (auto& fe : entries) {
            if (fe.name == name) {
                bool isDir = (strstr(type, "directory") != nullptr) ||
                             (strstr(type, "dir") != nullptr);
                fe.is_dir = fe.is_dir || isDir;
                if (!fe.is_dir) fe.size = size;
                if (sec > 0) fe.modified = sec * 1000LL;
                if (mode > 0) fe.mode = mode & 0777;
                break;
            }
        }
    }
    pclose(pipe);

    // ── fallback：检查是否有条目仍为默认值（stat 整体失败时全部为默认值） ──
    bool needFallback = false;
    for (const auto& fe : entries) {
        if (!fe.is_dir && fe.size == 0 && fe.modified == 0) {
            needFallback = true;
            break;
        }
        if (fe.modified == 0 && fe.mode == 0644 && !fe.is_dir) {
            needFallback = true;
            break;
        }
    }
    if (!needFallback) return;

    LOGD("Stat fallback: using ls -la for %s (%zu entries)", dir.c_str(), entries.size());

    std::string ls_script;
    ls_script += "ls -la ";
    ls_script += shellQuote(dir);
    ls_script += " 2>/dev/null";
    std::string ls_cmd = wrapSuShell(su_cmd + " " + shellQuote(ls_script));

    FILE* ls_pipe = popen(ls_cmd.c_str(), "r");
    if (!ls_pipe) return;

    char ls_line[4096];
    while (fgets(ls_line, sizeof(ls_line), ls_pipe)) {
        size_t len = strlen(ls_line);
        while (len > 0 && (ls_line[len-1] == '\n' || ls_line[len-1] == '\r'))
            ls_line[--len] = '\0';
        if (len == 0 || ls_line[0] == 't') continue; // skip "total NNN"

        char perm[12] = {0};
        long long fsize = 0;
        char month[8] = {0}, day_str[8] = {0}, time_or_year[16] = {0};
        int name_off = 0;

        if (sscanf(ls_line, "%11s %*d %*s %*s %lld %7s %7s %15s %n",
                   perm, &fsize, month, day_str, time_or_year, &name_off) < 5)
            continue;
        if (name_off <= 0 || name_off >= (int)len) continue;

        const char* fname = ls_line + name_off;
        // 跳过 . 和 ..
        if (fname[0] == '.' && (fname[1] == '\0' ||
            (fname[1] == '.' && fname[2] == '\0'))) continue;
        // ls -la 列目录时条目不带 / 后缀，但以防万一
        std::string name_str(fname);
        if (!name_str.empty() && name_str.back() == '/') name_str.pop_back();
        if (name_str.empty()) continue;

        for (auto& fe : entries) {
            if (fe.name != name_str) continue;

            // 权限字符串 → octal mode
            int m = 0;
            if (perm[1] == 'r') m += 0400;
            if (perm[2] == 'w') m += 0200;
            if (perm[3] == 'x' || perm[3] == 's') m += 0100;
            if (perm[4] == 'r') m += 0040;
            if (perm[5] == 'w' || perm[5] == 's') m += 0020;
            if (perm[6] == 'x' || perm[6] == 't') m += 0010;
            if (perm[7] == 'r') m += 0004;
            if (perm[8] == 'w') m += 0002;
            if (perm[9] == 'x' || perm[9] == 't') m += 0001;
            if (m > 0) fe.mode = m;

            if (!fe.is_dir) fe.size = fsize;

            // 解析时间：ls 输出 "Jan  1 12:34"（今年内）或 "Jan  1  2024"（更早）
            static const char* months[] = {
                "Jan","Feb","Mar","Apr","May","Jun",
                "Jul","Aug","Sep","Oct","Nov","Dec"
            };
            int mon = 0;
            for (int i = 0; i < 12; i++) {
                if (strcmp(month, months[i]) == 0) { mon = i; break; }
            }
            int day = (int)strtol(day_str, nullptr, 10);

            struct tm tm_val;
            memset(&tm_val, 0, sizeof(tm_val));
            tm_val.tm_mon = mon;
            tm_val.tm_mday = day;

            bool has_time = (strchr(time_or_year, ':') != nullptr);
            if (has_time) {
                int h = 0, mi = 0;
                sscanf(time_or_year, "%d:%d", &h, &mi);
                time_t now = time(nullptr);
                struct tm now_tm;
                localtime_r(&now, &now_tm);
                tm_val.tm_year = now_tm.tm_year;
                tm_val.tm_hour = h;
                tm_val.tm_min = mi;
            } else {
                int yr = (int)strtol(time_or_year, nullptr, 10);
                tm_val.tm_year = yr - 1900;
            }
            time_t ts = mktime(&tm_val);
            if (ts > 0) fe.modified = (long long)ts * 1000LL;

            break;
        }
    }
    pclose(ls_pipe);
}

/**
 * ROOT 扫描：ls -1Ap + 批量 stat
 */
static bool scanRoot(const std::string& path, std::vector<FileEntry>& entries) {
    LOGD("Attempting ROOT scan: %s", path.c_str());

    std::string su_cmd = getSuCommand();
    // 用 std::string 动态拼接，避免固定 char[] 截断长路径（P0 注入修复：
    // 路径改由 shellQuote 转义成内层一个单词，脚本整体再交给 su -c）。
    std::string script;
    script.reserve(su_cmd.size() + path.size() + 64);
    script += "ls -1Ap ";
    script += shellQuote(path);
    script += " 2>/dev/null";
    std::string cmd = wrapSuShell(su_cmd + " " + shellQuote(script));

    LOGD("Executing ROOT command: %s", cmd.c_str());

    FILE* pipe = popen(cmd.c_str(), "r");
    if (!pipe) {
        LOGE("ROOT popen failed (errno=%d): %s", errno, path.c_str());
        return false;
    }

    char line[4096];
    int count = 0;
    while (fgets(line, sizeof(line), pipe)) {
        size_t len = strlen(line);
        while (len > 0 && (line[len - 1] == '\n' || line[len - 1] == '\r')) {
            line[--len] = '\0';
        }
        if (len == 0) continue;

        bool is_dir = false;
        if (len > 0 && line[len - 1] == '/') {
            is_dir = true;
            line[len - 1] = '\0';
            len--;
        }
        if (len == 0) continue;
        if (strcmp(line, ".") == 0 || strcmp(line, "..") == 0) continue;

        FileEntry fe{};
        fe.name = line;
        fe.is_dir = is_dir;
        fe.size = 0;
        fe.mode = is_dir ? 0755 : 0644;
        fe.modified = 0;
        entries.push_back(fe);
        count++;
    }

    int pcloseResult = pclose(pipe);
    if (count == 0) {
        LOGE("ROOT scan returned no entries (pclose=%d): %s", pcloseResult, path.c_str());
        return false;
    }

    enrichEntriesStatRoot(path, entries);

    LOGD("ROOT scan SUCCESS: %s (%d entries, pclose=%d)", path.c_str(), count, pcloseResult);
    return true;
}

/**
 * 统一扫描入口：同时尝试原生和 ROOT，取成功的结果
 * 不再判断是否需要 ROOT，直接并行尝试
 */
static bool needsRootListing(const std::string& path) {
    if (path == "/" || path == "/data" || path == "/system" || path == "/vendor" ||
        path == "/proc" || path == "/sys") {
        return true;
    }
    // /data/data 及其子目录：应用私有数据，opendir 可能返回不完整结果，必须 ROOT 优先
    if (path == "/data/data" || path.rfind("/data/data/", 0) == 0) {
        return true;
    }
    // 外置存储 Android/data、Android/obb：第三方包目录受 Scoped Storage 隔离，
    // 普通 uid 的 stat 返回虚假数据（size=0, mode=644），必须 ROOT 读取真实元数据。
    // 匹配多种路径形式：/storage/emulated/0/、/sdcard/、/storage/*/（多用户）
    if (path.find("/Android/data/") != std::string::npos ||
        path.find("/Android/obb/") != std::string::npos) {
        // 排除 /data/data/ 下碰巧包含 Android/data 的路径（已由上方 /data/data/ 规则覆盖）
        if (path.find("/storage/") != std::string::npos ||
            path.find("/sdcard/") != std::string::npos ||
            path.rfind("/sdcard", 0) == 0) {
            return true;
        }
    }
    return false;
}

/**
 * 判断路径是否位于第三方 Android/data/obb 隔离目录。
 * 这些目录下普通 uid 的 stat 返回虚假数据（size=0, mode=644），
 * 必须使用 root 扫描；root 扫描失败时不能降级到 native（数据全是假的）。
 */
static bool isIsolatedStoragePath(const std::string& path) {
    if (path.find("/Android/data/") == std::string::npos &&
        path.find("/Android/obb/") == std::string::npos) {
        return false;
    }
    return path.find("/storage/") != std::string::npos ||
           path.find("/sdcard/") != std::string::npos ||
           path.rfind("/sdcard", 0) == 0;
}

static bool scanDirectory(const std::string& path, std::vector<FileEntry>& entries) {
    std::vector<FileEntry> nativeEntries;
    std::vector<FileEntry> rootEntries;

    // 根文件系统目录：优先 ROOT 列出（原生 opendir 往往不完整或权限不足）
    if (needsRootListing(path)) {
        if (scanRoot(path, rootEntries) && !rootEntries.empty()) {
            entries = rootEntries;
            LOGD("Using ROOT scan for system path: %s (%zu entries)", path.c_str(), entries.size());
            return true;
        }
        // ★ 第三方 Android/data/obb 隔离目录：native 扫描返回的全是假数据（size=0, mode=644），
        // 绝对不能降级到 native，否则 UI 显示 0B 假文件。root 失败就返回空。
        if (isIsolatedStoragePath(path)) {
            LOGE("ROOT scan failed for isolated storage path, NO native fallback: %s", path.c_str());
            return false;
        }
        if (scanNative(path, nativeEntries) && !nativeEntries.empty()) {
            entries = nativeEntries;
            LOGD("ROOT failed, native fallback: %s (%zu entries)", path.c_str(), entries.size());
            return true;
        }
        LOGE("ROOT and native scan failed for system path: %s", path.c_str());
        return false;
    }

    bool nativeSuccess = scanNative(path, nativeEntries);

    if (nativeSuccess && !nativeEntries.empty()) {
        entries = nativeEntries;
        LOGD("Using native scan result: %s (%zu entries)", path.c_str(), entries.size());
        return true;
    }

    // 原生扫描失败或无结果，才尝试 ROOT 扫描
    bool rootSuccess = scanRoot(path, rootEntries);

    if (rootSuccess && !rootEntries.empty()) {
        entries = rootEntries;
        LOGD("Using ROOT scan result: %s (%zu entries)", path.c_str(), entries.size());
        return true;
    }

    LOGE("Both native and ROOT scan failed: %s", path.c_str());
    return false;
}

/**
 * JNI 接口：扫描目录（带排序和过滤）
 * MT 管理器顶级优化：C++ 层直接排序、过滤，减少 Java 层开销
 * 
 * @param jPath 目录路径
 * @param jShowHidden 是否显示隐藏文件
 * @param jNameFilter 名称过滤（空字符串表示不过滤）
 * @param jSortMode 排序模式：0=名称, 1=大小, 2=时间
 * @param jSortAscending 是否升序
 */
extern "C"
JNIEXPORT jobjectArray JNICALL
Java_com_tencent_weishi_file_NativeFileScanner_scanDirectoryNative(
        JNIEnv *env,
        jobject /* this */,
        jstring jPath) {

    const char *path = env->GetStringUTFChars(jPath, nullptr);
    if (path == nullptr) {
        LOGE("Failed to get path string");
        return nullptr;
    }

    std::vector<FileEntry> entries;
    bool success = scanDirectory(path, entries);
    
    env->ReleaseStringUTFChars(jPath, path);

    if (!success || entries.empty()) {
        // 返回空数组
        jclass fileEntryClass = env->FindClass("com/tencent/weishi/file/NativeFileEntry");
        if (fileEntryClass != nullptr) {
            jobjectArray emptyResult = env->NewObjectArray(0, fileEntryClass, nullptr);
            env->DeleteLocalRef(fileEntryClass);
            return emptyResult;
        }
        return nullptr;
    }

    // 创建 Java 对象数组
    jclass fileEntryClass = env->FindClass("com/tencent/weishi/file/NativeFileEntry");
    if (fileEntryClass == nullptr) {
        LOGE("Failed to find NativeFileEntry class");
        return nullptr;
    }

    jmethodID constructor = env->GetMethodID(fileEntryClass, "<init>",
                                             "(Ljava/lang/String;ZJJI)V");
    if (constructor == nullptr) {
        LOGE("Failed to find constructor");
        env->DeleteLocalRef(fileEntryClass);
        return nullptr;
    }

    jobjectArray result = env->NewObjectArray(entries.size(), fileEntryClass, nullptr);
    if (result == nullptr) {
        LOGE("Failed to create object array");
        env->DeleteLocalRef(fileEntryClass);
        return nullptr;
    }

    for (size_t i = 0; i < entries.size(); i++) {
        const FileEntry &entry = entries[i];

        jstring jName = env->NewStringUTF(entry.name.c_str());
        jobject fileEntry = env->NewObject(fileEntryClass, constructor,
                                           jName,
                                           entry.is_dir,
                                           entry.size,
                                           entry.modified,
                                           entry.mode);

        env->SetObjectArrayElement(result, i, fileEntry);
        env->DeleteLocalRef(jName);
        env->DeleteLocalRef(fileEntry);
    }

    env->DeleteLocalRef(fileEntryClass);
    return result;
}

/**
 * JNI 接口：扫描目录（带排序和过滤）- 顶级优化版
 * C++ 层直接完成排序和过滤，减少 Java 层集合遍历
 */
extern "C"
JNIEXPORT jobjectArray JNICALL
Java_com_tencent_weishi_file_NativeFileScanner_scanDirectoryFilteredNative(
        JNIEnv *env,
        jobject /* this */,
        jstring jPath,
        jboolean jShowHidden,
        jstring jNameFilter,
        jint jSortMode,
        jboolean jSortAscending) {

    const char *path = env->GetStringUTFChars(jPath, nullptr);
    if (path == nullptr) {
        LOGE("Failed to get path string");
        return nullptr;
    }

    const char *nameFilter = nullptr;
    if (jNameFilter != nullptr) {
        nameFilter = env->GetStringUTFChars(jNameFilter, nullptr);
    }

    std::vector<FileEntry> entries;
    bool success = scanDirectory(path, entries);
    
    env->ReleaseStringUTFChars(jPath, path);

    if (!success) {
        if (nameFilter) env->ReleaseStringUTFChars(jNameFilter, nameFilter);
        jclass fileEntryClass = env->FindClass("com/tencent/weishi/file/NativeFileEntry");
        if (fileEntryClass != nullptr) {
            jobjectArray emptyResult = env->NewObjectArray(0, fileEntryClass, nullptr);
            env->DeleteLocalRef(fileEntryClass);
            return emptyResult;
        }
        return nullptr;
    }

    // 1. 过滤隐藏文件
    if (!jShowHidden) {
        entries.erase(
            std::remove_if(entries.begin(), entries.end(),
                [](const FileEntry& e) { return e.name[0] == '.'; }),
            entries.end()
        );
    }

    // 2. 名称过滤
    if (nameFilter != nullptr && strlen(nameFilter) > 0) {
        std::string filterLower = nameFilter;
        // 转小写
        for (char& c : filterLower) {
            c = tolower(c);
        }
        
        // 提取扩展名（如果是 .xxx 格式）
        std::string extFilter;
        if (filterLower[0] == '.' && filterLower.length() > 1) {
            extFilter = filterLower.substr(1);
        }
        
        entries.erase(
            std::remove_if(entries.begin(), entries.end(),
                [&filterLower, &extFilter](const FileEntry& e) {
                    std::string nameLower = e.name;
                    for (char& c : nameLower) {
                        c = tolower(c);
                    }
                    
                    // 检查名称包含
                    if (nameLower.find(filterLower) != std::string::npos) {
                        return false;
                    }
                    
                    // 检查扩展名匹配
                    if (!extFilter.empty()) {
                        size_t dotPos = nameLower.rfind('.');
                        if (dotPos != std::string::npos) {
                            std::string ext = nameLower.substr(dotPos + 1);
                            if (ext == extFilter) {
                                return false;
                            }
                        }
                    }
                    
                    return true;
                }),
            entries.end()
        );
        
        env->ReleaseStringUTFChars(jNameFilter, nameFilter);
    }

    // 3. 排序
    if (jSortMode == 0) {
        // 按名称排序
        std::sort(entries.begin(), entries.end(),
            [jSortAscending](const FileEntry& a, const FileEntry& b) {
                // 目录优先
                if (a.is_dir != b.is_dir) return a.is_dir;
                
                // 名称比较（忽略大小写）
                std::string aLower = a.name;
                std::string bLower = b.name;
                for (char& c : aLower) c = tolower(c);
                for (char& c : bLower) c = tolower(c);
                
                return jSortAscending ? (aLower < bLower) : (aLower > bLower);
            });
    } else if (jSortMode == 1) {
        // 按大小排序
        std::sort(entries.begin(), entries.end(),
            [jSortAscending](const FileEntry& a, const FileEntry& b) {
                if (a.is_dir != b.is_dir) return a.is_dir;
                return jSortAscending ? (a.size < b.size) : (a.size > b.size);
            });
    } else if (jSortMode == 2) {
        // 按时间排序
        std::sort(entries.begin(), entries.end(),
            [jSortAscending](const FileEntry& a, const FileEntry& b) {
                if (a.is_dir != b.is_dir) return a.is_dir;
                return jSortAscending ? (a.modified < b.modified) : (a.modified > b.modified);
            });
    }

    // 4. 创建 Java 对象数组
    jclass fileEntryClass = env->FindClass("com/tencent/weishi/file/NativeFileEntry");
    if (fileEntryClass == nullptr) {
        LOGE("Failed to find NativeFileEntry class");
        return nullptr;
    }

    jmethodID constructor = env->GetMethodID(fileEntryClass, "<init>",
                                             "(Ljava/lang/String;ZJJI)V");
    if (constructor == nullptr) {
        LOGE("Failed to find constructor");
        env->DeleteLocalRef(fileEntryClass);
        return nullptr;
    }

    jobjectArray result = env->NewObjectArray(entries.size(), fileEntryClass, nullptr);
    if (result == nullptr) {
        LOGE("Failed to create object array");
        env->DeleteLocalRef(fileEntryClass);
        return nullptr;
    }

    for (size_t i = 0; i < entries.size(); i++) {
        const FileEntry &entry = entries[i];

        jstring jName = env->NewStringUTF(entry.name.c_str());
        jobject fileEntry = env->NewObject(fileEntryClass, constructor,
                                           jName,
                                           entry.is_dir,
                                           entry.size,
                                           entry.modified,
                                           entry.mode);

        env->SetObjectArrayElement(result, i, fileEntry);
        env->DeleteLocalRef(jName);
        env->DeleteLocalRef(fileEntry);
    }

    env->DeleteLocalRef(fileEntryClass);
    
    LOGD("Filtered scan: %s (%zu entries after filter/sort)", path, entries.size());
    return result;
}

/**
 * JNI 接口：检查目录是否可访问
 * 同时尝试普通权限和 ROOT，不再判断
 */
extern "C"
JNIEXPORT jboolean JNICALL
Java_com_tencent_weishi_file_NativeFileScanner_canAccessDirectoryNative(
        JNIEnv *env,
        jobject /* this */,
        jstring jPath) {

    const char *path = env->GetStringUTFChars(jPath, nullptr);
    if (path == nullptr) {
        return JNI_FALSE;
    }

    // 特殊处理：根目录总是可以访问
    if (strcmp(path, "/") == 0) {
        LOGD("Root directory always accessible");
        env->ReleaseStringUTFChars(jPath, path);
        return JNI_TRUE;
    }

    bool canAccess = false;

    // 1. 尝试普通权限
    DIR* dir = opendir(path);
    if (dir != nullptr) {
        closedir(dir);
        canAccess = true;
        LOGD("Native access OK: %s", path);
    } else {
        // 2. 普通权限失败，尝试 ROOT（使用智能 su 命令）
        std::string su_cmd = getSuCommand();
        // P0 注入修复：路径经 shellQuote 转义；同时改用 std::string 拼接，
        // 消除 char[512] 在超长路径下 snprintf 静默截断（截断会把命令切坏）。
        std::string script = "test -d ";
        script += shellQuote(path);
        script += " && echo 1";
        std::string cmd = wrapSuShell(su_cmd + " " + shellQuote(script));

        FILE* pipe = popen(cmd.c_str(), "r");
        if (pipe) {
            char buffer[16];
            if (fgets(buffer, sizeof(buffer), pipe) != nullptr) {
                canAccess = (buffer[0] == '1');
                if (canAccess) {
                    LOGD("ROOT access OK: %s", path);
                }
            }
            pclose(pipe);
        }
    }

    if (!canAccess) {
        LOGE("Cannot access (both native and ROOT failed): %s", path);
    }

    env->ReleaseStringUTFChars(jPath, path);
    return canAccess ? JNI_TRUE : JNI_FALSE;
}

/**
 * JNI 接口：获取文件数量
 */
extern "C"
JNIEXPORT jint JNICALL
Java_com_tencent_weishi_file_NativeFileScanner_getFileCountNative(
        JNIEnv *env,
        jobject /* this */,
        jstring jPath) {

    const char *path = env->GetStringUTFChars(jPath, nullptr);
    if (path == nullptr) {
        return 0;
    }

    int count = 0;
    
    // 1. 尝试普通权限
    DIR *dir = opendir(path);
    if (dir != nullptr) {
        struct dirent *entry;
        while ((entry = readdir(dir)) != nullptr) {
            if (strcmp(entry->d_name, ".") != 0 && strcmp(entry->d_name, "..") != 0) {
                count++;
            }
        }
        closedir(dir);
        LOGD("Native count: %s (%d entries)", path, count);
    } else {
        // 2. 普通权限失败，使用 ROOT（不判断，直接尝试）
        std::string su_cmd = getSuCommand();
        // P0 注入修复：同 canAccessDirectoryNative——shellQuote 转义路径，
        // 并去掉 char[2048] 的 snprintf 截断风险（超长路径会被静默切断）。
        std::string script = "ls -1A ";
        script += shellQuote(path);
        script += " 2>/dev/null | wc -l";
        std::string cmd = wrapSuShell(su_cmd + " " + shellQuote(script));

        FILE* pipe = popen(cmd.c_str(), "r");
        if (pipe) {
            char buffer[32];
            if (fgets(buffer, sizeof(buffer), pipe) != nullptr) {
                count = atoi(buffer);
                LOGD("ROOT count: %s (%d entries)", path, count);
            }
            pclose(pipe);
        }
        
        if (count == 0) {
            LOGE("Count failed (both native and ROOT): %s", path);
        }
    }

    env->ReleaseStringUTFChars(jPath, path);
    return count;
}

/**
 * JNI 接口：设置自定义 su 路径
 */
extern "C"
JNIEXPORT void JNICALL
Java_com_tencent_weishi_file_NativeFileScanner_setCustomSuPathNative(
        JNIEnv *env,
        jobject /* this */,
        jstring jSuPath) {
    
    if (jSuPath == nullptr) {
        g_su_path_resolved = false;
        g_su_path.clear();
        resetSuCommandCache();
        LOGI("Custom su path cleared, will auto-detect");
        return;
    }

    const char *suPath = env->GetStringUTFChars(jSuPath, nullptr);
    if (suPath != nullptr) {
        g_su_path = suPath;
        g_su_path_resolved = true;
        resetSuCommandCache();
        LOGI("Custom su path set: %s", suPath);
        env->ReleaseStringUTFChars(jSuPath, suPath);
    }
}

/**
 * JNI 接口：获取当前使用的 su 路径
 */
extern "C"
JNIEXPORT jstring JNICALL
Java_com_tencent_weishi_file_NativeFileScanner_getCurrentSuPathNative(
        JNIEnv *env,
        jobject /* this */) {
    
    std::string su_path = resolveSuPath();
    return env->NewStringUTF(su_path.c_str());
}

/**
 * JNI 接口：测试 su 是否可用
 */
extern "C"
JNIEXPORT jboolean JNICALL
Java_com_tencent_weishi_file_NativeFileScanner_testSuAvailableNative(
        JNIEnv *env,
        jobject /* this */) {
    
    std::string su_cmd = getSuCommand();
    char cmd[256];
    snprintf(cmd, sizeof(cmd), "%s 'id' 2>/dev/null", su_cmd.c_str());

    FILE* pipe = popen(wrapSuShell(cmd).c_str(), "r");
    if (!pipe) {
        return JNI_FALSE;
    }
    
    char buffer[256];
    bool found_root = false;
    while (fgets(buffer, sizeof(buffer), pipe)) {
        if (strstr(buffer, "uid=0") != nullptr) {
            found_root = true;
            break;
        }
    }
    
    pclose(pipe);
    return found_root ? JNI_TRUE : JNI_FALSE;
}

/**
 * JNI 接口：设置是否使用 mount-master（-mm）标志
 * 由 Kotlin 侧在初始化时根据 RootShell 探测结果同步
 * -mm 确保 su 命令在全局 mount namespace 执行，
 * 否则 /data/data 等目录在不完整的命名空间中看不到全部条目
 */
extern "C"
JNIEXPORT void JNICALL
Java_com_tencent_weishi_file_NativeFileScanner_setMountMasterNative(
        JNIEnv *env,
        jobject /* this */,
        jboolean useMountMaster) {
    g_use_mount_master = (useMountMaster == JNI_TRUE);
    resetSuCommandCache();
    LOGI("mount-master flag set: %s", g_use_mount_master ? "true" : "false");
}
