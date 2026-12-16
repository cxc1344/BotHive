package app.opengrok

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/**
 * v0.9.2: disclaimer the user accepts before the CLI 舱 (any CLI engine, InstaBox) is used.
 * Bumping [VERSION] asks again. Pure gate logic in [needsPrompt] (unit-tested).
 */
object Disclaimer {
    const val VERSION = 1

    val TEXT = """
1. BotHive 是开源工具，按 MIT 协议「按原样」提供，不附任何明示或默示的担保。

2. Codex、Claude Code、Antigravity、InstaBox 等均为第三方服务，与本项目没有任何隶属关系。使用它们须遵守各自的服务条款以及你所在地的法律法规。

3. 因使用这些服务导致的账号受限、封禁、数据丢失或产生的费用，均由你自行承担。

4. 本应用提供的隔离与网络（代理）功能只是让 CLI 与手机上的其他数据分开、让流量从你指定的出口走，不能保证账号安全，也不能保证完全隔离。

5. 在「完全访问 / 跳过所有确认」等全权限模式下，Agent 可以修改或删除共享给它的文件，风险由你自负。

6. 云端电脑（InstaBox）的费用与额度由你自己的账户承担；免费版有运行时长上限和冷却时间，「保持唤醒」无法绕过。

7. API Key 与各 CLI 的登录凭据只保存在这台手机上（应用私有目录与本机 PRoot 环境），不会上传到 BotHive 或云端电脑。
""".trim()

    private fun p(ctx: Context) = ctx.applicationContext.getSharedPreferences("disclaimer", Context.MODE_PRIVATE)

    fun acceptedVersion(ctx: Context) = p(ctx).getInt("version", 0)
    fun acceptedAt(ctx: Context) = p(ctx).getLong("at", 0L)

    /** True when the stored acceptance is missing or older than [current]. */
    fun needsPrompt(acceptedVersion: Int, current: Int = VERSION): Boolean = acceptedVersion < current

    fun needsPrompt(ctx: Context) = needsPrompt(acceptedVersion(ctx))

    fun accept(ctx: Context, now: Long = System.currentTimeMillis()) {
        p(ctx).edit().putInt("version", VERSION).putLong("at", now).apply()
    }
}

/**
 * Shows [content] once the disclaimer is accepted; otherwise the full text, which must be scrolled to
 * the end before the checkbox and the button enable. 不同意 calls [onDecline] (go back).
 */
@Composable
fun DisclaimerGate(onDecline: () -> Unit, content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    var accepted by remember { mutableStateOf(!Disclaimer.needsPrompt(ctx)) }
    if (accepted) { content(); return }
    var tick by remember { mutableIntStateOf(0) }
    val scroll = rememberScrollState()
    val atEnd by remember { derivedStateOf { scroll.maxValue == 0 || scroll.value >= scroll.maxValue - 8 } }
    var checked by remember { mutableStateOf(false) }
    HivePage(topBar = { HiveTopBar("免责声明", scrolled = 1f, onBack = onDecline, alwaysShowTitle = true) }) {
        Column(Modifier.fillMaxSize().padding(start = 20.dp, end = 20.dp, top = HiveSpace.pageTop, bottom = 16.dp)) {
            Text("使用 CLI 舱前请完整阅读", style = HiveType.title2)
            Spacer(Modifier.height(12.dp))
            Box(Modifier.weight(1f).fillMaxWidth().matte().padding(16.dp)) {
                Column(Modifier.verticalScroll(scroll)) {
                    Text(Disclaimer.TEXT, style = HiveType.body)
                    Spacer(Modifier.height(8.dp))
                    Text("版本 ${Disclaimer.VERSION}", style = HiveType.micro)
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = checked, enabled = atEnd, onCheckedChange = { checked = it },
                    colors = CheckboxDefaults.colors(checkedColor = HiveColors.accent, checkmarkColor = HiveColors.onAccent)
                )
                Text(if (atEnd) "我已阅读并同意" else "请先滑到底部读完", style = HiveType.body.copy(color = if (atEnd) HiveColors.ink else HiveColors.ink3))
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HiveButton("不同意", Modifier.weight(1f), kind = HiveButtonKind.Secondary, onClick = onDecline)
                HiveButton("同意并继续", Modifier.weight(1f), enabled = atEnd && checked) {
                    Disclaimer.accept(ctx)
                    tick++
                    accepted = true
                }
            }
            Spacer(Modifier.width(1.dp).heightIn(min = 0.dp))
        }
    }
}
