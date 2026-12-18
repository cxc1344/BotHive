package app.opengrok

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** Only an app-owned receipt can produce this UI. Assistant text and console output are not inputs. */
internal object BixReceiptUi {
    fun label(phase: String) = when (phase) {
        "saving" -> "正在核对保存"
        "created" -> "子 Bot 已保存，任务尚未确认"
        "accepted" -> "子 Bot 已接收"
        "queued" -> "收件时已排队"
        "failed" -> "未派发"
        "denied" -> "已拒绝"
        else -> "未核实派发"
    }

    fun tone(phase: String) = when (phase) {
        "accepted", "queued" -> HiveTone.Accent
        "failed", "denied" -> HiveTone.Danger
        else -> HiveTone.Warning
    }

    fun taskKey(r: BixDispatchReceipt, child: Bot): String? {
        if (r.childId != child.id || child.bixRoot || r.phase !in setOf("queued", "accepted", "unknown") ||
            !r.taskId.matches(Regex("delegate_[a-f0-9-]{36}"))) return null
        return if (r.sessionId.isNotBlank()) {
            if (!r.sessionId.matches(Regex("s_[a-f0-9]{12}"))) null else "cli:${r.sessionId}:${r.taskId}"
        } else if (!child.isCli || r.phase in setOf("accepted", "queued"))
            "key:${BixDialogue.workKey(child.id)}:${r.taskId}" else null
    }
}

/** Activity and Dialog own different Android windows. Use whichever reports the larger system
 * obstruction, and treat the keyboard as overlapping navigation rather than adding both heights. */
internal fun bixProfileSafeArea(
    activityBars: WindowInsets,
    dialogBars: WindowInsets,
    activityKeyboard: WindowInsets,
    dialogKeyboard: WindowInsets,
): WindowInsets = activityBars.union(dialogBars).union(activityKeyboard).union(dialogKeyboard)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun bixProfileSystemBars(): WindowInsets =
    WindowInsets.systemBars
        .union(WindowInsets.navigationBarsIgnoringVisibility)
        .union(WindowInsets.displayCutout)
        .union(WindowInsets.mandatorySystemGestures)

@Composable
private fun BixProfileReviewHeader(title: String, onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(48.dp)) { HiveIconButton(Ic.Back, "取消创建", onClick = onDismiss) }
        Text(title, style = HiveType.headline, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(48.dp))
    }
}

/** Shared by the actual profile editor and the Compose geometry checks. The footer is never
 * part of the scrolling body. If the keyboard leaves little room, even the header can scroll. */
@Composable
internal fun BixProfileReviewSurface(
    safeArea: WindowInsets,
    title: String,
    saving: Boolean,
    canSave: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(
        Modifier.fillMaxSize().background(HiveColors.bg).windowInsetsPadding(safeArea),
        contentAlignment = Alignment.TopCenter
    ) {
        val compactHeight = maxHeight < 230.dp
        Column(Modifier.widthIn(max = 440.dp).fillMaxWidth().fillMaxHeight().padding(horizontal = 20.dp)) {
            if (!compactHeight) BixProfileReviewHeader(title, onDismiss)
            Column(
                Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                    .padding(top = 6.dp, bottom = if (compactHeight) 8.dp else 24.dp),
                verticalArrangement = Arrangement.spacedBy(if (compactHeight) 8.dp else 16.dp)
            ) {
                if (compactHeight) BixProfileReviewHeader(title, onDismiss)
                content()
            }
            HorizontalDivider(color = HiveColors.hairline)
            HiveButton(
                if (saving) "正在保存" else "确认创建",
                modifier = Modifier.fillMaxWidth().padding(vertical = if (compactHeight) 6.dp else 12.dp)
                    .testTag("bix-profile-confirm"),
                enabled = !saving && canSave,
                onClick = onConfirm
            )
        }
    }
}

@Composable
internal fun BixProfileReview(store: Store, draft: BixProfileDraft, onSaved: (String) -> Unit, onDismiss: () -> Unit) {
    val broker = store.bixDelegation
    val owner = store.bot(draft.ownerId)
    val ownKey = owner?.let { !it.isCli && it.apiKey.isNotBlank() && store.provider(it.providerId) == null } == true
    var name by rememberSaveable(draft.id) { mutableStateOf(draft.name) }
    var prompt by rememberSaveable(draft.id) { mutableStateOf(draft.systemPrompt) }
    var error by remember(draft.id) { mutableStateOf("") }
    val saving = broker.profileSaving(draft.id)
    fun dismiss() { if (!saving) { if (!draft.modelProposed) broker.declineProfile(draft.id); onDismiss() } }
    // Some edge-to-edge dialogs do not receive stable navigation insets on every OEM.
    // Snapshot the Activity inputs outside Dialog; read its own insets inside.
    val activityBars = bixProfileSystemBars()
    val activityKeyboard = if (android.os.Build.VERSION.SDK_INT >= 31) WindowInsets.ime else WindowInsets(0, 0, 0, 0)
    Dialog(onDismissRequest = ::dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val safeArea = bixProfileSafeArea(activityBars, bixProfileSystemBars(), activityKeyboard, WindowInsets.ime)
        BixProfileReviewSurface(
            safeArea, if (draft.modelProposed) "核对子 Bot 资料" else "创建子 Bot",
            saving, name.isNotBlank() && prompt.isNotBlank(),
            onDismiss = ::dismiss,
            onConfirm = {
                error = broker.confirmProfile(draft.id, name, prompt) { childId, reason ->
                    if (childId != null) onSaved(childId) else error = reason.orEmpty()
                }.orEmpty()
            }
        ) {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(HiveColors.surfaceHigh)
                .padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Ic.ChatBubbles, null, tint = HiveColors.accentInk, modifier = Modifier.size(29.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(if (draft.modelProposed) (owner?.name ?: "Bix") + " 已拟好资料" else "一个新的独立助手",
                        style = HiveType.bodyStrong)
                    Text(if (draft.modelProposed) "核对后只保存资料，不发送任务。两项都可以改。"
                        else "只保存资料。创建后打开它的对话，再给它任务。", style = HiveType.caption)
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Field("名字", name, { if (!saving) { name = it.replace("\n", "").take(32); error = "" } },
                    trailing = { HiveIconButton(Ic.Refresh, "换个名字", onClick = {
                        if (!saving) { name = broker.suggestProfileName(); error = "" }
                    }) })
                Text(if (draft.modelProposed) "这是拟定的名字，也可以换一个。" else "已经起了一个名字，你可以改。", style = HiveType.caption)
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Field("系统提示词", prompt, { if (!saving) { prompt = it.take(8000); error = "" } },
                    singleLine = false, minLines = 4)
                Text("写清它的角色、做事方式和边界。这是长期设置，不是第一条任务。", style = HiveType.caption)
            }
            if (draft.relayText.isNotBlank()) {
                Text("创建之后待核对的转交原话", style = HiveType.bodyStrong, color = HiveColors.ink)
                Text(draft.relayText, style = HiveType.body, color = HiveColors.ink)
                Text("这个按钮只确认创建。接着会出现转交确认。", style = HiveType.caption)
            }
            if (ownKey) Text("不会复制当前 Bot 的独立密钥。新 Bot 可在自己的资料页选择服务商。", style = HiveType.caption)
            if (error.isNotBlank()) Text(error, style = HiveType.caption, color = HiveColors.danger)
        }
    }
}

/** Existing task receipts retained as history, never a live send/create path. */
@Composable
internal fun BixDelegationDesk(store: Store, ownerId: String, close: () -> Unit) {
    val broker = store.bixDelegation
    var openReceipt by rememberSaveable(ownerId) { mutableStateOf<String?>(null) }
    val receipt = broker.receipts.firstOrNull { it.id == openReceipt && it.ownerId == ownerId }
    val child = receipt?.let { store.bot(it.childId) }
    val taskKey = if (receipt != null && child != null) BixReceiptUi.taskKey(receipt, child) else null
    if (child != null && taskKey != null) {
        BixActivity(store, child, initialTaskKey = taskKey) { openReceipt = null }
        return
    }
    Dialog(onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(HiveColors.bg).systemBarsPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 440.dp).fillMaxWidth().fillMaxHeight().padding(horizontal = 20.dp)) {
                Box(Modifier.fillMaxWidth().heightIn(min = 58.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.align(Alignment.CenterStart)) { HiveIconButton(Ic.Back, "返回", onClick = close) }
                    Text("历史派活回执", style = HiveType.headline)
                }
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("这里只保留以前的回执。新任务请在对应 Bot 的对话里发送。", style = HiveType.body, color = HiveColors.ink2)
                    val history = broker.receipts.filter { it.ownerId == ownerId }.take(16)
                    if (history.isEmpty()) Text("没有历史派活回执", style = HiveType.caption)
                    for (r in history) key(r.id) {
                        val target = store.bot(r.childId)
                        val key = target?.let { BixReceiptUi.taskKey(r, it) }
                        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(HiveColors.surfaceHigh)
                            .padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (target != null) BixPortrait(target, 32.dp)
                                Text(target?.name ?: r.childName, modifier = Modifier.weight(1f), style = HiveType.bodyStrong,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                                HiveStatusBadge(BixReceiptUi.label(r.phase), BixReceiptUi.tone(r.phase))
                            }
                            Text(r.task, style = HiveType.body, maxLines = if (key != null) 2 else 4, overflow = TextOverflow.Ellipsis)
                            if (r.error.isNotBlank()) Text(r.error, style = HiveType.caption, color = HiveColors.warning)
                            if (key != null) HiveButton("查看这项任务", modifier = Modifier.fillMaxWidth(),
                                kind = HiveButtonKind.Secondary, compact = true) { openReceipt = r.id }
                        }
                    }
                }
            }
        }
    }
}
