#!/usr/bin/env bash
# =============================================================================
# 汉堡终端 · P0 本地 verify 门禁
#
# 一条命令回答「我这次改动有没有把东西改坏」，由 5 个 job 组成：
#   1. unit      : 纯 JVM 单测（跨模块汇总：:app 4 类 / :core:common 1 类，共 37 条）
#   2. contrast   : WCAG AA 对比度审计（ContrastTest 顺带产出报告）
#   3. assemble   : :app:assembleDebug 必须能出包
#   4. lint       : :app:lintDebug（非阻断，只归档报告，因为存量告警未清理）
#   5. ratchet    : 架构/一致性棘轮 —— 症状计数不许增长、测试不许减少、
#                   测试源码里不许出现删除 API 与绝对盘符路径
#                   症状计数扫全部生产源码模块（:app / :core:* / :designsystem），
#                   不只 :app —— 否则把代码搬到 core/ 就能让计数凭空下落（假绿）
#
# 退出码：0 = 全部通过；1 = 有阻断项失败；2 = 环境/参数错误
#
# 用法：
#   ./tools/verify.sh                 # 全量（单测同时跑 :app 与 :core:common）
#   ./tools/verify.sh --fast          # 只跑单测 + 棘轮（跳过 assemble / lint）
#   ./tools/verify.sh --no-lint       # 跳过 lint
#   ./tools/verify.sh --print-baseline# 打印当前实测计数，用于更新 quality-baseline.env
#   GRADLE_ARGS="--offline" ./tools/verify.sh   # 冷缓存/断网环境
#
# 安全约定（血债）：本脚本只在下面这个沙箱目录里写日志与临时文件，
# 任何删除操作都不存在 —— 脚本里没有 rm/mv/delete，也不调用任何递归删除 API。
# =============================================================================
set -uo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SANDBOX="D:/Hermes/cache/runs/20261203-hamburger/phase-p0"
LOG_DIR="$SANDBOX/logs"
EVIDENCE_DIR="$SANDBOX/evidence"
# 生产源码根：模块拆分（B4a/B4b）后代码分布在 :app / :core:* / :designsystem，
# 棘轮必须扫全部生产模块；只扫 :app 会让搬到 core/ 的代码逃出门禁。
# 只取 src/main/java，不碰 src/test（测试里的字面量不是债务）与 build/ 产物。
MAIN_SRC_DIRS=("$REPO_ROOT/app/src/main/java/com/tencent/weishi")
for d in "$REPO_ROOT"/core/*/src/main/java/com/tencent/weishi \
         "$REPO_ROOT/designsystem/src/main/java/com/tencent/weishi"; do
  [[ -d "$d" ]] && MAIN_SRC_DIRS+=("$d")
done
# execSu( 只统计 file/ 包内（UI 层直连 root 的症状），逐模块取实际存在的 file/ 目录
FILE_SRC_DIRS=()
for d in "${MAIN_SRC_DIRS[@]}"; do
  [[ -d "$d/file" ]] && FILE_SRC_DIRS+=("$d/file")
done
if [[ ${#MAIN_SRC_DIRS[@]} -eq 0 || ${#FILE_SRC_DIRS[@]} -eq 0 ]]; then
  echo "FATAL: 生产源码目录缺失（MAIN_SRC_DIRS=${#MAIN_SRC_DIRS[@]} FILE_SRC_DIRS=${#FILE_SRC_DIRS[@]}）" >&2
  exit 2
fi
# 测试源码可能在多个模块（:app 与 :core:*），棘轮必须统计全部，否则拆分模块会
# 让 @Test 计数凭空掉下来，触发假红。
TEST_ROOTS=$(find "$REPO_ROOT" -type d -path "*/src/test/java" -not -path "*/build/*" 2>/dev/null | sort)
TEST_SRC="$REPO_ROOT/app/src/test/java"
BASELINE_FILE="$REPO_ROOT/tools/quality-baseline.env"
GRADLE_ARGS="${GRADLE_ARGS:-}"

RUN_ID="$(date +%Y%m%d-%H%M%S)"
LOG="$LOG_DIR/verify-$RUN_ID.log"

fast=0
run_lint=1
print_baseline=0

for arg in "$@"; do
  case "$arg" in
    --fast) fast=1 ;;
    --no-lint) run_lint=0 ;;
    --print-baseline) print_baseline=1 ;;
    -h|--help) sed -n '2,30p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数: $arg（--help 看用法）" >&2; exit 2 ;;
  esac
done

# ── 沙箱自检：路径必须含 phase-p0，且不是盘根/家目录 ──────────────────────────
case "$SANDBOX" in
  *phase-p0) : ;;
  *) echo "FATAL: SANDBOX 异常（$SANDBOX），拒绝写入。只允许 D:/Hermes/cache/runs/<run>/phase-p0" >&2; exit 3 ;;
esac
if [[ "$SANDBOX" == "/" || "$SANDBOX" == "C:/" || "$SANDBOX" == "D:/" || -z "$SANDBOX" ]]; then
  echo "FATAL: SANDBOX 指向盘根（$SANDBOX），拒绝写入。" >&2
  exit 3
fi

echo "repo   : $REPO_ROOT"
echo "sandbox: $SANDBOX"
echo "log    : $LOG"
echo

if [[ ! -d "$REPO_ROOT/app" || ! -f "$REPO_ROOT/settings.gradle.kts" ]]; then
  echo "FATAL: $REPO_ROOT 不像工程根目录（找不到 app/ 或 settings.gradle.kts）" >&2
  exit 2
fi
if [[ ! -f "$BASELINE_FILE" ]]; then
  echo "FATAL: 缺少基线文件 $BASELINE_FILE" >&2
  exit 2
fi

# shellcheck source=/dev/null
. "$BASELINE_FILE"

mkdir -p "$LOG_DIR" "$EVIDENCE_DIR"
: >"$LOG"

FAILED=()
WARNED=()

note() { printf '%s\n' "$*" | tee -a "$LOG"; }
ok()   { printf '  [ OK ] %s\n' "$*" | tee -a "$LOG"; }
bad()  { printf '  [FAIL] %s\n' "$*" | tee -a "$LOG"; FAILED+=("$*"); }
warn() { printf '  [WARN] %s\n' "$*" | tee -a "$LOG"; WARNED+=("$*"); }

# ── 计数工具 ────────────────────────────────────────────────────────────────
# count_matches <pattern> <grep 追加参数...>：返回匹配行数（0 也是 0，不是 1）
count_matches() {
  local pattern="$1"; shift
  grep -rnE "$pattern" --include='*.kt' "$@" 2>/dev/null | wc -l | tr -d ' '
}

print_baseline_now() {
  echo "DARK_THEME_BRANCH_MAX=$(count_matches 'if \(darkTheme\)' "${MAIN_SRC_DIRS[@]}")"
  echo "DARK_THEME_ANY_MAX=$(count_matches 'darkTheme' "${MAIN_SRC_DIRS[@]}")"
  # 主题定义本身不算裸色值：拆分前是 ui/theme/，拆分后是 :designsystem 模块，两者都排除
  echo "BARE_COLOR_MAX=$(count_matches 'Color\(0x' --exclude-dir=theme --exclude-dir=designsystem "${MAIN_SRC_DIRS[@]}")"
  echo "HARDCODED_FONT_SIZE_MAX=$(count_matches 'fontSize *= *[0-9]+(\.[0-9]+)?\.sp' "${MAIN_SRC_DIRS[@]}")"
  echo "TOAST_MAX=$(count_matches 'Toast\.makeText' "${MAIN_SRC_DIRS[@]}")"
  echo "EXECSU_IN_FILE_MAX=$(count_matches 'execSu\(' "${FILE_SRC_DIRS[@]}")"
  echo "MIN_UNIT_TESTS=$(count_matches '@Test' $TEST_ROOTS)"
  echo "MIN_TEST_CLASSES=$(grep -rlE '@Test' --include='*.kt' $TEST_ROOTS 2>/dev/null | wc -l | tr -d ' ')"
}

if [[ "$print_baseline" == "1" ]]; then
  print_baseline_now
  exit 0
fi

# ── 1. 单元测试 ─────────────────────────────────────────────────────────────
note "== [1/5] 单测：./gradlew :app:testDebugUnitTest :core:common:testDebugUnitTest =="
# 单测随代码走：ShellEscapeTest 在 :core:common。总用例数必须仍是 37（app 28 + core:common 9）。
if ( cd "$REPO_ROOT" && ./gradlew :app:testDebugUnitTest :core:common:testDebugUnitTest $GRADLE_ARGS ) >>"$LOG" 2>&1; then
  total=0; fails=0
  for f in $(find "$REPO_ROOT" -path '*/build/test-results/testDebugUnitTest/TEST-*.xml' -not -path '*/.gradle/*' 2>/dev/null | sort); do
    [[ -f "$f" ]] || continue
    t=$(grep -o 'tests="[0-9]*"' "$f" | head -1 | tr -dc '0-9')
    x=$(grep -o 'failures="[0-9]*"' "$f" | head -1 | tr -dc '0-9')
    e=$(grep -o 'errors="[0-9]*"' "$f" | head -1 | tr -dc '0-9')
    total=$((total + ${t:-0}))
    fails=$((fails + ${x:-0} + ${e:-0}))
  done
  if [[ "$fails" -gt 0 ]]; then
    bad "unit-tests: $fails 条失败（$total 条）"
  else
    ok "unit-tests: $total 条全绿"
  fi
else
  bad "unit-tests: gradle 失败（日志 $LOG）"
  tail -40 "$LOG"
fi

# 单测报告里的对比度审计产物归档
CONTRAST_MD="$REPO_ROOT/app/build/reports/contrast-report.md"
note
note "== [2/5] 对比度审计产物 =="
if [[ -f "$CONTRAST_MD" ]]; then
  cp "$CONTRAST_MD" "$EVIDENCE_DIR/contrast-report.md"
  cp "$REPO_ROOT/app/build/reports/contrast-report.csv" "$EVIDENCE_DIR/contrast-report.csv" 2>/dev/null
  ok "contrast-report.md → $EVIDENCE_DIR/contrast-report.md"
  grep -m1 '结果：' "$CONTRAST_MD" | sed 's/^/         /'
else
  bad "contrast: 未找到 $CONTRAST_MD（ContrastTest 没跑起来？）"
fi

# ── 3. 编译 ─────────────────────────────────────────────────────────────────
if [[ "$fast" == "1" ]]; then
  note
  note "== [3/5] 跳过 assembleDebug（--fast） =="
else
  note
  note "== [3/5] 编译：./gradlew :app:assembleDebug =="
  if ( cd "$REPO_ROOT" && ./gradlew :app:assembleDebug $GRADLE_ARGS ) >>"$LOG" 2>&1; then
    apk=$(find "$REPO_ROOT/app/build/outputs/apk/debug" -name '*.apk' -type f 2>/dev/null | head -1)
    if [[ -n "$apk" ]]; then
      ok "assembleDebug: $(basename "$apk") $(du -h "$apk" | cut -f1)"
    else
      warn "assembleDebug 成功但没找到 APK（输出目录变了？）"
    fi
  else
    bad "assembleDebug 失败（日志 $LOG）"
    tail -40 "$LOG"
  fi
fi

# ── 4. lint ─────────────────────────────────────────────────────────────────
if [[ "$fast" == "1" || "$run_lint" == "0" ]]; then
  note
  note "== [4/5] 跳过 lint（--fast / --no-lint） =="
else
  note
  note "== [4/5] lint：./gradlew :app:lintDebug（非阻断） =="
  if ( cd "$REPO_ROOT" && ./gradlew :app:lintDebug $GRADLE_ARGS ) >>"$LOG" 2>&1; then
    ok "lintDebug: 通过"
  else
    warn "lintDebug 有告警/失败（存量未清理，本轮不阻断；报告 app/build/reports/lint-results-debug.html）"
  fi
fi

# ── 5. 棘轮（架构 / 一致性） ────────────────────────────────────────────────
note
note "== [5/5] 棘轮检查 =="

check_max() { # name current baseline
  local name="$1" cur="$2" base="$3"
  if [[ "$cur" -gt "$base" ]]; then
    bad "$name: $cur > 基线 $base（技术债在长，要么改回去，要么在质量评审里显式抬基线）"
  elif [[ "$cur" -lt "$base" ]]; then
    ok "$name: $cur <= $base（债务下降，请把 quality-baseline.env 的基线调到 $cur）"
  else
    ok "$name: $cur = 基线"
  fi
}

check_min() {
  local name="$1" cur="$2" floor="$3"
  if [[ "$cur" -lt "$floor" ]]; then
    bad "$name: $cur < 下限 $floor（不许靠删测试/删断言变绿）"
  else
    ok "$name: $cur >= $floor"
  fi
}

check_max "darkTheme 分支数"        "$(count_matches 'if \(darkTheme\)' "${MAIN_SRC_DIRS[@]}")"      "$DARK_THEME_BRANCH_MAX"
check_max "darkTheme 引用数"        "$(count_matches 'darkTheme' "${MAIN_SRC_DIRS[@]}")"             "$DARK_THEME_ANY_MAX"
check_max "裸 Color(0x…) 数"        "$(count_matches 'Color\(0x' --exclude-dir=theme --exclude-dir=designsystem "${MAIN_SRC_DIRS[@]}")" "$BARE_COLOR_MAX"
check_max "硬编码字号数"            "$(count_matches 'fontSize *= *[0-9]+(\.[0-9]+)?\.sp' "${MAIN_SRC_DIRS[@]}")" "$HARDCODED_FONT_SIZE_MAX"
check_max "Toast.makeText 数"       "$(count_matches 'Toast\.makeText' "${MAIN_SRC_DIRS[@]}")"       "$TOAST_MAX"
check_max "file/ 内直调 execSu( 数"  "$(count_matches 'execSu\(' "${FILE_SRC_DIRS[@]}")"         "$EXECSU_IN_FILE_MAX"
check_min "@Test 用例数"            "$(count_matches '@Test' $TEST_ROOTS)"                 "$MIN_UNIT_TESTS"
check_min "测试类文件数"            "$(grep -rlE '@Test' --include='*.kt' $TEST_ROOTS 2>/dev/null | wc -l | tr -d ' ')" "$MIN_TEST_CLASSES"

# 安全守卫：测试源码里禁止调用递归删除/外部进程 API，也禁止字符串字面量里写绝对盘符路径。
# 这两条是 D 盘被删那次事故的直接防线：单测只许用假路径（File("/sandbox/...")）与 File.separator 拼接。
# 注意：不会误伤「把 rm -rf 当注入测试数据」的字符串 —— 只匹配真正的调用点。
DESTRUCTIVE_HITS=$(grep -rnE 'deleteRecursive[[:space:]]*\(|deleteRecursively[[:space:]]*\(|\.rmtree\(|Runtime\.getRuntime\(\)\.exec' --include='*.kt' $TEST_ROOTS 2>/dev/null | wc -l | tr -d ' ')
if [[ "$DESTRUCTIVE_HITS" -eq 0 ]]; then
  ok "测试源码无递归删除/进程执行调用"
else
  bad "测试源码出现递归删除/进程执行调用 $DESTRUCTIVE_HITS 处 —— 单测不许碰真实文件系统"
fi

DRIVE_HITS=$(grep -rnE '"[A-Za-z]:[\\/]' --include='*.kt' $TEST_ROOTS 2>/dev/null | wc -l | tr -d ' ')
if [[ "$DRIVE_HITS" -eq 0 ]]; then
  ok "测试源码无绝对盘符路径字面量"
else
  bad "测试源码出现绝对盘符路径 $DRIVE_HITS 处 —— 只许用假路径 / File.separator 拼接"
fi

# ── 汇总 ────────────────────────────────────────────────────────────────────
note
note "================ verify 结果 ================"
if [[ ${#FAILED[@]} -eq 0 ]]; then
  note "结论：PASS（阻断项 0，警告 ${#WARNED[@]}）"
  [[ ${#WARNED[@]} -gt 0 ]] && printf '  警告：%s\n' "${WARNED[@]}" | tee -a "$LOG"
  note "日志：$LOG"
  exit 0
else
  note "结论：FAIL（阻断项 ${#FAILED[@]}）"
  printf '  - %s\n' "${FAILED[@]}" | tee -a "$LOG"
  note "日志：$LOG"
  exit 1
fi
