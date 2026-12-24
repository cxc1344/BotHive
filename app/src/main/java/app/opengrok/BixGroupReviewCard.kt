package app.opengrok

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun reviewGroup(store: Store, draft: BixGroupDraft) {
    val broker = store.bixGroup
    BixGroupReviewCard(draft, broker.busy[draft.ownerId] == true, broker.issues[draft.ownerId].orEmpty(),
        onApprove = { broker.approve(draft.ownerId, draft.id) },
        onDismiss = { broker.dismiss(draft.ownerId, draft.id) })
}

@Composable
internal fun BixGroupReviewCard(
    draft: BixGroupDraft,
    busy: Boolean,
    issue: String,
    onApprove: () -> Unit,
    onDismiss: () -> Unit
) = key(draft.id, draft.name, draft.brief) {
    val review = rememberScrollState()
    val reachedEnd = review.maxValue != Int.MAX_VALUE && review.maxValue - review.value <= 1
    val canApprove = reachedEnd && !busy && draft.name.isNotBlank() && draft.memberIds.size >= 2 && draft.brief.isNotBlank()
    Column(
        Modifier.fillMaxWidth().matte(radius = 21.dp).testTag("bix-group-review").padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("要不要拉个协作群", style = HiveType.bodyStrong, color = HiveColors.accentInk,
            modifier = Modifier.semantics { heading() })
        Text(draft.name, style = HiveType.headline, color = HiveColors.ink, modifier = Modifier.testTag("bix-group-name"))
        Text(draft.memberNames.joinToString("、"), style = HiveType.caption, color = HiveColors.ink2,
            modifier = Modifier.testTag("bix-group-members"))
        Column(
            Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(RoundedCornerShape(14.dp))
                .background(HiveColors.surfaceHigh).padding(bottom = 12.dp).verticalScroll(review)
                .padding(start = 12.dp, top = 12.dp, end = 12.dp)
        ) {
            SelectionContainer { Text(draft.brief, style = HiveType.body, color = HiveColors.ink,
                modifier = Modifier.testTag("bix-group-brief")) }
            Text("分工说明结束", style = HiveType.caption, color = HiveColors.ink2,
                modifier = Modifier.testTag("bix-group-review-end"))
        }
        if (!reachedEnd) Text("滚动到末尾后可确认。", style = HiveType.caption, color = HiveColors.ink2)
        Text("确认前不会建群。确认后只开这一轮协作，不会自动接着聊下去。",
            style = HiveType.caption, color = HiveColors.ink2)
        if (issue.isNotBlank()) Text(LeakGuard.mask(issue.take(500)), style = HiveType.caption, color = HiveColors.danger)
        HiveButton(if (busy) "正在建群" else "同意建群并开始",
            modifier = Modifier.fillMaxWidth().testTag("bix-group-approve"),
            enabled = canApprove, onClick = onApprove)
        HiveButton("先不建", modifier = Modifier.fillMaxWidth().testTag("bix-group-decline"),
            kind = HiveButtonKind.Secondary, enabled = !busy, onClick = onDismiss)
    }
}
