package app.opengrok

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal data class BixRelayRecipient(val id: String, val name: String)

internal data class BixRelayFollowupDraft(
    val id: String,
    val ownerId: String,
    val recipients: List<BixRelayRecipient>,
    val exactText: String?,
    val suggestedRecipient: String?,
    val suggestion: String = "",
    val openedAt: Long = android.os.SystemClock.elapsedRealtime()
)

@Composable
internal fun BixRelayFollowupReview(
    draft: BixRelayFollowupDraft,
    onContinue: (String, String) -> Unit,
    onDismiss: () -> Unit
) = key(draft.id) {
    var target by rememberSaveable { mutableStateOf(draft.suggestedRecipient.orEmpty()) }
    var message by rememberSaveable { mutableStateOf(draft.exactText ?: draft.suggestion) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.widthIn(max = 448.dp).fillMaxWidth(.94f).imePadding().heightIn(max = 620.dp)
            .clip(RoundedCornerShape(26.dp)).background(HiveColors.surface)
            .verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("补齐转交信息", style = HiveType.headline)
            Text(if (target.isBlank()) "你想发给谁？" else "收件人", style = HiveType.caption, color = HiveColors.ink2)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (recipient in draft.recipients.sortedByDescending { it.id == draft.suggestedRecipient }) {
                    val duplicate = draft.recipients.count { it.name.equals(recipient.name, true) } > 1
                    val label = if (duplicate) recipient.name + " · " + recipient.id.takeLast(5) else recipient.name
                    HiveChipPill(label, target == recipient.id) { target = recipient.id }
                }
            }
            if (draft.recipients.isNotEmpty()) {
                val problem = when {
                    message.length > BixRelayIntent.MAX_TEXT -> "消息太长，请缩短到 4000 字以内"
                    message.any { (it.isISOControl() && it !in "\n\t\r") || Character.getType(it) == Character.FORMAT.toInt() } -> "请去掉不可见的控制字符"
                    BixRelayIntent.containsCredential(message) -> "请先去掉密钥或验证码"
                    else -> ""
                }
                OutlinedTextField(value = message, onValueChange = { message = it }, isError = problem.isNotEmpty(),
                    readOnly = draft.exactText != null, label = { Text("将转交的原话") },
                    minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth())
                if (problem.isNotEmpty()) Text(problem, style = HiveType.caption, color = HiveColors.danger)
                HiveButton("核对原话", modifier = Modifier.fillMaxWidth(),
                    enabled = problem.isEmpty() && target.isNotBlank() && message.isNotBlank(),
                    onClick = { onContinue(target, message) })
            }
            HiveButton("取消", kind = HiveButtonKind.Tertiary, modifier = Modifier.fillMaxWidth(), onClick = onDismiss)
        }
    }
}
