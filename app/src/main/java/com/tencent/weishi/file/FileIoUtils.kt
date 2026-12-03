package com.tencent.weishi.file

import com.tencent.weishi.core.common.AppLog
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object FileIoUtils {

    private const val TAG = "FileIoUtils"

    /**
     * 递归遍历的最大层数。
     *
     * 为什么需要：递归已经改成显式栈，本身不会再 StackOverflow；但 Android 上目录树仍然可能
     * 「看起来无限深」——例如 bind mount 成环、或用户手工造的超深目录。超过这个深度直接判失败，
     * 比让一次复制/删除跑几十分钟、把存储写满要好。512 层远超正常目录树（一般不超过 30 层）。
     */
    private const val MAX_RECURSION_DEPTH = 512

    /**
     * 复制/移动被拒绝：目标是源自身、是源的子目录，或递归超过最大深度。
     *
     * 为什么是抛异常而不是 return false：RootAwareFileOps.copyRecursive 在拿到 false 之后会
     * 回退到 `su cp -a <src> <dst>/`，而 su cp 对「复制到自己子目录」同样会无限递归，
     * 等于绕过本文件的保护。抛异常让上层的 catch(Exception) 直接返回失败，绝不回退 root 分支。
     */
    class CopyRejectedException(message: String) : Exception(message)

    private val sizeUnits = arrayOf("B", "KB", "MB", "GB", "TB")
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    private val mtListTimeFormat = SimpleDateFormat("yy-MM-dd HH:mm", Locale.getDefault())

    /**
     * 目录优先、不区分大小写按名称排序。
     */
    fun listSorted(dir: File): List<File> {
        val list = dir.listFiles() ?: return emptyList()
        return list.sortedWith(
            compareBy<File> { !it.isDirectory }
                .thenBy { it.name.lowercase(Locale.getDefault()) }
        )
    }

    fun formatSize(length: Long): String {
        if (length <= 0) return if (length == 0L) "0 B" else ""
        var value = length.toDouble()
        var unit = 0
        while (value >= 1024 && unit < sizeUnits.lastIndex) {
            value /= 1024
            unit++
        }
        return if (unit == 0) "${length.toInt()} ${sizeUnits[unit]}"
        else String.format(Locale.getDefault(), "%.2f %s", value, sizeUnits[unit])
    }

    /** 列表用：MB 及以上保留两位小数，如 213.14 MB */
    fun formatListSize(bytes: Long, isDirectory: Boolean): String {
        if (isDirectory) return ""
        if (bytes <= 0L) return if (bytes == 0L) "0 B" else ""
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < sizeUnits.lastIndex) {
            value /= 1024
            unit++
        }
        return if (unit == 0) "${bytes} B"
        else String.format(Locale.getDefault(), "%.2f %s", value, sizeUnits[unit])
    }

    fun formatDisplayTime(epochMs: Long): String {
        if (epochMs <= 0L) return "--"
        return mtListTimeFormat.format(Date(epochMs))
    }

    fun formatTime(file: File): String {
        val t = if (file.isFile) file.lastModified() else file.lastModified()
        return timeFormat.format(Date(t))
    }

    // ─────────────────────── 软链 / 路径工具 ───────────────────────

    /**
     * 是否符号链接。
     *
     * 必须用 [Files.isSymbolicLink]（NOFOLLOW 语义）：[File.isDirectory] / [File.isFile] /
     * [File.exists] 都会**跟随**软链，拿它们做递归判断会把链接指向的整棵外部目录当成自己的子目录。
     * Files.isSymbolicLink 不抛异常，路径不存在时返回 false。
     */
    private fun isSymlink(file: File): Boolean {
        return try {
            Files.isSymbolicLink(file.toPath())
        } catch (_: Exception) {
            false
        }
    }

    /** 不跟随软链地判断路径是否存在（断链也算存在：链接本身还在） */
    private fun existsNoFollow(file: File): Boolean {
        return try {
            Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            file.exists()
        }
    }

    /** canonicalPath 解析失败时退化为绝对路径，保证比较过程不抛异常 */
    private fun canonicalOf(file: File): String {
        return try {
            file.canonicalPath
        } catch (_: Exception) {
            file.absolutePath
        }
    }

    /**
     * 校验「复制/移动」的目标是否合法。返回 null 表示允许，否则返回可直接展示给用户的拒绝原因。
     *
     * 三个必须同时满足的判定：
     * 1) 目标路径 == 源路径：在同一个目录里再复制一份给它自己。旧实现会先 FileInputStream(src)
     *    再 FileOutputStream(src)，输出流一打开就把源文件截断成 0 字节 → 源文件当场丢数据。
     * 2) 目标父目录 == 源目录，或位于源目录之内：递归复制时新写出的内容会被再次当成源继续复制，
     *    /sdcard/Download 复制到 /sdcard/Download/sub 会无限嵌套，直到 StackOverflowError
     *    （Error 不是 Exception，上层 catch(Exception) 抓不住，直接崩进程）。
     * 3) 比较必须带分隔符边界：/a/b 与 /a/bc 是两个不同目录，裸 startsWith 会误判成子目录。
     */
    fun checkCopyTarget(src: File, dstParent: File): String? {
        val srcCanon = canonicalOf(src)
        val dstCanon = canonicalOf(dstParent)
        val targetCanon = canonicalOf(File(dstParent, src.name))

        if (targetCanon == srcCanon) {
            return "源与目标是同一路径，已跳过：$srcCanon"
        }
        // 根目录本身就是所有路径的祖先，用 "/" 作前缀；否则必须补分隔符再比较
        val srcPrefix = if (srcCanon == File.separator) File.separator else srcCanon + File.separator
        if (dstCanon == srcCanon || dstCanon.startsWith(srcPrefix)) {
            return "不能把「${src.name}」复制或移动到它自己的子目录里：$dstCanon"
        }
        return null
    }

    // ─────────────────────── 复制 ───────────────────────

    /**
     * 递归复制文件或目录。
     *
     * 语义约定：
     * - 软链只复制链接本身，绝不跟随（见 [copySymlink]）
     * - 显式栈 + visited 集合，防深目录爆栈、防软链/挂载成环
     * - 目标是源自身或源的后代 → 抛 [CopyRejectedException]，一个字节都不写
     */
    fun copyRecursive(src: File, dstParent: File): Boolean {
        val rejectReason = checkCopyTarget(src, dstParent)
        if (rejectReason != null) {
            AppLog.e(TAG, "copyRecursive rejected: $rejectReason")
            throw CopyRejectedException(rejectReason)
        }

        val target = File(dstParent, src.name)
        val visited = HashSet<String>()
        // 显式栈：深层目录 + 软链环用递归会 StackOverflowError，而它是 Error 不是 Exception，
        // 上层 catch(Exception) 抓不住，会直接把进程带崩（不是「操作失败」这么简单）。
        val stack = ArrayDeque<Triple<File, File, Int>>()
        stack.addLast(Triple(src, target, 0))
        var ok = true

        while (stack.isNotEmpty()) {
            val (s, d, depth) = stack.removeLast()

            if (depth > MAX_RECURSION_DEPTH) {
                AppLog.e(TAG, "copyRecursive aborted: depth > $MAX_RECURSION_DEPTH at ${s.absolutePath}")
                throw CopyRejectedException("目录层级超过 $MAX_RECURSION_DEPTH 层，已中止复制：${s.absolutePath}")
            }

            // 软链先判、先处理：不能落到下面的 isDirectory 分支（那样就跟随了）
            if (isSymlink(s)) {
                if (!copySymlink(s, d)) ok = false
                continue
            }

            if (s.isDirectory) {
                // 环检测：同一个真实目录只展开一次。canonicalPath 已解析掉 ".." 与软链，
                // 所以「/a/link -> /a」这种环能在这里拦住；无软链的树 visited 永远不会命中。
                val key = canonicalOf(s)
                if (!visited.add(key)) {
                    AppLog.w(TAG, "copyRecursive skip already-visited dir: $key")
                    continue
                }
                if (!d.exists() && !d.mkdirs() && !d.isDirectory) {
                    AppLog.w(TAG, "copyRecursive cannot create dir: ${d.absolutePath}")
                    ok = false
                    continue
                }
                val children = s.listFiles()
                if (children == null) {
                    // 读不到子项（权限/IO）：整个复制判定失败，交给上层决定是否走 root 回退
                    AppLog.w(TAG, "copyRecursive cannot list dir: ${s.absolutePath}")
                    ok = false
                    continue
                }
                for (child in children) {
                    stack.addLast(Triple(child, File(d, child.name), depth + 1))
                }
            } else {
                if (!copyFile(s, d)) ok = false
            }
        }
        return ok
    }

    private fun copyFile(s: File, d: File): Boolean {
        return try {
            val parent = d.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                AppLog.w(TAG, "copyFile cannot create parent: ${parent.absolutePath}")
                return false
            }
            FileInputStream(s).use { input ->
                FileOutputStream(d).use { output ->
                    input.copyTo(output)
                }
            }
            true
        } catch (e: Exception) {
            AppLog.w(TAG, "copyFile failed: ${s.absolutePath} -> ${d.absolutePath}", e)
            false
        }
    }

    /**
     * 复制软链：优先重建链接本身，绝不解引用。
     *
     * 为什么必须 NOFOLLOW：
     * - 解引用会把链接指向的整棵树搬进目标（可能拖进 /data、/proc、/sys 这类外部区域）；
     * - 链接成环时解引用会无限展开，直到写满存储；
     * - 用户看到的目录结构也会变（链接被替换成真实目录）。
     *
     * 但 emulated storage（/sdcard，FUSE/sdcardfs）不支持创建 symlink，会返回 EPERM。
     * 这时若链接目标是普通文件，就退化为复制文件内容（安全，不展开目录）；
     * 若目标是目录，则跳过并记日志——宁可少一个链接，也不把整棵外部目录拖进来。
     * 这里返回 true（跳过不算失败）：返回 false 会让 RootAwareFileOps 回退到 `su cp -a`，
     * 而 su cp 会把目录重新展开，等于把刚挡掉的风险又放回来。
     */
    private fun copySymlink(s: File, d: File): Boolean {
        val linkTarget: String? = try {
            Files.readSymbolicLink(s.toPath()).toString()
        } catch (e: Exception) {
            AppLog.w(TAG, "readSymbolicLink failed: ${s.absolutePath}", e)
            null
        }

        if (linkTarget != null) {
            try {
                // 先清掉同名旧文件/旧链接，否则 createSymbolicLink 会因 EEXIST 失败
                if (existsNoFollow(d)) d.delete()
                Files.createSymbolicLink(d.toPath(), Paths.get(linkTarget))
                return true
            } catch (e: Exception) {
                AppLog.w(TAG, "createSymbolicLink failed (fs may not support links): ${d.absolutePath}", e)
            }
        }

        // 回退：只有「链接指向普通文件」才复制内容；指向目录一律跳过
        return try {
            if (Files.isDirectory(s.toPath())) {
                AppLog.w(TAG, "skip symlink to directory (cannot recreate link here): ${s.absolutePath}")
                true
            } else {
                copyFile(s, d)
            }
        } catch (e: Exception) {
            AppLog.w(TAG, "copy symlink fallback failed: ${s.absolutePath}", e)
            true
        }
    }

    // ─────────────────────── 删除 ───────────────────────

    /**
     * 递归删除。
     *
     * 关键语义：
     * - 软链只删链接自身，绝不跟随。旧实现用 File.isDirectory 判断，而它会跟随软链：
     *   删掉一个指向目录的软链，实际清空的是链接指向的那个目录；链接成环时还会无限递归。
     * - 显式栈 + visited，防爆栈、防环
     * - 目录在子项全部处理完之后才删（后序遍历），否则 listFiles 会拿不到子项
     */
    fun deleteRecursive(file: File): Boolean {
        val rootPath = canonicalOf(file)
        // 根目录永不删除：File("/").delete() 本身删不掉，但 "/" 之下的递归会把整机文件清空。
        // 三个条件缺一不可：
        // - rootPath == File.separator       → Android/Linux 的 "/"
        // - File(rootPath).parentFile == null → 任何平台的「无父目录」路径。Windows 上
        //   new File("/") 会被解析成「当前盘根目录」（如 D:\），只比较 "/" 是挡不住的
        // - rootPath.isEmpty()               → 空路径
        if (rootPath.isEmpty() || rootPath == File.separator || File(rootPath).parentFile == null) {
            AppLog.e(TAG, "deleteRecursive refused: root path '$rootPath'")
            return false
        }

        val visited = HashSet<String>()
        val stack = ArrayDeque<Pair<File, Int>>()
        val dirsToDelete = ArrayList<File>()
        stack.addLast(file to 0)
        var ok = true

        while (stack.isNotEmpty()) {
            val (cur, depth) = stack.removeLast()

            if (depth > MAX_RECURSION_DEPTH) {
                AppLog.e(TAG, "deleteRecursive aborted: depth > $MAX_RECURSION_DEPTH at ${cur.absolutePath}")
                return false
            }

            // 软链先处理：只 unlink 链接自身，绝不进入 isDirectory 分支
            if (isSymlink(cur)) {
                if (!cur.delete() && existsNoFollow(cur)) {
                    AppLog.w(TAG, "delete symlink failed: ${cur.absolutePath}")
                    ok = false
                }
                continue
            }

            val key = canonicalOf(cur)
            if (!visited.add(key)) continue // 环 / 重复路径，已经处理过

            if (cur.isDirectory) {
                val children = cur.listFiles()
                if (children == null) {
                    // 读不到子项就不删这个目录：否则会留下「目录被删、内容还在」的半残状态
                    AppLog.w(TAG, "deleteRecursive cannot list dir: ${cur.absolutePath}")
                    ok = false
                    continue
                }
                dirsToDelete.add(cur)
                for (child in children) {
                    stack.addLast(child to depth + 1)
                }
            } else {
                if (!cur.delete()) {
                    AppLog.w(TAG, "delete file failed: ${cur.absolutePath}")
                    ok = false
                }
            }
        }

        // 后序删除：dirsToDelete 是「父在前、子在后」的前序，倒序即「子先父后」
        for (i in dirsToDelete.indices.reversed()) {
            val dir = dirsToDelete[i]
            if (!dir.delete() && dir.exists()) {
                AppLog.w(TAG, "delete dir failed: ${dir.absolutePath}")
                ok = false
            }
        }
        return ok
    }

    /**
     * 剪切：复制到目标后删除源（同源分区上仍为复制+删除）。
     */
    fun moveRecursive(src: File, dstParent: File): Boolean {
        val ok = copyRecursive(src, dstParent)
        if (!ok) return false
        return deleteRecursive(src)
    }
}
