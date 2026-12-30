package app.opengrok

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.round
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Native pixel portraits stay sharp at non-integer Android densities. */
@Composable
internal fun LittleBixFace(id: String, side: Dp) {
    if (id == "honey") {
        BixScene(BixAction.Idle, compact = true, modifier = Modifier.size(side))
        return
    }
    val pixels = remember(id) { LittleBix.pixels(id) }
    Canvas(Modifier.size(side)) {
        val step = size.minDimension / 24f
        for (p in pixels.indices) {
            if (pixels[p] == 0) continue
            val x = p % 24
            val y = p / 24
            val l = round(x * step)
            val t = round(y * step)
            drawRect(Color(pixels[p]), Offset(l, t), Size(round((x + 1) * step) - l, round((y + 1) * step) - t))
        }
    }
}

@Composable
internal fun BixPortrait(bot: Bot?, side: Dp) {
    if (bot == null) LittleBixFace("honey", side)
    else AvatarFace(bot.avatar.ifBlank { BixIdentity.ROOT_FACE }, bot.name, side, bot.id)
}

/** Store emits a one-shot only on an actual transition. Consume immediately so rotation can't replay it. */
@Composable
internal fun ChildFlightOverlay(store: Store) {
    val event = store.flight.value
    var current by remember { mutableStateOf<BixFlight?>(null) }
    val t = remember { Animatable(0f) }
    LaunchedEffect(event) {
        if (event != null) {
            current = event
            store.flight.value = null
        }
    }
    val flight = current ?: return
    val motion = GlassStyle.motionEnabled
    LaunchedEffect(flight) {
        t.snapTo(0f)
        if (motion) t.animateTo(1f, tween(790)) else delay(1000)
        current = null
    }
    BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding()) {
        val density = LocalDensity.current
        val w = with(density) { maxWidth.toPx() }
        val h = with(density) { maxHeight.toPx() }
        val label = flight.bot.name + if (flight.arriving) " 飞来了" else " 已释放，30 天内可恢复"
        if (!motion) {
            Text(label, style = HiveType.bodyStrong, modifier = Modifier.align(Alignment.TopCenter)
                .padding(20.dp).clip(RoundedCornerShape(20.dp)).background(HiveColors.surfaceHigh).padding(14.dp))
        } else {
            // An arc from the top-centre portrait to the edge. Reverse the same path on return.
            Box(Modifier.align(Alignment.TopCenter).graphicsLayer {
                val f = if (flight.arriving) 1f - t.value else t.value
                val wing = sin(f * Math.PI).toFloat()
                alpha = (1f - f * f).coerceIn(0f, 1f)
                translationX = w * (0.63f * f - 0.29f * wing)
                translationY = h * (0.11f * f + 0.35f * wing)
                rotationZ = 23f * sin(f * Math.PI * 2).toFloat()
                scaleX = 0.73f + 0.54f * wing
                scaleY = scaleX
            }.semantics { contentDescription = label }) {
                BixPortrait(flight.bot, 84.dp)
            }
        }
    }
}

@Composable
private fun Orb(icon: ImageVector, desc: String, click: () -> Unit) {
    Box(Modifier.size(48.dp).clip(CircleShape).background(HiveColors.surfaceHigh)
        .border(1.dp, HiveColors.hairline, CircleShape).clickable(role = Role.Button, onClick = click),
        contentAlignment = Alignment.Center) { Icon(icon, desc, tint = HiveColors.ink, modifier = Modifier.size(24.dp)) }
}

@Composable
internal fun BixHeader(
    store: Store, bot: Bot?, go: (Screen) -> Unit, executing: Boolean = false,
    options: @Composable ColumnScope.(close: () -> Unit) -> Unit = {}
) {
    var drawer by rememberSaveable { mutableStateOf(false) }
    var rosterAfterCreation by rememberSaveable { mutableStateOf(false) }
    val motion = GlassStyle.motionEnabled
    LaunchedEffect(rosterAfterCreation, motion) {
        if (rosterAfterCreation) {
            // The drawer is a separate Android window; let the existing root-window bee enter first.
            if (motion) delay(920)
            val ownerId = bot?.id ?: store.bix?.id.orEmpty()
            if (store.bixRelay.drafts[ownerId] == null && store.bixRelay.followups[ownerId] == null &&
                store.bixRelay.results[ownerId] == null && store.bixRelay.busy[ownerId] != true) drawer = true
            rosterAfterCreation = false
        }
    }
    var tasks by rememberSaveable { mutableStateOf(false) }
    var delegationDesk by rememberSaveable { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    DisposableEffect(bot?.id) {
        val id = bot?.id
        store.visibleBot.value = id
        if (id != null) store.touchBot(id)
        onDispose { if (store.visibleBot.value == id) store.visibleBot.value = null }
    }
    LaunchedEffect(bot?.id) { bot?.id?.let(store.bixHandoff::resume) }
    val title = bot?.name ?: "Bix"
    val openBot: (String?) -> Unit = { id ->
        drawer = false
        UiState.selectAgent(false)
        if (id == null || store.bix?.id == id) go(Screen.Home) else go(Screen.Chat("bot:$id"))
    }
    val active = executing || bot?.let { it.id in CliAgents.working || "bot:" + it.id in store.busy } == true
    Row(Modifier.fillMaxWidth().background(Brush.verticalGradient(listOf(HiveColors.bg, HiveColors.bg.copy(alpha = .87f),
            Color.Transparent))).padding(horizontal = 14.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(72.dp)) { Orb(Ic.Menu, "子 Bot 列表") { drawer = true } }
        Row(Modifier.weight(1f).heightIn(min = 52.dp).clip(RoundedCornerShape(24.dp)).clickable(role = Role.Button,
            onClickLabel = "查看任务") { tasks = true }.semantics { contentDescription = "$title 的任务" },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            Box(contentAlignment = Alignment.BottomEnd) {
                BixPortrait(bot, 40.dp)
                if (active) Box(Modifier.size(13.dp).clip(CircleShape).background(HiveColors.success).border(2.dp, HiveColors.bg, CircleShape))
            }
            Spacer(Modifier.width(6.dp))
            Row(Modifier.weight(1f, fill = false), verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = HiveType.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                Icon(Ic.Chevron, null, tint = HiveColors.ink2, modifier = Modifier.size(16.dp))
            }
        }
        Box(Modifier.width(72.dp), contentAlignment = Alignment.CenterEnd) {
            Row(Modifier.heightIn(min = 48.dp).clip(CircleShape).clickable(role = Role.Button) { menu = true }
                .background(HiveColors.surfaceHigh).border(1.dp, HiveColors.hairline, CircleShape)
                .padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Bot", style = HiveType.bodyStrong, maxLines = 1, modifier = Modifier.weight(1f, false))
                Icon(Ic.Down, null, modifier = Modifier.size(15.dp), tint = HiveColors.ink2)
            }
            DropdownMenu(menu, { menu = false }, containerColor = HiveColors.surface) {
                DropdownMenuItem(text = { Text("Bot  ·  隔离工作区") }, trailingIcon = { Icon(Ic.Check, null) },
                    onClick = { menu = false; openBot(null) })
                DropdownMenuItem(text = { Text("Agent  ·  操作本机") }, leadingIcon = { Icon(Ic.Phone, null) },
                    onClick = { menu = false; UiState.selectAgent(true); go(Screen.Home) })
                HorizontalDivider(color = HiveColors.hairline)
                if (bot != null) {
                    if (bot.bixRoot && store.bots.any { BixRetention.eligible(it) && it.computer == "local" }) {
                        DropdownMenuItem(text = { Text("给子 Bot 发消息") }, leadingIcon = { Icon(Ic.Send, null) },
                            onClick = { menu = false; store.bixRelay.compose(bot.id) })
                    }
                    if (bot.bixRoot && store.bixDelegation.receipts.any { it.ownerId == bot.id }) {
                        DropdownMenuItem(text = { Text("历史派活回执") }, onClick = { menu = false; delegationDesk = true })
                    }
                    DropdownMenuItem(text = { Text("资料与头像") }, onClick = { menu = false; go(Screen.AgentProfile(bot.id)) })
                    options { menu = false }
                }
                DropdownMenuItem(text = { Text("CLI 舱与登录") }, onClick = { menu = false; go(Screen.CliHub) })
                DropdownMenuItem(text = { Text("最近对话") }, onClick = { menu = false; go(Screen.Today) })
            }
        }
    }
    if (tasks) BixActivity(store, bot) { tasks = false }
    if (delegationDesk && bot?.bixRoot == true) BixDelegationDesk(store, bot.id) { delegationDesk = false }
    if (drawer) BixDrawer(store, bot, { drawer = false }, openBot, { drawer = false; go(it) })
    if (!drawer && !tasks && !delegationDesk) {
        val ownerId = bot?.id ?: store.bix?.id.orEmpty()
        val broker = store.bixDelegation
        val pending = broker.profileEditors[ownerId]?.let { broker.profileDrafts[it] }
            ?: broker.profileDrafts.values.firstOrNull { it.ownerId == ownerId && !it.modelProposed }
        val draft = store.bixRelay.drafts[ownerId]?.takeIf { it.ownerId == ownerId }
        val followup = store.bixRelay.followups[ownerId]
        val result = store.bixRelay.results[ownerId]
        when {
            pending != null -> BixProfileReview(store, pending, onSaved = { rosterAfterCreation = true }, onDismiss = {
                broker.profileEditors.remove(ownerId)
                drawer = !pending.modelProposed
            })
            draft != null -> BixRelayReview(draft.id, draft.recipientName, draft.originName, draft.text,
                sending = store.bixRelay.busy[ownerId] == true,
                onConfirm = { store.bixRelay.confirm(ownerId, draft.id) },
                onDismiss = { store.bixRelay.dismiss(ownerId, draft.id) })
            followup != null -> BixRelayFollowupReview(followup,
                onContinue = { target, words -> store.bixRelay.chooseFollowup(ownerId, followup.id, target, words) },
                onDismiss = { store.bixRelay.dismissFollowup(ownerId, followup.id) })
            result != null -> {
                val child = store.bot(result.recipientId)?.takeIf { !it.bixRoot && it.id !in store.changingBots }
                val view: (() -> Unit)? = child?.let { b ->
                    {
                        if (store.bot(b.id)?.let { !it.bixRoot && it.id !in store.changingBots } == true) {
                            store.bixRelay.closeResult(ownerId)
                            openBot(b.id)
                        }
                    }
                }
                BixRelayReceiptDialog(result.recipientName, result.phase, result.detail, view,
                    dismiss = { store.bixRelay.closeResult(ownerId) })
            }
            else -> Unit
        }
    }
}

@Composable
internal fun BixReleaseDialog(store: Store, bot: Bot, dismiss: () -> Unit, done: () -> Unit) {
    var error by remember { mutableStateOf("") }
    val block = store.releaseBlock(bot)
    val waiting = bot.id in store.changingBots
    AlertDialog(
        onDismissRequest = { if (!waiting) dismiss() },
        icon = { BixPortrait(bot, 56.dp) },
        title = { Text("释放「" + bot.name + "」？") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("它会离开列表。30 天内可从「已释放」找回原来的头像、对话和工作区，之后自动清理。云端机器与共享登录不受影响。",
                    style = HiveType.body)
                if (block != null || error.isNotBlank()) Text(block ?: error, style = HiveType.caption, color = HiveColors.danger)
            }
        },
        confirmButton = {
            TextButton(enabled = !waiting && block == null, onClick = {
                store.releaseBot(bot.id) { reason -> if (reason == null) done() else error = reason }
            }) { Text(if (waiting) "正在核对" else "释放", color = if (block == null) HiveColors.danger else HiveColors.ink2) }
        },
        dismissButton = { TextButton(enabled = !waiting, onClick = dismiss) { Text("取消", color = HiveColors.ink) } }
    )
}

@Composable
internal fun BixDrawer(
    store: Store, selected: Bot?, close: () -> Unit,
    open: (String?) -> Unit, go: (Screen) -> Unit
) {
    var archived by rememberSaveable { mutableStateOf(false) }
    var delegationDesk by rememberSaveable { mutableStateOf(false) }
    var createAgent by rememberSaveable { mutableStateOf(false) }
    var release by remember { mutableStateOf<Bot?>(null) }
    var error by remember { mutableStateOf("") }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var status by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    val children = store.bots.filterNot { it.bixRoot || store.bixDelegation.isBusy(it.id) }.sortedByDescending { it.bixTouchedAt }
    val root = store.bix
    LaunchedEffect(children.map { it.id }, archived) {
        while (isActive) {
            now = System.currentTimeMillis()
            if (!archived && CliHub.isReady && children.any { it.isCli }) {
                status = runCatching {
                    BixTasks.cli(store, children).filter { it.active }.groupBy { it.owner }
                        .mapValues { (_, turns) ->
                            (turns.filter { it.status == "approval" }.maxByOrNull { it.at } ?: turns.maxBy { it.at }).statusLabel
                        }
                }.getOrDefault(emptyMap())
            }
            delay(if (archived) 30_000 else 3_500)
        }
    }
    val back = { if (archived) { archived = false; error = "" } else close() }
    if (!delegationDesk && release == null) Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Row(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).widthIn(max = 390.dp).fillMaxHeight()
                .clip(RoundedCornerShape(topEnd = 32.dp, bottomEnd = 32.dp)).background(HiveColors.bg)
                .systemBarsPadding().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (archived) HiveIconButton(Ic.Back, "返回", onClick = back)
                    Text(if (archived) "已释放" else "我的 Bot", style = HiveType.title2, modifier = Modifier.weight(1f))
                    HiveIconButton(Ic.Close, "关闭侧栏", onClick = close)
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(bottom = 24.dp)) {
                    if (archived) {
                        item {
                            Text("释放后保留 30 天。恢复会找回原来的助手和聊天，不会自动开始任务。", style = HiveType.caption)
                            Spacer(Modifier.height(16.dp))
                            if (error.isNotBlank()) Text(error, style = HiveType.caption, color = HiveColors.danger)
                            if (store.releasedBots.isEmpty()) Text("暂时没有已释放的子 Bot", style = HiveType.body)
                        }
                        items(store.releasedBots, key = { "archive:" + it.bot.id }) { e ->
                            val expired = e.expired(now)
                            BixDrawerRow(e.bot, e.bot.name,
                                if (expired) "已过期，等待清理" else "保留至 " + bixDate(e.expiresAt), false, null) {
                                TextButton(enabled = !expired && e.bot.id !in store.changingBots, onClick = {
                                    store.restoreBot(e) { why -> if (why == null) open(e.bot.id) else error = why }
                                }) { Text("恢复") }
                            }
                        }
                    } else {
                        item {
                            BixDrawerRow(root, root?.name ?: "Bix", if (root == null) "配置主 Bot" else "主 Bot",
                                selected == null || selected.bixRoot, { open(null) })
                            Spacer(Modifier.height(18.dp))
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("Agent  ·  " + children.size, style = HiveType.caption, modifier = Modifier.weight(1f))
                                TextButton(onClick = { createAgent = true }) {
                                    Icon(Ic.Add, null, tint = HiveColors.accentInk, modifier = Modifier.size(18.dp))
                                    Text("新建", color = HiveColors.accentInk)
                                }
                            }
                            val proposalOwner = selected?.id ?: root?.id.orEmpty()
                            store.bixDelegation.inlineDraft(proposalOwner)?.let { review ->
                                HiveListRow("核对待创建的子 Bot", "先核对名字和系统提示词",
                                    leading = { Icon(Ic.Info, null, tint = HiveColors.accentInk) }, onClick = {
                                        store.bixDelegation.modelEditor(proposalOwner, review.id)
                                        close()
                                    })
                            }
                            store.bixRelay.drafts[proposalOwner]?.let {
                                HiveListRow("核对子 Bot 转交", it.recipientName,
                                    leading = { Icon(Ic.Send, null, tint = HiveColors.accentInk) }, onClick = close)
                            }
                            val historyCount = store.bixDelegation.receipts.count { it.ownerId == root?.id }
                            if (historyCount > 0) {
                                HiveListRow("历史派活回执", "$historyCount 条记录",
                                    leading = { Icon(Ic.History, null, tint = HiveColors.ink2) },
                                    onClick = { delegationDesk = true })
                            }
                            if (children.isEmpty()) Text("还没有专属 Agent。创建后会直接进入它自己的连续对话。", style = HiveType.caption,
                                modifier = Modifier.padding(vertical = 12.dp))
                        }
                        items(children, key = { it.id }) { b ->
                            val receipt = store.bixDelegation.receipts.firstOrNull { it.ownerId == root?.id && it.childId == b.id }
                            val creation = store.bixDelegation.profileReceipts.firstOrNull { it.childId == b.id && it.byModel }
                            val detail = when {
                                b.id in store.changingBots -> "正在核对状态"
                                store.pendingApprovals.any { it.botId == b.id } -> "等你确认"
                                "bot:" + b.id in store.busy || BixDialogue.workKey(b.id) in store.busy -> "处理中"
                                b.id in status -> status[b.id].orEmpty()
                                b.id in CliAgents.working -> CliAgents.working[b.id].orEmpty()
                                receipt?.phase in setOf("accepted", "queued") -> "有派活回执"
                                receipt != null -> BixReceiptUi.label(receipt.phase)
                                creation != null -> "资料已创建 · 独立对话"
                                b.isCli -> CliParsers.engineLabel(b.engine)
                                else -> b.model.ifBlank { "Key 模式" }
                            }
                            BixDrawerRow(b, b.name, detail, selected?.id == b.id, { if (b.id !in store.changingBots) open(b.id) }) {
                                if (selected?.bixRoot == true && b.computer == "local" && b.cloudMachineId.isBlank() && b.id !in store.changingBots) {
                                    HiveIconButton(Ic.Send, "给" + b.name + "发消息", tint = HiveColors.accentInk) {
                                        if (store.bixRelay.compose(selected.id, b.id)) close()
                                    }
                                }
                                HiveIconButton(Ic.Trash, "释放 " + b.name, tint = HiveColors.ink2, onClick = { release = b })
                            }
                        }
                        item {
                            HorizontalDivider(Modifier.padding(vertical = 14.dp), color = HiveColors.hairline)
                            HiveListRow("已释放", "30 天内可恢复 · " + store.releasedBots.size, leading = { Icon(Ic.History, null, tint = HiveColors.ink2) },
                                onClick = { archived = true })
                            var policy by remember { mutableStateOf(false) }
                            val days = store.releaseDays.value
                            Box {
                                HiveListRow("自动释放", if (days == 0) "关闭" else "连续 $days 天未使用的子 Bot",
                                    leading = { Icon(Ic.Clock, null, tint = HiveColors.ink2) }, onClick = { policy = true })
                                DropdownMenu(policy, { policy = false }, containerColor = HiveColors.surface) {
                                    for (d in BixRetention.options) DropdownMenuItem(
                                        text = { Text(if (d == 0) "关闭" else "闲置 $d 天后释放") },
                                        trailingIcon = { if (days == d) Icon(Ic.Check, null) },
                                        onClick = { policy = false; store.setReleaseDays(d) })
                                }
                            }
                            Text("从开启当天开始计时，跳过使用中或有关联任务的助手。释放后再保留 30 天。", style = HiveType.caption,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                            HorizontalDivider(Modifier.padding(vertical = 14.dp), color = HiveColors.hairline)
                            HiveListRow("创建 API 助手", "自行配置接口和密钥", onClick = { go(Screen.EditBot(null)) })
                            HiveListRow("新建群聊", "邀请多个助手", onClick = { go(Screen.NewGroup) })
                        }
                        items(store.groups, key = { "group:" + it.id }) { group ->
                            HiveListRow(group.name, group.memberIds.size.toString() + " 名成员",
                                leading = { Icon(Ic.Group, null, tint = HiveColors.ink2) }, onClick = { go(Screen.Chat("group:" + group.id)) })
                        }
                    }
                }
            }
            Box(Modifier.width(42.dp).fillMaxHeight().clickable { close() })
        }
    }
    if (delegationDesk && root != null) BixDelegationDesk(store, root.id) { delegationDesk = false }
    release?.let { b ->
        BixReleaseDialog(store, b, { release = null }) {
            release = null
            if (selected?.id == b.id) open(null) else close()
        }
    }
    if (createAgent && !archived && release == null && !delegationDesk) {
        CreateAgentDialog(store, onDismiss = { createAgent = false }) { id ->
            createAgent = false
            open(id)
        }
    }
}

@Composable
private fun BixDrawerRow(
    bot: Bot?, name: String, subtitle: String, selected: Boolean, pick: (() -> Unit)?,
    trailing: @Composable () -> Unit = {}
) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp))
        .background(if (selected) HiveColors.accentSoft else Color.Transparent)
        .then(if (pick != null) Modifier.clickable(role = Role.Button, onClick = pick) else Modifier)
        .padding(vertical = 10.dp, horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        BixPortrait(bot, 47.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(name, style = HiveType.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = HiveType.caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

internal fun bixDate(at: Long): String =
    if (at <= 0) "" else SimpleDateFormat("MM 月 dd 日 HH:mm", Locale.CHINA).format(Date(at))
