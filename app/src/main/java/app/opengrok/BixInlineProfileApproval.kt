package app.opengrok

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** An App-owned review, shown with normal messages, not card-shaped model output. */
@Composable
internal fun BixInlineProfileApproval(store: Store, draft: BixProfileDraft) {
    val broker = store.bixDelegation
    val short = draft.systemPrompt.length <= 300 && draft.relayText.length <= 360
    val busy = broker.profileSaving(draft.id)
    Column(Modifier.fillMaxWidth().matte().testTag("bix-inline-profile").padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Text("子 Bot 待批准", style = HiveType.bodyStrong, color = HiveColors.accentInk)
        Text(draft.name, style = HiveType.headline, color = HiveColors.ink)
        if (short) {
            Text("系统提示词", style = HiveType.caption, color = HiveColors.ink2)
            Text(draft.systemPrompt, style = HiveType.body, color = HiveColors.ink)
            if (draft.relayText.isNotBlank()) {
                Text("创建后只转交下面这段原话", style = HiveType.caption, color = HiveColors.ink2)
                Text(draft.relayText, Modifier.testTag("bix-profile-relay-preview"), style = HiveType.body, color = HiveColors.ink)
            }
        } else Text("资料较长，核对完整内容后才能批准。", style = HiveType.caption, color = HiveColors.ink2)
        broker.profileIssues[draft.id]?.let { Text(it, style = HiveType.caption, color = HiveColors.danger) }
        if (short) HiveButton(if (busy) "正在保存" else if (draft.relayText.isBlank()) "批准创建" else "批准创建并转交",
            Modifier.fillMaxWidth(), enabled = !busy) {
            val issue = broker.confirmProfile(draft.id, draft.name, draft.systemPrompt,
                relayApproved = draft.relayText.isNotBlank()) { _, problem ->
                if (problem != null) broker.profileIssues[draft.id] = problem
            }
            if (issue != null) broker.profileIssues[draft.id] = issue
        }
        HiveButton("核对资料", Modifier.fillMaxWidth(), kind = HiveButtonKind.Secondary, enabled = !busy) {
            broker.modelEditor(draft.ownerId, draft.id)
        }
        HiveButton("不创建", Modifier.fillMaxWidth(), kind = HiveButtonKind.Tertiary, enabled = !busy) {
            broker.declineProfile(draft.id)
        }
    }
}
