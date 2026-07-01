package com.tencent.weishi.file

import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.tencent.weishi.prefs.AppSettings
import java.io.File
import java.util.ArrayDeque

/**
 * 双栏路径、浏览器式前进/后退栈、选中项与跨栏传输。
 */
class DualPaneViewModel : ViewModel() {

    var activePane by mutableIntStateOf(0)
        private set
    
    // 标记是否有外部Intent，用于禁用主页设置
    var hasExternalIntent by mutableStateOf(false)
        private set
    
    // 刷新触发器 - 用于强制刷新文件列表
    var refreshTrigger by mutableIntStateOf(0)
        private set

    var leftDir by mutableStateOf(defaultRoot())
        private set

    var rightDir by mutableStateOf(defaultRoot())
        private set

    private val leftBack = ArrayDeque<File>()
    private val leftForward = ArrayDeque<File>()
    private val rightBack = ArrayDeque<File>()
    private val rightForward = ArrayDeque<File>()

    private var appliedSavedHomeOnLaunch = false

    var leftSelection by mutableStateOf<Set<File>>(emptySet())
        private set

    var rightSelection by mutableStateOf<Set<File>>(emptySet())
        private set

    fun selectPane(index: Int) {
        activePane = index.coerceIn(0, 1)
    }

    fun navigatePane(pane: Int, dir: File) {
        if (!FileLister.canOpenDir(dir)) return
        when (pane) {
            0 -> {
                leftForward.clear()
                leftBack.addLast(leftDir)
                leftDir = dir
                leftSelection = emptySet()
            }
            1 -> {
                rightForward.clear()
                rightBack.addLast(rightDir)
                rightDir = dir
                rightSelection = emptySet()
            }
        }
    }
    
    /**
     * 强制跳转到目录（不检查权限，用于外部 Intent）
     */
    fun forceJumpTo(pane: Int, dir: File) {
        when (pane) {
            0 -> {
                leftDir = dir
                leftBack.clear()
                leftForward.clear()
                leftSelection = emptySet()
            }
            1 -> {
                rightDir = dir
                rightBack.clear()
                rightForward.clear()
                rightSelection = emptySet()
            }
        }
        refreshTrigger++
    }

    fun goBack(pane: Int) {
        when (pane) {
            0 -> {
                if (leftBack.isEmpty()) return
                leftForward.addLast(leftDir)
                leftDir = leftBack.removeLast()
                leftSelection = emptySet()
            }
            1 -> {
                if (rightBack.isEmpty()) return
                rightForward.addLast(rightDir)
                rightDir = rightBack.removeLast()
                rightSelection = emptySet()
            }
        }
    }

    fun goForward(pane: Int) {
        when (pane) {
            0 -> {
                if (leftForward.isEmpty()) return
                leftBack.addLast(leftDir)
                leftDir = leftForward.removeLast()
                leftSelection = emptySet()
            }
            1 -> {
                if (rightForward.isEmpty()) return
                rightBack.addLast(rightDir)
                rightDir = rightForward.removeLast()
                rightSelection = emptySet()
            }
        }
    }

    fun jumpTo(pane: Int, dir: File) {
        if (!FileLister.canOpenDir(dir)) return
        when (pane) {
            0 -> {
                leftDir = dir
                leftBack.clear()
                leftForward.clear()
                leftSelection = emptySet()
            }
            1 -> {
                rightDir = dir
                rightBack.clear()
                rightForward.clear()
                rightSelection = emptySet()
            }
        }
    }
    
    /**
     * 标记有外部Intent，用于禁用主页设置
     */
    fun markExternalIntent() {
        hasExternalIntent = true
        appliedSavedHomeOnLaunch = true // 同时标记已应用，防止后续应用
    }

    fun goUp(pane: Int) {
        val cur = currentDir(pane)
        val parent = cur.parentFile ?: return
        if (!FileLister.canOpenDir(parent)) return
        navigatePane(pane, parent)
    }

    fun refreshRootsIfNeeded() {
        val root = defaultRoot()
        if (!FileLister.canOpenDir(leftDir)) {
            leftDir = root
            leftBack.clear()
            leftForward.clear()
        }
        if (!FileLister.canOpenDir(rightDir)) {
            rightDir = root
            rightBack.clear()
            rightForward.clear()
        }
    }

    /**
     * 冷启动或首次进入文件页时应用「左/右栏首页」偏好（各栏独立）。
     */
    fun applySavedHomeOnLaunch(settings: AppSettings) {
        if (appliedSavedHomeOnLaunch) return
        appliedSavedHomeOnLaunch = true
        settings.homeLeftPath?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
            val f = File(path)
            if (FileLister.canOpenDir(f)) jumpTo(0, f)
        }
        settings.homeRightPath?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
            val f = File(path)
            if (FileLister.canOpenDir(f)) jumpTo(1, f)
        }
    }

    /** 将指定栏跳转到已保存的首页；未设置或不可读时返回 false。 */
    fun goHomeForPane(settings: AppSettings, pane: Int): Boolean {
        val path = (if (pane == 0) settings.homeLeftPath else settings.homeRightPath)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return false
        val f = File(path)
        if (!FileLister.canOpenDir(f)) return false
        jumpTo(pane, f)
        return true
    }

    fun toggleSelect(pane: Int, file: File) {
        when (pane) {
            0 -> {
                leftSelection = if (leftSelection.contains(file)) {
                    leftSelection - file
                } else {
                    leftSelection + file
                }
            }
            1 -> {
                rightSelection = if (rightSelection.contains(file)) {
                    rightSelection - file
                } else {
                    rightSelection + file
                }
            }
        }
    }

    fun clearSelection(pane: Int) {
        when (pane) {
            0 -> leftSelection = emptySet()
            1 -> rightSelection = emptySet()
        }
    }

    fun selectAll(pane: Int, files: List<File>) {
        when (pane) {
            0 -> leftSelection = files.toSet()
            1 -> rightSelection = files.toSet()
        }
    }

    fun selectAllItems(pane: Int, items: List<ListedItem>) {
        selectAll(pane, items.map { it.file })
    }

    /**
     * 按列表索引闭区间选中（用于左滑划选）；[..] 与 [displayedItems] 顺序一致（含「..」）。
     */
    fun selectIndexRangeInclusive(pane: Int, displayedItems: List<ListedItem>, fromIndex: Int, toIndex: Int) {
        if (displayedItems.isEmpty()) return
        val a = fromIndex.coerceIn(displayedItems.indices)
        val b = toIndex.coerceIn(displayedItems.indices)
        val lo = minOf(a, b)
        val hi = maxOf(a, b)
        val files = displayedItems.subList(lo, hi + 1).map { it.file }.toSet()
        when (pane) {
            0 -> leftSelection = files
            1 -> rightSelection = files
        }
    }

    fun swapPanes() {
        val t = leftDir
        leftDir = rightDir
        rightDir = t
        val eb = ArrayDeque(leftBack)
        leftBack.clear()
        leftBack.addAll(rightBack)
        rightBack.clear()
        rightBack.addAll(eb)
        val ef = ArrayDeque(leftForward)
        leftForward.clear()
        leftForward.addAll(rightForward)
        rightForward.clear()
        rightForward.addAll(ef)
        val es = leftSelection
        leftSelection = rightSelection
        rightSelection = es
    }

    /**
     * 将当前焦点栏已选条目复制/移动到另一栏当前目录。
     */
    fun transferSelectionToOtherPane(copy: Boolean): Boolean {
        val from = activePane
        val to = if (from == 0) 1 else 0
        val files = selection(from).toList()
        if (files.isEmpty()) return false
        val dst = currentDir(to)
        var allSuccess = true
        for (f in files) {
            val success = if (copy) {
                RootAwareFileOps.copyRecursive(f, dst)
            } else {
                RootAwareFileOps.moveRecursive(f, dst)
            }
            if (!success) {
                allSuccess = false
            }
        }
        if (!copy && allSuccess) {
            clearSelection(from)
        }
        return allSuccess
    }

    fun currentDir(pane: Int): File = if (pane == 0) leftDir else rightDir

    fun selection(pane: Int): Set<File> = if (pane == 0) leftSelection else rightSelection

    fun canGoBack(pane: Int): Boolean =
        if (pane == 0) leftBack.isNotEmpty() else rightBack.isNotEmpty()

    fun canGoForward(pane: Int): Boolean =
        if (pane == 0) leftForward.isNotEmpty() else rightForward.isNotEmpty()

    companion object {
        fun defaultRoot(): File {
            val ext = Environment.getExternalStorageDirectory()
            return when {
                ext != null && ext.exists() && ext.canRead() -> ext
                else -> File("/")
            }
        }
    }
}
