package com.tencent.weishi.file

import android.content.Context
import com.tencent.weishi.core.res.R
import com.tencent.weishi.file.ui.FeedbackBus
import com.tencent.weishi.file.ui.FeedbackKind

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
