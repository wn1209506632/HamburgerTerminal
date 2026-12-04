#!/system/bin/sh
# 汉堡终端 · 脚本执行环境自检 v2
# 用法（任选）：
#   1) 在 App 里打开本文件 -> 执行（推荐，跑出来的是 App 的真实环境）
#   2) 终端里：sh /sdcard/ht_check.sh

echo "================ 汉堡终端环境自检 v2 ================"
echo "时间: $(date 2>/dev/null || echo unknown)"
echo

echo "--- 1. 当前身份 ---"
id 2>&1
echo "PATH: $PATH"
echo

echo "--- 2. root ---"
SU_PATH=$(command -v su 2>/dev/null)
if [ -n "$SU_PATH" ]; then
    echo "su 路径: $SU_PATH"
    R=$(su -c 'id' 2>&1)
    echo "su -c id -> $R"
    case "$R" in
        *uid=0*) echo "[PASS] root 可用" ;;
        *)       echo "[FAIL] su 执行了但没拿到 uid=0" ;;
    esac
else
    echo "[FAIL] PATH 里没有 su"
fi
echo

echo "--- 3. 内置 shell 运行时（App 私有）---"
FOUND=0
for p in \
  /data/data/com.tencent.weishi/files/termux/usr/bin/bash \
  /data/data/com.tencent.weishi/files/termux/usr/bin/busybox \
  /data/data/com.tencent.weishi/files/termux/usr/bin/sh
do
    if [ -x "$p" ]; then echo "[OK]   $p"; FOUND=$((FOUND+1)); else echo "[MISS] $p"; fi
done
if [ "$FOUND" -eq 0 ]; then
    echo "[提示] 运行时缺失：进一次终端会自动解压，或去 设置->重新解压内置 shell"
fi
echo

echo "--- 4. 系统工具 ---"
for c in sh bash busybox awk sed grep find curl wget unzip zip tar toybox; do
    p=$(command -v "$c" 2>/dev/null)
    if [ -n "$p" ]; then echo "[OK]   $c -> $p"; else echo "[MISS] $c"; fi
done
echo

echo "--- 5. SELinux ---"
getenforce 2>/dev/null || echo "(getenforce 不可用)"
echo

echo "--- 6. /data/adb（经 su 视角）---"
su -c '
if [ -d /data/adb ]; then
    echo "目录: $(ls -ldZ /data/adb 2>/dev/null)"
    if touch /data/adb/.ht_probe 2>/dev/null && rm -f /data/adb/.ht_probe; then
        echo "[PASS] root 可写 /data/adb"
    else
        echo "[FAIL] root 写不了 /data/adb"
    fi
else
    echo "[无] /data/adb 不存在（非 root 设备正常）"
fi
' 2>&1
echo

echo "--- 7. root 框架痕迹（经 su）---"
su -c 'for p in /data/adb/ksu /data/adb/magisk /data/adb/ap /data/adb/modules; do
    [ -e "$p" ] && echo "[存在] $p" || echo "[无]   $p"
done' 2>&1
echo

echo "--- 8. 退出码透传测试 ---"
echo -n "su -c 'exit 0'    -> rc="; su -c 'exit 0' 2>/dev/null; echo $?
echo -n "su -c 'exit 255'  -> rc="; su -c 'exit 255' 2>/dev/null; echo $?
echo -n "sh -c 'exit 255'  -> rc="; sh -c 'exit 255' 2>/dev/null; echo $?
echo -n "echo hi           -> "; su -c 'echo hi' 2>&1; echo "  rc=$?"
echo

echo "--- 9. /data/adb 下的 .sh（经 su）---"
su -c 'ls -laZ /data/adb/achao/*.sh 2>/dev/null | head -20' 2>&1
echo
echo "--- 每个脚本首行（shebang）---"
su -c 'for f in /data/adb/achao/*.sh; do
    [ -e "$f" ] || continue
    echo "== $f"
    ls -l "$f" | awk "{print \"   mode=\"\$1\" owner=\"\$3\" size=\"\$5}"
    echo -n "   shebang: "; head -1 "$f" 2>/dev/null | tr -d "\r"
    echo
done' 2>&1
echo

echo "--- 10. 完整执行链模拟（内置 bash 跑一个最小脚本）---"
BASH=/data/data/com.tencent.weishi/files/termux/usr/bin/bash
if [ -x "$BASH" ]; then
    TMP=/data/local/tmp/ht_exec_probe.sh
    printf '#!/system/bin/sh\necho PROBE_OK\n' > "$TMP" 2>/dev/null
    chmod 755 "$TMP" 2>/dev/null
    echo -n "内置 bash 直接跑: "; "$BASH" "$TMP" 2>&1; echo "  rc=$?"
    echo -n "su + 内置 bash:   "; su -c "$BASH $TMP" 2>&1; echo "  rc=$?"
    rm -f "$TMP"
else
    echo "[跳过] 内置 bash 不在"
fi
echo

echo "================ 自检结束 ================"
echo "把上面整段输出发回来（包括所有 [FAIL]/[MISS] 行）"
