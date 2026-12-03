package com.tencent.weishi.file

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/**
 * 统一文件变更事件总线
 *
 * - 所有文件操作（GUI 操作、终端命令、FileObserver）统一通过此总线分发变更通知
 * - 短时间内的多次变更通过 Flow.debounce() 合并为一次刷新
 * - UI 层收集 [events] 并触发局部刷新
 */
object FileChangeBus {

    /** 单个目录发生变更 */
    data class DirChangeEvent(val path: String)

    private val scope = MainScope()

    /**
     * 原始事件通道
     *
     * CONFLATED：只保留最新事件，中间事件被丢弃。
     * 对于目录刷新场景，只需知道"有变化"即可，无需保留每次变更。
     */
    private val rawChannel = Channel<DirChangeEvent>(Channel.CONFLATED)

    /**
     * 变更事件流
     *
     * 使用方式：
     * ```
     * FileChangeBus.events
     *     .debounce(250L)          // 250ms 内多次变更只发出最后一次
     *     .distinctUntilChanged()  // 相同路径不重复触发
     *     .collect { event -> refresh() }
     * ```
     */
    val events: Flow<DirChangeEvent> = rawChannel.receiveAsFlow()

    /**
     * 发送变更通知（线程安全，可从任意线程调用）
     */
    fun notifyChanged(path: String) {
        scope.launch(Dispatchers.Main) {
            rawChannel.trySend(DirChangeEvent(path))
        }
    }
}
