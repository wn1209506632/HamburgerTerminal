package com.tencent.weishi.file.nav

/**
 * 双栏路径导航管线（P3-B3）。
 *
 * ## 为什么要这个类
 * 改造前双栏有 16 个跳转点各写各的：`DualPaneViewModel.currentDir` / `jumpTo` /
 * `MtFilePane` 行点击 / 侧拉栏存储·书签 / 搜索·过滤结果 / 工具栏后退·前进·返回上级 /
 * `MainActivity.forceJumpTo`。其中 `jumpTo` 只管换路径、**不自增 refresh**，
 * 于是「进目录后列表还是旧内容」这类 bug 要靠调用方记得手动补一次 `refresh()`，
 * 漏一发就复发（审计已确认漏 3 处）。收敛成一个入口后，路径变更与刷新是同一个动作，
 * 结构上不可能再漏。
 *
 * ## 三个动作的语义（MT 手册 §3 明确区分）
 * - **后退 [goBack]**：回到「上一个访问过的路径」——历史栈出栈，与目录层级无关。
 * - **前进 [goForward]**：后退之后沿原路返回，历史栈的镜像方向。
 * - **返回上级 [goUp]**：回到**文件系统父目录**，落点由 `File.parentFile` 算出，
 *   **不读历史栈**（历史栈里可能是任何一次跳转留下的路径，跟父目录无关）。
 *
 * ## 线程与依赖
 * 纯 JVM：不碰 Android、不碰磁盘（可用性判断走注入的 [canOpen]，落盘状态由
 * [onPathChanged] 回调出去）。这样单测可以直接跑在 mockable android.jar 上。
 *
 * @param canOpen 目标路径是否可作为当前目录打开（生产实现包 `FileLister.canOpenDir`）
 * @param onPathChanged 路径真正变化（或同路径强制刷新）后的回调：pane + 新路径。
 *        调用方在这里更新 Compose 状态并触发列表刷新——这是**唯一**的刷新触发点。
 * @param historyLimit 每栏历史栈上限，超出丢最旧（默认 50）
 */
class FileNavigator(
    private val canOpen: (String) -> Boolean,
    private val onPathChanged: (pane: Int, path: String) -> Unit = { _, _ -> },
    private val historyLimit: Int = DEFAULT_HISTORY_LIMIT
) {

    init {
        require(historyLimit >= 1) { "historyLimit must be >= 1, was $historyLimit" }
    }

    /**
     * 每栏当前路径。**本类是双栏当前路径的唯一写者**：
     * 外部只能读 [currentPath]，写必须走 [seed] / [navigateTo] / [goUp] / [goBack] /
     * [goForward] / [resetTo] / [swapPanes]，杜绝旁路赋值。
     */
    private val currentDir = arrayOfNulls<String>(PANE_COUNT)

    /** 每栏「来路」栈：栈顶是上一个访问过的路径 */
    private val backStack = Array(PANE_COUNT) { ArrayDeque<String>() }

    /** 每栏「去路」栈：只由后退产生，任何新导航都会清空 */
    private val forwardStack = Array(PANE_COUNT) { ArrayDeque<String>() }

    // ── 读 ────────────────────────────────────────────────────────────────

    /** 该栏当前路径；null = 尚未落位（冷启动前） */
    fun currentPath(pane: Int): String? = currentDir[pane(pane)]

    fun canGoBack(pane: Int): Boolean = backStack[pane(pane)].isNotEmpty()

    fun canGoForward(pane: Int): Boolean = forwardStack[pane(pane)].isNotEmpty()

    /**
     * 能否返回上级。
     *
     * 只看文件系统结构（有没有父目录），**不做 canOpen 探测**：这个方法给按钮置灰用，
     * 会在每次重组时被读到；`canOpen` 生产实现可能触发一次 su 探测，不能挂在组合里。
     * 真正的可访问性由 [goUp] 内部再判一次，判不过就原地不动。
     */
    fun canGoUp(pane: Int): Boolean {
        val cur = currentDir[pane(pane)] ?: return false
        return parentOf(cur) != null
    }

    /** 历史深度（测试与调试用；生产中 UI 只问 [canGoBack]） */
    fun backDepth(pane: Int): Int = backStack[pane(pane)].size

    /** 前进栈深度（测试与调试用） */
    fun forwardDepth(pane: Int): Int = forwardStack[pane(pane)].size

    // ── 落位（冷启动，不记历史、不触发刷新）────────────────────────────────

    /**
     * 冷启动落位：只设初始目录，不产生历史、不回调刷新。
     * 首屏内容由 UI 自己的首次加载负责，这里回调只会让列表多扫一遍。
     */
    fun seed(pane: Int, path: String) {
        val p = pane(pane)
        currentDir[p] = normalize(path)
        backStack[p].clear()
        forwardStack[p].clear()
    }

    // ── 统一入口 ──────────────────────────────────────────────────────────

    /**
     * 导航到 [path]（所有跳转点的唯一入口）。
     *
     * - [pushHistory] = true：把当前路径压进后退栈、清空前进栈（用户主动跳转）。
     * - [pushHistory] = false：不动历史，只换路径（给「外部 Intent 重新定锚」这类场景留的口子；
     *   真正的清栈入口是 [resetTo]）。
     *
     * 目标与当前路径相同：**不压栈、不清前进栈**，但仍然回调刷新——这样「再点一次同一个书签」
     * 能刷新列表，而不会在历史里堆出一条「后退回到原地」的死记录。
     *
     * @return false = 目标不可打开，路径与历史都没动
     */
    fun navigateTo(pane: Int, path: String, pushHistory: Boolean = true): Boolean {
        val p = pane(pane)
        val target = normalize(path)
        if (target.isEmpty() || !canOpen(target)) return false

        val prev = currentDir[p]
        if (prev == target) {
            // 同路径：只刷新，不记历史（否则后退会变成「回到刚才同一个目录」的空动作）
            onPathChanged(p, target)
            return true
        }
        if (pushHistory && prev != null) {
            pushBack(p, prev)
            forwardStack[p].clear()
        }
        currentDir[p] = target
        onPathChanged(p, target)
        return true
    }

    /**
     * 返回上级：落点 = `File(current).parentFile`，**与历史栈无关**。
     *
     * 走 [navigateTo] 而不是自己改字段，因此同样会触发刷新。
     *
     * 为什么把「当前目录」也压进后退栈（而不是保持历史不动）：
     * 返回上级之后用户按「后退」，预期是回到**刚才离开的子目录**。若历史不动，
     * 栈顶就是「新父目录之前的那个目录」，大概率等于新目录本身，后退会变成一次
     * 看得见的空操作（列表闪一下、路径没变），这就是 MT 语义里最别扭的一种。
     * 压栈后：C --返回上级--> B，后退 -> C，前进 -> B，与浏览器的直觉一致。
     */
    fun goUp(pane: Int): Boolean {
        val p = pane(pane)
        val cur = currentDir[p] ?: return false
        val parent = parentOf(cur) ?: return false // 已在根目录：无操作
        return navigateTo(p, parent, pushHistory = true)
    }

    /**
     * 后退：历史栈出栈；把当前路径压进前进栈。
     * @return false = 没有历史可退（按钮本该已置灰）
     */
    fun goBack(pane: Int): Boolean {
        val p = pane(pane)
        val target = backStack[p].removeLastOrNull() ?: return false
        currentDir[p]?.let { pushForward(p, it) }
        currentDir[p] = target
        onPathChanged(p, target)
        return true
    }

    /**
     * 前进：[goBack] 的镜像。
     * @return false = 没有前进可走
     */
    fun goForward(pane: Int): Boolean {
        val p = pane(pane)
        val target = forwardStack[p].removeLastOrNull() ?: return false
        currentDir[p]?.let { pushBack(p, it) }
        currentDir[p] = target
        onPathChanged(p, target)
        return true
    }

    /**
     * 重新定锚：清空两栈后落到 [path]。
     * 给「外部 Intent 强跳」与「原目录已不可读、回落到默认根」用——
     * 这两种情况旧历史指向的路径对新上下文没有意义，留着只会让后退回到别处。
     *
     * @return false = 目标不可打开，状态不变
     */
    fun resetTo(pane: Int, path: String): Boolean {
        val p = pane(pane)
        val target = normalize(path)
        if (target.isEmpty() || !canOpen(target)) return false
        backStack[p].clear()
        forwardStack[p].clear()
        currentDir[p] = target
        onPathChanged(p, target)
        return true
    }

    /** 双栏对调：当前路径与两套历史一起换边，避免出现「路径换了但历史没换」的错位。 */
    fun swapPanes() {
        for (i in 0 until PANE_COUNT) {
            val j = (i + 1) % PANE_COUNT
            if (i > j) continue
            val cp = currentDir[i]; currentDir[i] = currentDir[j]; currentDir[j] = cp
            val cb = backStack[i]; backStack[i] = backStack[j]; backStack[j] = cb
            val cf = forwardStack[i]; forwardStack[i] = forwardStack[j]; forwardStack[j] = cf
        }
        // 两栏路径都变了，逐栏回调（pane 顺序固定，调用方按 pane 落状态）
        for (i in 0 until PANE_COUNT) {
            currentDir[i]?.let { onPathChanged(i, it) }
        }
    }

    // ── 内部 ──────────────────────────────────────────────────────────────

    private fun pushBack(pane: Int, path: String) {
        val stack = backStack[pane]
        stack.addLast(path)
        while (stack.size > historyLimit) stack.removeFirst()
    }

    private fun pushForward(pane: Int, path: String) {
        val stack = forwardStack[pane]
        stack.addLast(path)
        while (stack.size > historyLimit) stack.removeFirst()
    }

    private fun pane(index: Int): Int {
        require(index in 0 until PANE_COUNT) { "pane must be 0 or 1, was $index" }
        return index
    }

    /**
     * 只做字面归一（去空白、统一分隔符、去尾部分隔符），**不碰磁盘**：
     * `File(path).absolutePath` 会把相对路径按 JVM 工作目录解析，
     * 单测里的假路径就会被拼到 CI 机器上，绝对不行。
     *
     * 反斜杠一并转正斜杠：Android 上本来就是 `/`，但单测跑在 Windows JVM 上，
     * `File("/sandbox/a").parentFile.path` 会返回 `\sandbox\a`——用 File 算父目录
     * 会让「返回上级」在两个平台上落到不同的字符串上。
     */
    private fun normalize(path: String): String {
        var p = path.trim().replace('\\', '/')
        if (p.isEmpty()) return ""
        while (p.length > 1 && p.endsWith('/')) {
            p = p.dropLast(1)
        }
        return p
    }

    /**
     * 字面求父目录（不用 `File.parentFile`，理由见 [normalize]）。
     * `"/"` 与没有分隔符的相对名返回 null（= 无处可上）。
     */
    private fun parentOf(path: String): String? {
        val p = normalize(path)
        if (p.isEmpty() || p == "/") return null
        val idx = p.lastIndexOf('/')
        if (idx < 0) return null
        if (idx == 0) return "/"
        return p.substring(0, idx)
    }

    companion object {
        /** 双栏，固定两栏 */
        const val PANE_COUNT = 2

        /** 历史栈上限：50 条够回退到「半小时前的目录」，再多只是吃内存 */
        const val DEFAULT_HISTORY_LIMIT = 50
    }
}
