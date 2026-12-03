package com.tencent.weishi.file

import android.content.Context
import android.widget.Toast
import com.tencent.weishi.core.res.R

/**
 * 错误提示：主行必须是可操作信息（路径 / 权限 / 下一步），趣味副句只追加在第二行。
 *
 * 为什么不用单行 Toast 拼死一句：把「门锁着，钥匙不在你手上」顶掉
 * 「需要所有文件访问权限，去设置里授权」，用户就只剩情绪没有下一步。
 * Toast 没有富文本，第二行就是「次要」的极限。
 */
internal fun toastErrorWithSub(context: Context, main: CharSequence, subRes: Int) {
    Toast.makeText(context, "$main\n${context.getString(subRes)}", Toast.LENGTH_LONG).show()
}
