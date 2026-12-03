package com.tencent.weishi.file.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import android.util.Log
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tencent.weishi.core.res.R
import com.tencent.weishi.designsystem.appColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/**
 * P3-B8 统一反馈层：Toast → Snackbar。
 *
 * 为什么换：Toast 一闪而过（LENGTH_SHORT 2s），错误信息（路径 / 权限 / 失败原因）
 * 用户还没看完就没了，更别说复制；Snackbar 贴在底栏之上、可长按、可带动作按钮。
 *
 * 三种语义：
 * - [FeedbackKind.INFO]    过程信息（「正在删除 N 项」），3s，无动作
 * - [FeedbackKind.SUCCESS] 操作结果（复制/移动/删除/压缩/解压/重命名完成），3s，无动作
 * - [FeedbackKind.ERROR]   失败/权限/不存在/root 类，6s，带「复制」按钮，**长按整条复制全文**
 *
 * 两个入口（同一个宿主，两条通路）：
 * 1. Composable 里：[LocalFeedback].current.show(...) —— 组合内首选
 * 2. 只拿得到 Context 的工具函数（IntentOpen / ErrorToast）：[FeedbackBus].post(...)
 *    —— 宿主挂载时由 [FeedbackHost] 收流后展示；没有宿主时事件直接丢弃（不留存，避免下次进页面弹旧错误）
 */

/** 反馈语义。超时集中在枚举里，避免各调用点各写一个 magic number。 */
enum class FeedbackKind(val timeoutMillis: Long) {
    INFO(3_000L),
    SUCCESS(3_000L),
    ERROR(6_000L),
}

/** 一次反馈的最小数据单元（总线用）。 */
data class FeedbackMessage(val text: String, val kind: FeedbackKind)

/**
 * Snackbar 的视觉参数。
 *
 * 自定义 [SnackbarVisuals] 是为了把 [FeedbackKind] 带进渲染层：
 * Material3 的 SnackbarData 只认 message/actionLabel，没有「错误」这个概念，
 * 我们要按 kind 决定底色、是否可长按、超时多久。
 *
 * duration 给 Indefinite：3s/6s 不是 M3 的 Short(4s)/Long(10s)，自己定时更准，
 * 也免得「错误 6s」被系统四舍五入成 10s。
 */
private class FeedbackVisuals(
    override val message: String,
    val kind: FeedbackKind,
) : SnackbarVisuals {
    override val actionLabel: String? = null
    override val withDismissAction: Boolean = false
    override val duration: SnackbarDuration = SnackbarDuration.Indefinite
}

/**
 * 宿主状态：持有 [SnackbarHostState]，并保证「同时只有一条」。
 *
 * 连续两次操作时先 cancel 旧的再 show 新的（cancelAndJoin 等旧协程的 finally 把
 * currentSnackbarData 清掉，否则新的一条会被旧的清理动作顺手抹掉 —— 这是 M3
 * showSnackbar 的 mutex + suspendCancellableCoroutine 实现决定的）。
 */
@Stable
class FeedbackHostState {
    internal val snackbarHostState = SnackbarHostState()
    private var job: Job? = null

    /** 立刻用新消息替换当前消息。scope 一般是页面的 rememberCoroutineScope。 */
    fun show(scope: CoroutineScope, message: String, kind: FeedbackKind = FeedbackKind.INFO) {
        if (message.isBlank()) return
        val previous = job
        job = scope.launch {
            previous?.cancelAndJoin()
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(FeedbackVisuals(message = message, kind = kind))
        }
    }
}

/** 反馈出口。Composable 通过 [LocalFeedback] 拿到的就是它。 */
interface Feedback {
    fun show(message: String, kind: FeedbackKind = FeedbackKind.INFO)
    fun show(@StringRes resId: Int, kind: FeedbackKind = FeedbackKind.INFO, vararg formatArgs: Any)

    fun info(message: String) = show(message, FeedbackKind.INFO)
    fun success(message: String) = show(message, FeedbackKind.SUCCESS)
    fun error(message: String) = show(message, FeedbackKind.ERROR)

    fun info(@StringRes resId: Int, vararg formatArgs: Any) = show(resId, FeedbackKind.INFO, *formatArgs)
    fun success(@StringRes resId: Int, vararg formatArgs: Any) = show(resId, FeedbackKind.SUCCESS, *formatArgs)
    fun error(@StringRes resId: Int, vararg formatArgs: Any) = show(resId, FeedbackKind.ERROR, *formatArgs)
}

/**
 * 没有宿主时的兜底：只打日志，不崩、不弹。
 *
 * 用在预览 / 单测 / 还没包 FeedbackHost 的子树上。宁可少一条提示，也不能让
 * 「反馈层没接上」变成 NullPointerException。
 */
private object NoopFeedback : Feedback {
    private const val TAG = "Feedback"
    override fun show(message: String, kind: FeedbackKind) {
        Log.d(TAG, "[${kind.name}] $message")
    }

    override fun show(resId: Int, kind: FeedbackKind, vararg formatArgs: Any) {
        Log.d(TAG, "[${kind.name}] res=0x${resId.toString(16)} args=${formatArgs.joinToString()}")
    }
}

/** 组合内取反馈出口。[LocalFeedback] 的唯一读法。 */
val LocalFeedback = staticCompositionLocalOf<Feedback> { NoopFeedback }

private class HostFeedback(
    private val context: Context,
    private val host: FeedbackHostState,
    private val scope: CoroutineScope,
) : Feedback {
    override fun show(message: String, kind: FeedbackKind) {
        host.show(scope, message, kind)
    }

    override fun show(resId: Int, kind: FeedbackKind, vararg formatArgs: Any) {
        host.show(scope, context.getString(resId, *formatArgs), kind)
    }
}

/**
 * 非 Composable 代码的反馈通道（IntentOpen / ErrorToast 这些工具函数只拿得到 Context）。
 *
 * replay = 0：没有宿主在听时事件直接丢，不做缓存 —— 否则「上次进无权限目录」
 * 的旧错误会在下次打开页面时诈尸。
 */
object FeedbackBus {
    private val _messages = MutableSharedFlow<FeedbackMessage>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val messages: SharedFlow<FeedbackMessage> = _messages.asSharedFlow()

    /**
     * 当前挂载的宿主数量。
     *
     * 没有宿主（app 模块的独立页面、单测、还没包 FeedbackHost 的子树）时退回 Toast：
     * 宁可提示样式旧一点，也不能让错误信息彻底消失 —— 静默失败比 Toast 更难查。
     */
    private val attachedHosts = java.util.concurrent.atomic.AtomicInteger(0)

    internal fun attach() {
        attachedHosts.incrementAndGet()
    }

    internal fun detach() {
        attachedHosts.decrementAndGet()
    }

    private fun hasHost(): Boolean = attachedHosts.get() > 0

    fun post(message: String, kind: FeedbackKind = FeedbackKind.INFO) {
        if (message.isBlank()) return
        _messages.tryEmit(FeedbackMessage(message, kind))
    }

    fun post(context: Context, message: String, kind: FeedbackKind = FeedbackKind.INFO) {
        if (message.isBlank()) return
        if (hasHost()) {
            post(message, kind)
        } else {
            Toast.makeText(
                context,
                message,
                if (kind == FeedbackKind.ERROR) Toast.LENGTH_LONG else Toast.LENGTH_SHORT,
            ).show()
        }
    }

    fun post(context: Context, @StringRes resId: Int, kind: FeedbackKind = FeedbackKind.INFO) =
        post(context, context.getString(resId), kind)
}

/**
 * 页面根部包一层：下发 [LocalFeedback]，并把 [FeedbackBus] 的事件接进同一个宿主。
 *
 * content 参数拿到 [FeedbackHostState]，交给 Scaffold 的 snackbarHost 槽位：
 * ```
 * FeedbackHost { feedbackHost ->
 *     Scaffold(snackbarHost = { FeedbackSnackbarHost(feedbackHost) }) { ... }
 * }
 * ```
 */
@Composable
fun FeedbackHost(content: @Composable (FeedbackHostState) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = remember { FeedbackHostState() }
    val feedback = remember(state) { HostFeedback(context, state, scope) }

    // 挂载期间登记「有宿主」，没宿主时 FeedbackBus 退回 Toast（见 FeedbackBus.attachedHosts）
    DisposableEffect(state) {
        FeedbackBus.attach()
        onDispose { FeedbackBus.detach() }
    }

    LaunchedEffect(state) {
        FeedbackBus.messages.collect { message ->
            state.show(scope, message.text, message.kind)
        }
    }

    androidx.compose.runtime.CompositionLocalProvider(LocalFeedback provides feedback) {
        content(state)
    }
}

/** Scaffold 的 snackbarHost 槽位。 */
@Composable
fun FeedbackSnackbarHost(state: FeedbackHostState) {
    SnackbarHost(hostState = state.snackbarHostState) { data ->
        val kind = (data.visuals as? FeedbackVisuals)?.kind ?: FeedbackKind.INFO
        FeedbackSnackbar(data = data, kind = kind)
    }
}

/**
 * 一条 Snackbar。
 *
 * ERROR 的三层可见性：左侧 3dp 错误色条 + 6s 停留 + 「复制」按钮；
 * 另外整条可长按复制（MT §6「弹出错误提示框时长按错误信息 → 复制」）。
 * 复制后按钮变「已复制」并留 1.5s，让用户确认拿到了。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FeedbackSnackbar(data: SnackbarData, kind: FeedbackKind) {
    val c = MaterialTheme.appColors
    val context = LocalContext.current
    val message = data.visuals.message
    val isError = kind == FeedbackKind.ERROR

    var copied by remember(data) { mutableStateOf(false) }

    // 超时：复制过就留 1.5s 展示「已复制」，否则按 kind 的 3s/6s
    LaunchedEffect(data, copied) {
        delay(if (copied) 1_500L else kind.timeoutMillis)
        data.dismiss()
    }

    fun copyToClipboard() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.feedback_copy_label), message))
        copied = true
    }

    val accent = when (kind) {
        FeedbackKind.ERROR -> c.error
        FeedbackKind.SUCCESS -> c.success
        FeedbackKind.INFO -> c.accent
    }
    val container = c.surfaceContainer

    Surface(
        modifier = Modifier
            .padding(horizontal = 12.dp)
            .padding(bottom = 8.dp)
            .fillMaxWidth()
            // ERROR 才挂长按；onLongClick = null 时 combinedClickable 不拦长按手势
            .combinedClickable(
                onLongClick = if (isError) ({ copyToClipboard() }) else null,
                onLongClickLabel = if (isError) stringResource(R.string.feedback_copy_label) else null,
                onClick = {},
            ),
        shape = RoundedCornerShape(10.dp),
        color = container,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
        shadowElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier.height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // 语义色条：不看文字也能分清「成了」还是「错了」
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(accent)
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = message,
                    color = c.textPrimary,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 6,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isError) {
                    Text(
                        text = stringResource(R.string.feedback_long_press_copy),
                        color = c.textTertiary,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            if (isError) {
                TextButton(onClick = { copyToClipboard() }) {
                    Text(
                        text = stringResource(if (copied) R.string.feedback_copied else R.string.feedback_copy_label),
                        color = if (copied) c.success else accent,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}
