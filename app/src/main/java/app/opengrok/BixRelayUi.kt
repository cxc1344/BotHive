package app.opengrok

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal object BixRelayReceiptUi {
    fun label(phase: String): String = when (phase) {
        "accepted" -> "已接收转交"
        "failed" -> "未转交"
        else -> "暂未核实转交"
    }

    fun description(phase: String): String = when (phase) {
        "accepted" -> "已收到接收回执，可能仍在排队。这个回执不代表任务已经完成。"
        "failed" -> "这次没有转交。需要重试时，请返回对话重新发出指令。"
        else -> "没有可核实的接收回执。请先查看子 Bot 的对话，避免重复发送。"
    }

    fun tone(phase: String): HiveTone = when (phase) {
        "accepted" -> HiveTone.Accent
        "failed" -> HiveTone.Danger
        else -> HiveTone.Warning
    }
}

/** The app owns the fixed target and exact human text. This surface cannot modify either. */
@Composable
internal fun BixRelayReview(
    draftId: String, recipientName: String, originName: String, text: String, sending: Boolean,
    onConfirm: () -> Unit, onDismiss: () -> Unit
) = key(draftId) {
    fun cancel() { if (!sending) onDismiss() }
    Dialog(
        onDismissRequest = ::cancel,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
            dismissOnBackPress = !sending, dismissOnClickOutside = false)
    ) {
        Box(Modifier.fillMaxSize().background(HiveColors.bg).systemBarsPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 440.dp).fillMaxWidth().fillMaxHeight()
                .padding(horizontal = 20.dp).testTag("bix-relay-review")) {
                Box(Modifier.fillMaxWidth().heightIn(min = 58.dp), contentAlignment = Alignment.Center) {
                    if (!sending) Box(Modifier.align(Alignment.CenterStart)) {
                        HiveIconButton(Ic.Back, "取消转交", onClick = ::cancel)
                    }
                    Text("核对转交", style = HiveType.headline, modifier = Modifier.semantics { heading() })
                }
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(top = 8.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(HiveColors.surfaceHigh).padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(Ic.Send, null, tint = HiveColors.accentInk, modifier = Modifier.size(25.dp))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("转交给", style = HiveType.caption)
                            Text(recipientName.ifBlank { "收件人尚未核实" }, style = HiveType.headline)
                            if (originName.isNotBlank()) BixRelayAttribution(originName)
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text("将转交的原话", style = HiveType.bodyStrong, modifier = Modifier.semantics { heading() })
                        SelectionContainer {
                            Text(text, style = HiveType.body, modifier = Modifier.fillMaxWidth().testTag("bix-relay-exact-text")
                                .clip(RoundedCornerShape(18.dp)).background(HiveColors.surfaceHigh).padding(16.dp))
                        }
                        Text("只把这段原话发给上面的子 Bot。要改内容，请返回重写指令。", style = HiveType.caption, color = HiveColors.ink2)
                    }
                }
                HorizontalDivider(color = HiveColors.hairline)
                HiveButton(if (sending) "正在核对转交" else "确认转交", icon = Ic.Send,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    enabled = !sending && recipientName.isNotBlank() && text.isNotBlank(), onClick = onConfirm)
            }
        }
    }
}

/** Only render metadata supplied by the trusted app or its authenticated transport. */
@Composable
internal fun BixRelayAttribution(originName: String?, authored: Boolean = false) {
    val name = originName?.trim()?.takeIf(String::isNotEmpty) ?: return
    Text(if (authored) "由 " + name + " 委派 · 你已确认" else "由 " + name + " 转交",
        style = HiveType.caption, color = HiveColors.ink2)
}

@Composable
internal fun BixRelayReceiptDialog(
    recipientName: String, phase: String, detail: String, openChild: (() -> Unit)?, dismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = dismiss,
        containerColor = HiveColors.surface,
        title = { Text("转交回执", style = HiveType.headline, color = HiveColors.ink) },
        text = {
            Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                HiveStatusBadge(BixRelayReceiptUi.label(phase), BixRelayReceiptUi.tone(phase))
                if (recipientName.isNotBlank()) Text(recipientName, style = HiveType.bodyStrong, color = HiveColors.ink)
                Text(BixRelayReceiptUi.description(phase), style = HiveType.body, color = HiveColors.ink2)
                if (detail.isNotBlank()) Text(LeakGuard.mask(detail.take(500)), style = HiveType.caption, color = HiveColors.ink2)
            }
        },
        confirmButton = {
            if (openChild != null) HiveButton("打开子 Bot 对话", compact = true, onClick = openChild)
            else HiveButton("关闭", compact = true, onClick = dismiss)
        },
        dismissButton = {
            if (openChild != null) HiveButton("关闭", kind = HiveButtonKind.Tertiary, compact = true, onClick = dismiss)
        }
    )
}
