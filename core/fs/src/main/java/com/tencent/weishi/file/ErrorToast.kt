package com.tencent.weishi.file

import android.content.Context
import com.tencent.weishi.core.res.R
import com.tencent.weishi.file.ui.FeedbackBus
import com.tencent.weishi.file.ui.FeedbackKind
import java.io.File

/**
 * 错误提示：主行必须是可操作信息（路径 / 权限 / 下一步），趣味副句只追加在第二行。
 *
 * 为什么不用单行提示拼死一句：把「门锁着，钥匙不在你手上」顶掉
 * 「需要所有文件访问权限，去设置里授权」，用户就只剩情绪没有下一步。
 *
 * B8 起走统一反馈层：两行文本原样进 ERROR Snackbar（6s、带「复制」、可长按复制全文），
 * 不再是转瞬即逝的 Toast —— 权限类错误恰恰是用户要拿去搜/发给别人的那种文本。
 */
internal fun toastErrorWithSub(context: Context, main: CharSequence, subRes: Int) {
    FeedbackBus.post(context, "$main\n${context.getString(subRes)}", FeedbackKind.ERROR)
}

// ─────────────────────────── 只读分区文案映射 ───────────────────────────

/**
 * 只读文件系统失败的判据（全部小写后 contains）：
 * - `erofs`：erofs 镜像（`/system`、`/vendor`）与部分 busybox 输出会直接带这个字；
 * - `read-only`：libcore `IOException("Read-only file system")` 与 toybox
 *   `touch: /system/x: Read-only file system` 都是这个写法，也覆盖 `EROFS` 之外的只读挂载。
 */
private val READ_ONLY_MARKERS = arrayOf("erofs", "read-only")

private fun looksReadOnly(raw: String?): Boolean {
    val text = raw?.lowercase() ?: return false
    return READ_ONLY_MARKERS.any { text.contains(it) }
}

private const val PROC_MOUNTS = "/proc/mounts"

/** `/proc/mounts` 里的挂载点把空格等字符写成八进制转义（`\040` = 空格）。 */
private fun unescapeMountPath(raw: String): String = raw
    .replace("\\040", " ")
    .replace("\\011", "\t")
    .replace("\\012", "\n")
    .replace("\\134", "\\")

/**
 * 目标所在文件系统类型（erofs / ext4 / f2fs / vfat，够写失败文案用）。
 *
 * 读 `/proc/mounts` 做「最长挂载点前缀匹配」：app 进程可读、一次小文件 IO、**不起 su 子进程**。
 * 为什么不用 `Os.statfs()`：它在公开 SDK 里不存在（android.jar 只有 `statvfs`，且没有 f_type），
 * 编译期就过不去；`/proc/mounts` 是纯 Java 且免权限的等价信息源。
 */
private fun fsTypeLabel(path: String): String? {
    val target = File(path).absolutePath
    var bestMount = ""
    var bestType: String? = null
    try {
        File(PROC_MOUNTS).useLines { lines ->
            for (line in lines) {
                val parts = line.split(' ')
                if (parts.size < 3) continue
                val mount = unescapeMountPath(parts[1])
                val under = target == mount ||
                    target.startsWith(if (mount.endsWith('/')) mount else "$mount/")
                if (under && mount.length >= bestMount.length) {
                    bestMount = mount
                    bestType = parts[2]
                }
            }
        }
    } catch (_: Exception) {
        return null
    }
    return bestType
}

/**
 * 写入失败的文案映射：只读分区翻成「该分区只读（erofs），无法写入：<path>」。
 *
 * 返回 **null** 表示这次失败与只读无关（权限 / 空间 / 其它），调用方继续用自己的兜底串；
 * 这里只负责把「只读」这一种**可行动**原因翻译成人话，不抢各调用点自己的兜底语义。
 *
 * @param path 写入目标（文件或目录的绝对路径），原样进文案，方便用户直接复制去搜。
 * @param raw 底层失败原因：Java 异常 message 或 su 的 stderr，可为 null
 *            （例如 [RootAwareFileOps.mkdir] 只返回 Boolean，此时靠 erofs 判定兜住）。
 */
internal fun readOnlyWriteMessage(context: Context, path: String, raw: String?): String? {
    val fsType = fsTypeLabel(path)
    // erofs 天生只读：目标落在 erofs 上，写失败必然是它，不需要等 errno 文本
    if (!looksReadOnly(raw) && fsType != "erofs") return null
    return if (fsType != null) {
        context.getString(R.string.error_readonly_fs, fsType, path)
    } else {
        context.getString(R.string.error_readonly_fs_unknown, path)
    }
}
