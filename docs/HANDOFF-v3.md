# HANDOFF v3 · 2026-12-04 00:05

> 替代 `HANDOFF-v2.md`（v2 保留作历史）。本文件是**明天开工的唯一入口**。
> 仓库 `wn1209506632/HamburgerTerminal`，`main = ed315b2`，工作区干净。
> 设备：真机 `7939bd1e`（realme RMX5010 / Android 17 / KernelSU）**今日全程离线，未验**；
> 所有验证在模拟器 `kuromi_root`（API 34 / x86_64 / google_apis）完成。

---

## 1. 今日提交（15 笔，全部已推 main）

| # | sha | 内容 | 测试 |
|---|---|---|---|
| 1 | `1f61a2a` | B1 搜索内核：MT 通配符 `*`/`?`/首尾补 `*`/`.后缀`/`!否定`，nameFilter 去持久化，两套过滤合一 | 80 |
| 2 | `def41ce` | B2a 内联过滤条：边输边筛，替换搜索对话框 | 80 |
| 3 | `8830154` | 状态栏图标不可见：显式 `SystemBarStyle` + 移除 `windowDrawsSystemBarBackgrounds` | 80 |
| 4 | `4733ea8` | .sh 执行链六处缺陷（详见 §5.2） | 80 |
| 5 | `7aecd08` | B2b 搜索对话框：表达式/子目录/大小/内容四维，Flow 可取消，结果页跳转 | 206 |
| 6 | `50c0019` | 文案落地：28 处俏皮话做副标题，41 个 key，删除/移动新增确认框 | 206 |
| 7 | `10e4a70` | 门禁：字号裸值改令牌 + execSu 基线 42→44（附理由） | 206 |
| 8 | `e137fa6` | B3 导航管线：19 个跳转点收口 `FileNavigator`，后退/前进/返回上级分离，修 3 处漏刷新 | 240 |
| 9 | `f9c0104` | B4 长按交互：路径跳转框（带历史）、长按复制、属性可复制、书签拖动排序/右滑删除 | 240 |
| 10 | `a8e24c1` | 棘轮下调（Toast 83 / 裸色 4 / 裸字号 49） | 240 |
| 11 | `ccb3e35` | B5 多选底栏：全选/反选/取消/类选/连选 + 批量操作二次确认 | 256 |
| 12 | `28948fa` | B6 手势：`Modifier.fileRowSwipe`，左右滑都进多选、纵向不误触、索引按真实行反查、行高固定 56dp | 286 |
| 13 | `665c770` | B7 归档：压缩级别 7 档 + APK 模式 + 更新方式 3 种 + ZIP 内重命名完整路径 | 324 |
| 14 | `d2335dd` | B8 反馈层：FeedbackHost 接管 Toast（**83→2**），错误 Snackbar 长按复制全文 | 324 |
| 15 | `ed315b2` | P4 真 PTY：termux TerminalView 替掉伪终端 + MT 两行快捷键栏 | 324 |

**门禁**：`GRADLE_ARGS="--offline" ./tools/verify.sh` → **PASS，阻断 0**（警告 1 = lint 存量）。
**APK**：24M（arm64-v8a only）。**@Test**：164 条 / 18 个测试类。

---

## 2. MT 规格对照（`MT-SPEC.md` §9 的 8 批）

| 批 | 规格要点 | 状态 |
|---|---|---|
| B1 | `*` = 0..N、`?` = 1、首尾补 `*`、`.后缀` 特例、否定 | ✅ 完成，含教材 4 例单测 |
| B2a | 过滤：当前目录即时筛 | ✅ 完成（内联过滤条，非对话框 —— 有意优化） |
| B2b | 搜索：表达式 + 子目录 + 大小 + 内容(区分大小写) + 结果页 | ✅ 完成 |
| B3 | 双窗口：后退 ≠ 返回上级；同步；无粘贴 | ✅ 完成 |
| B4 | 长按"返回上级"输路径跳转；长按路径复制；书签拖动排序/右滑删除 | ✅ 完成 |
| B5 | 多选五键：全选/反选/取消/类选/连选 | ✅ 完成 |
| B6 | 左右滑都进多选，区间按真实行 | ✅ 完成（顺手修了"长文件名必选错行"） |
| B7 | 压缩 7 档 + APK 模式 + 更新方式 3 种 + ZIP 内重命名完整路径 | ✅ 完成（"ZIP 内编辑回写"未做，见 §4） |
| B8 | Toast→Snackbar，错误可长按复制 | ✅ 完成 |
| P4 | 终端 = termux 真 PTY + MT 键栏 | ✅ 完成（htop 真跑通） |

**明确不做**（用户原话「逆向功能不要」）：APK/DEX/ARSC/XML 编辑、翻译模式、应用签名、全部实战章；外置存储 SAF 授权（自用走 `MANAGE_EXTERNAL_STORAGE` 更省事）。

---

## 3. ⚠️ 明天真机待测清单（模拟器验不了 / 需真实 root）

> 逐条打勾。命令都在项目根执行。

### 3.1 必修（P0）

| # | 项 | 为什么模拟器验不了 | 命令 / 判据 |
|---|---|---|---|
| 1 | **终端 root 链路** | 模拟器 `su` 是 toybox 方言（`/system/xbin/su` 750 root:shell），app 提不了权，P4 截图里提示符是 `$` 不是 `#` | 进终端 → 提示符应为 `:/ #`；`id` 返回 `uid=0(root) context=u:r:ksu:s0` |
| 2 | **`/data/adb` 下 .sh 真执行** | 同上，且 `/data/adb` 是 700 root:root | 打开 `/data/adb/achao/阿灵的腾讯游戏通用清理…sh` → 确认对话框里 ROOT 复选框**已锁死勾选**（新增行为）→ 执行 → 不再只吐一行 Permission denied |
| 3 | **htop on arm64** | 模拟器是 x86_64，`libtermux.so` 走的是 x86 那份 | 终端输 `htop` → 全屏 TUI；`uname -m` 应为 `aarch64` |
| 4 | **只读分区自动挂载读写** | 模拟器 SELinux 被 `setenforce 0`，降级链没真跑 | 改 `/system` 或 `/vendor` 下任一文件 → 应自动挂载 rw 或明确报错（不是静默失败） |
| 5 | **状态栏 on ColorOS** | 模拟器是 AOSP 主题，ColorOS 有自己那套 `windowDrawsSystemBarBackgrounds` 处理 | 深浅各截一张，状态栏时间/电量必须可辨（判据：非背景像素 > 5%） |

### 3.2 手感（P1）

| # | 项 | 注意 |
|---|---|---|
| 6 | 双栏滑选 | 模拟器是鼠标拖拽，真机是手指。**重点验：长文件名目录里从第 1 行滑到第 10 行，选中的是不是正好 1–10** |
| 7 | 快捷键栏触摸 | 两行键栏在真机分辨率下会不会太挤；`Ctrl` 粘滞后点 `C` 能否中断 |
| 8 | 书签拖动排序 | 手指长按拖动 vs 模拟器鼠标长按 |
| 9 | 终端键盘弹出 | 点终端区域唤键盘，输入后终端内容不被输入法遮住 |

### 3.3 回归（P2）

| # | 项 |
|---|---|
| 10 | 八项清理全绿（`pm clear`、`/data/local/tmp`、`/sdcard/*.xml`、`logcat -c`、appops、SukiSU `.allowlist`） |
| 11 | 冷启动 3 秒内出首屏；无文件被静默过滤（B1 病根回归） |
| 12 | 装 app 后首进终端会自动解压内置 shell（`bash` 1889064B + `busybox` 2143584B） |

---

## 4. 技术债（已知未做，按优先级）

| 级 | 项 | 说明 |
|---|---|---|
| P1 | **ZIP 内直接编辑并回写** | MT 有「编辑后提示是否重新打包替换」，B7 按优先级停在第 3 项，未做 |
| P1 | **`MtDialogs.kt` 733 行 / 22 参数** | 该拆，但拆错就砸一片。建议按对话框类型拆成多个文件 |
| P2 | 侧栏 10 处历史裸字号 | 未迁移到令牌（棘轮已降到 49，这 10 处在内） |
| P2 | 书签拖动无自动滚屏 | 列表超 5 行时需先滚到可见区才能拖 |
| P2 | 底栏书签图标仍开旧弹窗 | 与侧栏书签是两套入口，未合并 |
| P2 | `ApkExtractScreen` 遗留 1 处 Toast | B8 只迁了两类，这是漏网 |
| P3 | 旋转会退回文件列表 | 既有导航问题（P4 验 resize 时绕过了） |
| P3 | root 搜索走 `su grep` | 内容搜索在 root 下逐文件 grep，大目录可能慢 |

---

## 5. 环境备忘（今天踩的坑，别再踩）

### 5.1 GitHub 推送
本机 **DNS 把 `github.com` 污染到 `57.155.223.240`（不可达）**，HTTPS 必挂（`Recv failure` / `timeout`）。
**一律走 SSH**：`git push git@github.com:wn1209506632/HamburgerTerminal.git main`
`api.github.com` 解析正常，`gh api` 回读不受影响。

### 5.2 `pm clear` 会删掉内置 shell 运行时
`/data/data/com.tencent.weishi/files/termux/` 是运行时解压出来的。**`pm clear` 或重装后终端会报「内置 shell 未就绪」**。
现已修复：缺失时自动重试解压一次，失败给中文提示；设置页有「重新解压内置 shell」自救入口。

### 5.3 busybox 1.36 方言
`busybox script -c` **不是** `sh -c` 的别名，带引号路径必 `ENOENT`。已改为 `eval "$WISHI_CMD"`。
另：PTY 环境必须带 `TMPDIR`，否则 `script` 往 `/data/local` 写临时文件被拒。

### 5.4 模拟器 su
`kuromi_root`（API 34）的 `/system/xbin/su` 是 **toybox 方言**（750 root:shell），app 无法提权 → 候选链自动回落普通 `sh`。
所以模拟器上验终端只能验「能不能跑命令」，**验不了 root**。KernelSU 的 `su -c` 仍是第一候选。

### 5.5 破坏性测试沙箱
`tools/verify.sh` 已守「测试源码无递归删除 / 无绝对盘符路径」，`CopyTargetGuardTest` 守拷贝目标。
**历史教训**：子代理曾用 `deleteRecursive(File("/"))` 在 Windows 上解析成 `D:\`，把 D 盘删了。

---

## 6. 文档索引

| 文件 | 用途 |
|---|---|
| `MT-SPEC.md` | MT 手册六章原文规格 + 现状差距 + 8 批划分 |
| `COPY-DECK.md` | 28 处文案表（采用 + 备选 + 语气） |
| `DECISIONS.md` | D1–D5（含 D3 多选七条规格，已按手册修正） |
| `sec-audit/fix-list.md` | 安全审计 P0×3 / P1×5 / P2×4（**P0 已由 `4f36d51`/`761000b`/`f27d832` 那批修复**） |
| `sh-diag/report.md` | .sh 执行失败的完整诊断（两条根因 + 6 条修复） |
| `p3-*/`、`p4/`、`p4-commit/` | 各批实现报告 + 证据（截图/命令输出） |

---

## 7. 真机验收结果（2026-12-04）

> 设备：真机 `7939bd1e`——realme **RMX5010** / **Android 17** / **arm64** / **KernelSU** / **4KB 页**。
> 结论：§3 的 12 条待测清单 **12/12 全过**，真机专属问题 4 个全部修完。

### 7.1 清单结果：12/12

| 批次 | 条数 | 覆盖 | 结果 |
|---|---|---|---|
| A | 5 | §3.1 必修（P0）：终端 root 链路、`/data/adb` 下 .sh 真执行、htop on arm64、只读分区自动挂载读写、ColorOS 状态栏 | ✅ 5/5 |
| B | 7 | §3.2 手感（P1）4 条 + §3.3 回归（P2）3 条 | ✅ 7/7 |

关键判据实测：提示符 `:/ #`；`id` → `uid=0(root) … context=u:r:ksu:s0`；`uname -m` → `aarch64`；`htop` 全屏 TUI 正常；
`/data/adb` 下 .sh 在 App 内执行成功（不再只吐 Permission denied）；`/system` 写入明确报「该分区只读（erofs），无法写入」；
冷启 3 次 logcat 无页大小（PageSizeMismatch）告警。逐条证据见 `device-real-a/`、`device-real-b/`、`fix-16kb/`。

### 7.2 真机专属发现与修复

**1）`PtySession` 缺 `argv[0]` → KernelSU 提权静默失败（P0，`7834c10`）**
termux JNI 是 `execvp(cmd, argv)`，args 原样当 argv，**不补 `argv[0]`**。
真机 `/system/bin/su` 与 `/data/adb/ksud` 是同 inode 的 **multicall 二进制，按 `argv[0]` 分派子命令**；
`argv[0] == "-c"` 时直接掉进 ksud 的 clap 顶层 CLI：`error: unrecognized subcommand …`，exit 2。
模拟器的 `toybox su` 只认 `-c`，这个坑**永远暴露不了**。
修复：`PtySession.start()` 统一用 `argvWithProgramName(shellPath, args)` 补 `argv[0]`，`shellCandidates()` 语义不变；
新增 `PtyArgvTest`（4 条）锁死防回归。

**2）`libtermux.so` 4KB 对齐 → 16KB 页不兼容（P1，`69397db`）**
JitPack 的 terminal-emulator 0.118.0 AAR 自带 `libtermux.so` 是 **4KB 对齐（LOAD Align=0x1000）**，
不满足 16KB 页要求；而 JitPack 上**没有任何 tag 产出 16KB 版本**（0.118.1 / 0.118.3 / 0.119.0-beta.* 要么 404，要么 `.so` 依旧 0x1000）。
修复：用同一份上游源码（v0.118.0 `termux.c`，GPLv3，逻辑未改）本地重编，CMake 显式加
`-Wl,-z,max-page-size=16384`；`libhamburger_native.so` 同步钉死；`packaging.pickFirsts` 消解与 AAR 的重复。
验证：四个 `.so` LOAD Align 全 `0x4000`。

**3）只读分区错误文案具体化（erofs，`7834c10`）**
真机 `/system`、`/vendor` 是 **erofs**，remount rw 不可行；原来只回「操作失败」，看不出是文件系统只读。
现在按 `/proc/mounts` 最长前缀匹配取文件系统类型（不起 `su`），命中 EROFS / Read-only 时提示
「该分区只读（erofs），无法写入：<path>」，覆盖新建文件/文件夹、重命名、粘贴。`RootShell` 的「不自动 remount」策略未动。

**4）终端运行时副标题三态（P2，`69397db`）**
副标题原来固定显示 `error_shell_sub`（厨房还没开火。），真机首次进入需解压时纯属误导。
改为按运行时真实状态显示三态：**已就绪 / 错误 / 探测中**，新增 `terminal_runtime_ready`、`terminal_runtime_checking` 两个 key。

### 7.3 技术债（2026-12-04 更新）

| 级 | 项 | 说明 |
|---|---|---|
| P1 | **ZIP 内编辑并回写** | 仍未做（B7 停在第 3 项） |
| P1 | **`MtDialogs.kt` 733 行 / 22 参数** | 仍未拆；按对话框类型拆文件，别一把梭 |
| P2 | 侧栏裸字号 | 10 处历史裸值未迁移到令牌 |
| P2 | 书签拖动无自动滚屏 | 列表超 5 行要先滚到可见区才能拖 |
| P2 | 底栏书签图标未合并 | 与侧栏书签仍是两套入口 |
| P2 | `ApkExtractScreen` 遗留 1 处 Toast | B8 漏网 |
| P3 | 旋转退回文件列表 | 既有导航问题 |
| P3 | root 搜索走 `su grep` | 逐文件 grep，大目录可能慢 |
| 运维 | `pm clear` 后首次进终端 | 会自动解压；若仍遇「厨房还没开火」，进 **设置 → 重新解压内置 shell** |

### 7.4 版本

`v3.3`（annotated）打在 `69397db`：真机验收全绿——KernelSU `argv[0]` 修复、16KB 页对齐、只读分区文案。
