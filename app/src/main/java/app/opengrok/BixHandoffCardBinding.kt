package app.opengrok

import androidx.compose.runtime.Composable

@Composable
internal fun reviewHandoff(store: Store, draft: BixHandoffDraft) {
    val broker = store.bixHandoff
    BixHandoffReviewCard(draft, broker.busy[draft.ownerId] == true, broker.issues[draft.ownerId].orEmpty(),
        onApprove = { broker.approve(draft.ownerId,draft.id) },
        onDismiss = { broker.dismiss(draft.ownerId,draft.id) })
}
