package com.tencent.weishi.file.search

import com.tencent.weishi.file.ListedItem

/**
 * 内存内过滤：纯函数，只按 [FileQuery] 裁剪列表。
 *
 * 不做 IO、不读设置、不排序、无副作用 —— 目录枚举（C++ / root）只负责「拿到所有条目」，
 * 名称过滤规则**只有这一处**（P3-B1：C++ 侧不再收到过滤串，两套规则合一）。
 */
fun filter(items: List<ListedItem>, query: FileQuery): List<ListedItem> {
    if (query.matchesAll) return items
    return items.filter { query.matches(it.displayName ?: it.file.name) }
}
