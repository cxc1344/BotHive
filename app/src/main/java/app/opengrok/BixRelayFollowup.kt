package app.opengrok

import androidx.compose.foundation.background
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
    val openedAt: Long = android.os.SystemClock.elapsedRealtime()
)

@Composable
internal fun BixRelayFollowupReview(
    draft: BixRelayFollowupDraft,
    onContinue: (String, String) -> Unit,
    onDismiss: () -> Unit
) = key(draft.id) {
    var target by rememberSaveable { mutableStateOf(draft.suggestedRecipient.orEmpty()) }
    var message by rememberSaveable { mutableStateOf(draft.exactText.orEmpty()) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxWidth(.94f).heightIn(max = 620.dp).background(HiveColors.surface)
            .imePadding().verticalScroll(rememberScrollState()).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("补齐转交信息", style = HiveType.headline)
            Text(if (draft.recipients.isEmpty()) "没有可用的本地子 Bot，请先在侧栏创建。"
                else "选好收件人和原话后，只会打开核对页，不会直接发送。",
                style = HiveType.caption, color = HiveColors.ink2)
            for (recipient in draft.recipients) {
                HiveButton(recipient.name, kind = if (target == recipient.id) HiveButtonKind.Primary else HiveButtonKind.Secondary,
                    modifier = Modifier.fillMaxWidth(), onClick = { target = recipient.id })
            }
            if (draft.recipients.isNotEmpty()) {
                OutlinedTextField(value = message, onValueChange = { message = it.take(BixRelayIntent.MAX_TEXT) },
                    readOnly = draft.exactText != null, label = { Text("将转交的原话") },
                    minLines = 2, maxLines = 5, modifier = Modifier.fillMaxWidth())
                HiveButton("核对原话", modifier = Modifier.fillMaxWidth(),
                    enabled = target.isNotBlank() && message.isNotBlank(),
                    onClick = { onContinue(target, message) })
            }
            HiveButton("取消", kind = HiveButtonKind.Tertiary, modifier = Modifier.fillMaxWidth(), onClick = onDismiss)
        }
    }
}
