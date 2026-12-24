package app.opengrok

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** An app-owned review. Both fields are shown verbatim; only the controller can send the brief. */
@Composable
internal fun BixHandoffReviewCard(
    draft: BixHandoffDraft,
    busy: Boolean,
    issue: String,
    onApprove: () -> Unit,
    onDismiss: () -> Unit
) = key(draft.id, draft.targetId, draft.requestedTask, draft.brief) {
    val review = rememberScrollState()
    // maxValue is initially unknown until Compose measures. Never enable the action at that point.
    val reachedEnd = review.maxValue != Int.MAX_VALUE && review.maxValue - review.value <= 1
    val canApprove = reachedEnd && !busy && draft.targetName.isNotBlank() &&
        draft.requestedTask.isNotBlank() && draft.brief.isNotBlank()

    Column(
        Modifier.fillMaxWidth().matte(radius = 21.dp).testTag("bix-handoff-review").padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(38.dp).clip(RoundedCornerShape(13.dp)).background(HiveColors.accentSoft),
                contentAlignment = Alignment.Center
            ) {
                Icon(Ic.Tree, null, tint = HiveColors.accentInk, modifier = Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("等你看一眼再交给对方", style = HiveType.bodyStrong, color = HiveColors.accentInk,
                    modifier = Modifier.semantics { heading() })
                Text(draft.targetName.ifBlank { "子 Bot 尚未核实" }, style = HiveType.headline,
                    color = HiveColors.ink, modifier = Modifier.testTag("bix-handoff-target"))
            }
        }

        Column(
            Modifier.fillMaxWidth().heightIn(max = 260.dp).clip(RoundedCornerShape(14.dp))
                .background(HiveColors.surfaceHigh)
                .testTag("bix-handoff-document")
                // Keep decorative bottom space outside the scrollable content. The end marker
                // should unlock review as soon as it is visible, not after an extra blank swipe.
                .padding(bottom = 12.dp)
                .verticalScroll(review)
                .padding(start = 12.dp, top = 12.dp, end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            BixHandoffReviewSection("这次要做的事", draft.requestedTask, "bix-handoff-goal")
            HorizontalDivider(color = HiveColors.hairline)
            BixHandoffReviewSection("Bix 写的任务简报", draft.brief, "bix-handoff-brief")
            Text("简报结束", style = HiveType.caption, color = HiveColors.ink2,
                modifier = Modifier.testTag("bix-handoff-review-end"))
        }
        if (!reachedEnd) Text("滚动到简报末尾后可批准。", style = HiveType.caption, color = HiveColors.ink2)
        Text("你点头之前不会发出去。同意后只把这份说明交给这位助手，回复会回到这里。",
            style = HiveType.caption, color = HiveColors.ink2)
        if (issue.isNotBlank()) Text(LeakGuard.mask(issue.take(500)), style = HiveType.caption,
            color = HiveColors.danger, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        HiveButton(if (busy) "正在核对" else "同意交给他",
            modifier = Modifier.fillMaxWidth().testTag("bix-handoff-approve"),
            icon = Ic.Send, enabled = canApprove, onClick = onApprove)
        HiveButton("先不交", modifier = Modifier.fillMaxWidth().testTag("bix-handoff-decline"),
            kind = HiveButtonKind.Secondary, enabled = !busy, onClick = onDismiss)
    }
}

@Composable
private fun BixHandoffReviewSection(title: String, text: String, tag: String) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(title, style = HiveType.caption, color = HiveColors.accentInk,
            modifier = Modifier.semantics { heading() })
        SelectionContainer {
            Text(text, style = HiveType.body, color = HiveColors.ink,
                modifier = Modifier.fillMaxWidth().testTag(tag))
        }
    }
}
