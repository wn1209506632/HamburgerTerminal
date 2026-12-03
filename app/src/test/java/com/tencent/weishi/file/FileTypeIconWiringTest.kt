package com.tencent.weishi.file

import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.tencent.weishi.designsystem.MtDarkFileTypeColors
import com.tencent.weishi.designsystem.MtLightFileTypeColors
import com.tencent.weishi.designsystem.MiniDualFileTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * P2-a 接线验证：`FileTypeIcon.painterFor` 必须按**当前主题**取色。
 *
 * 为什么需要这个测试 —— 审计 §3.3 的结论不是「浅色文件类型色不好」，而是
 * 「`MtLightFileTypeColors` / `LocalFileTypeColors` 早就写好了，调用点 0 个」。
 * 纯 JVM 的 ContrastTest 只能验证令牌值，验证不了「界面到底读没读它」，
 * 所以这里用 Robolectric 真跑一次 composition，把 painterFor 的返回值抓出来比对。
 *
 * 三个断言：
 *  1. 浅色主题下 10 种类型全部等于 `MtLightFileTypeColors`（不是深色一套）；
 *  2. 深色主题下全部等于 `MtDarkFileTypeColors`；
 *  3. 目录不带 tint（保持原有行为，防止接线时顺手改掉图标语义）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h800dp-xhdpi")
class FileTypeIconWiringTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    /** 文件名 → 期望的类型色字段；顺序无所谓，覆盖全部 10 种 + 目录 */
    private val samples: List<Pair<String, (com.tencent.weishi.designsystem.FileTypeColors) -> Color>> = listOf(
        "installer.apk" to { it.apk },
        "bundle.zip" to { it.archive },
        "photo.png" to { it.image },
        "clip.mp4" to { it.video },
        "song.mp3" to { it.audio },
        "manual.pdf" to { it.pdf },
        "notes.txt" to { it.text },
        "Main.kt" to { it.code },
        "run.sh" to { it.shell },
        "mystery.bin" to { it.unknown },
    )

    private fun item(name: String, isDirectory: Boolean = false): ListedItem =
        ListedItem(
            file = File(name),
            isDirectory = isDirectory,
            sizeBytes = 1024L,
            modifiedMs = 0L,
            permissionDisplay = null,
        )

    /** 在指定主题下跑一次 composition，抓回每个样本的 tint */
    private fun captureTints(useDarkTheme: Boolean): Map<String, Color?> {
        val out = linkedMapOf<String, Color?>()
        rule.setContent {
            MiniDualFileTheme(useDarkTheme = useDarkTheme) {
                for ((name, _) in samples) {
                    out[name] = FileTypeIcon.painterFor(item(name)).second
                }
                out["folder"] = FileTypeIcon.painterFor(item("Download", isDirectory = true)).second
            }
        }
        rule.waitForIdle()
        return out
    }

    @Test
    fun lightThemeResolvesEveryTypeThroughLightPalette() {
        val tints = captureTints(useDarkTheme = false)
        val mismatched = samples.mapNotNull { (name, field) ->
            val expected = field(MtLightFileTypeColors)
            val actual = tints[name]
            if (actual != expected) "$name: 实际 ${actual?.hex()} ≠ 期望 ${expected.hex()}" else null
        }
        assertEquals(
            "浅色主题下文件类型色必须来自 MtLightFileTypeColors（说明 LocalFileTypeColors 没被读到）：\n" +
                mismatched.joinToString("\n"),
            emptyList<String>(),
            mismatched,
        )
        // 目录不带 tint，保持原有语义
        assertNull("目录不该有 tint", tints["folder"])
        assertNotNull("图标 painter 必须存在", tints["installer.apk"])
    }

    @Test
    fun darkThemeStillUsesDarkPalette() {
        val tints = captureTints(useDarkTheme = true)
        val mismatched = samples.mapNotNull { (name, field) ->
            val expected = field(MtDarkFileTypeColors)
            val actual = tints[name]
            if (actual != expected) "$name: 实际 ${actual?.hex()} ≠ 期望 ${expected.hex()}" else null
        }
        assertEquals(
            "深色主题下文件类型色必须来自 MtDarkFileTypeColors：\n" + mismatched.joinToString("\n"),
            emptyList<String>(),
            mismatched,
        )
    }

    private fun Color.hex(): String {
        val a = AndroidColor.argb(
            (alpha * 255f).toInt(),
            (red * 255f).toInt(),
            (green * 255f).toInt(),
            (blue * 255f).toInt(),
        )
        return "#%08X".format(a)
    }
}
