package app.opengrok

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * v0.8.0 Hive War Room Screen (多 Bot 实时圆桌指挥室).
 */
@Composable
fun WarRoomScreen(store: Store, go: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var selectedSessionId by remember { mutableStateOf(HiveWarRoom.sessions.firstOrNull()?.id ?: "") }
    var showCreate by remember { mutableStateOf(false) }
    var interjection by remember { mutableStateOf("") }

    val activeSession = HiveWarRoom.sessions.firstOrNull { it.id == selectedSessionId }
        ?: HiveWarRoom.sessions.firstOrNull()

    Column(
        Modifier
            .fillMaxSize()
            .background(Bg)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        HivePageHeader(
            title = "多 Bot 圆桌指挥室",
            bix = BixAction.WarRoom,
            onBack = { go(Screen.Home) },
            trailing = {
                HiveChip("+ 开圆桌", selected = true) { showCreate = true }
            }
        )

        if (HiveWarRoom.sessions.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HiveWarRoom.sessions.forEach { s ->
                    HiveChip(
                        text = "${s.topic.take(12)} · R${s.round}",
                        selected = activeSession?.id == s.id
                    ) { selectedSessionId = s.id }
                }
            }
        }

        if (activeSession == null) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    BixEmptyState(
                        action = BixAction.WarRoom,
                        title = "还没有召开圆桌会议",
                        hint = "挑选 2~5 个不同专长的 Bot 围坐一桌，针对复杂议题多轮互辩，一键钉住共识并派发落地工单"
                    )
                    PillButton("发起第一场多 Bot 圆桌") { showCreate = true }
                }
            }
        } else {
            // Active speaking status banner
            if (HiveWarRoom.running.value) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(HiveColors.accent.copy(alpha = 0.16f))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    BixScene(action = BixAction.WarRoom, compact = true)
                    Text(
                        "正在发言：${HiveWarRoom.activeSpeaker.value.ifBlank { "参会 Bot" }}…",
                        color = HiveColors.accent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // Transcript
            Column(
                Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Topic & Actions Card
                Column(
                    Modifier
                        .fillMaxWidth()
                        .harmonyGlass(thickness = ImmersiveThickness.REGULAR, radius = 20.dp, fallbackBg = Card)
                        .tasteSpecularRim(radius = 20.dp, accent = HiveColors.accent)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(activeSession.topic, color = Fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    val names = activeSession.participantIds.mapNotNull { id -> store.bots.firstOrNull { it.id == id }?.name }
                    Text(
                        "参会席位：${names.ifEmpty { listOf("未指定") }.joinToString(" · ")}  |  第 ${activeSession.round} 轮",
                        color = Sub,
                        fontSize = 11.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                        HiveChip(if (HiveWarRoom.running.value) "讨论中…" else "▶ 推进下一轮", selected = true) {
                            if (!HiveWarRoom.running.value) {
                                scope.launch {
                                    val msg = HiveWarRoom.runRound(store, activeSession.id)
                                    Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        HiveChip("✦ 裁决共识", selected = false) {
                            if (!HiveWarRoom.running.value) {
                                scope.launch {
                                    HiveWarRoom.synthesizeVerdict(store, activeSession.id)
                                    Toast.makeText(ctx, "裁决结论已同步到共享黑板", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        HiveChip("转工单落地", selected = false) {
                            val tk = HiveWarRoom.launchTicketFromVerdict(store, activeSession)
                            Toast.makeText(ctx, "已派发工单 ${tk.id}", Toast.LENGTH_SHORT).show()
                            go(Screen.SuperAgent)
                        }
                        HiveChip("删除会议", selected = false) {
                            HiveWarRoom.deleteSession(activeSession.id)
                            selectedSessionId = HiveWarRoom.sessions.firstOrNull()?.id ?: ""
                        }
                    }
                }

                // Verdict Box if synthesized
                if (activeSession.verdict.isNotBlank()) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(HiveColors.success.copy(alpha = 0.13f))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text("圆桌最终裁决（已同步至共享黑板）", color = BeeGreen, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        Text(activeSession.verdict, color = Fg, fontSize = 13.sp, lineHeight = 19.sp)
                    }
                }

                // Messages
                activeSession.messages.forEach { m ->
                    val isUser = m.speakerId == "user"
                    val isSys = m.speakerId == "system"
                    val accent = when {
                        isUser -> HiveColors.ink2
                        isSys -> HiveColors.accent
                        else -> HiveColors.success
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .tasteMatteCard(radius = 16.dp, accentBorder = if (m.pinned) HiveColors.accent else null)
                            .padding(13.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
                            Text(m.speakerName, color = accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            if (m.round > 0) Text("R${m.round}", color = Sub, fontSize = 11.sp)
                            if (!isSys) {
                                HiveChip(if (m.pinned) "已钉黑板" else "钉黑板", selected = m.pinned) {
                                    val pinned = HiveWarRoom.togglePin(activeSession.id, m.id)
                                    if (pinned) Toast.makeText(ctx, "已钉入跨 Bot 共享黑板", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        Text(m.text, color = Fg, fontSize = 13.sp, lineHeight = 19.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            // User interjection bar
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(Modifier.weight(1f)) {
                    Field("作为总指挥插话引导（可 @Bot 名）", interjection, { interjection = it })
                }
                PillButton("插话") {
                    if (interjection.isNotBlank()) {
                        HiveWarRoom.addUserInterjection(activeSession.id, interjection)
                        interjection = ""
                    }
                }
            }
        }
    }

    if (showCreate) {
        var topic by remember { mutableStateOf("") }
        val picked = remember {
            mutableStateListOf<String>().apply {
                addAll(store.bots.take(3).map { it.id })
            }
        }
        AlertDialog(
            onDismissRequest = { showCreate = false },
            containerColor = Card,
            title = { Text("召开多 Bot 圆桌会议", color = Fg, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Field("圆桌议题", topic, { topic = it }, singleLine = false, minLines = 2)
                    Text("选择参会 Bot（至少 1 个，推荐 2-4 个）：", color = Sub, fontSize = 13.sp)
                    if (store.bots.isEmpty()) {
                        Text("还没有创建 Bot，请先在首页添加 Bot。", color = HiveColors.danger, fontSize = 13.sp)
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                            store.bots.forEach { b ->
                                val on = b.id in picked
                                HiveChip("${if (on) "✓ " else ""}${b.name}", selected = on) {
                                    if (on) picked.remove(b.id) else picked.add(b.id)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (picked.isEmpty()) {
                        Toast.makeText(ctx, "请至少选择 1 个 Bot", Toast.LENGTH_SHORT).show()
                        return@TextButton
                    }
                    val created = HiveWarRoom.createSession(topic, picked.toList())
                    selectedSessionId = created.id
                    showCreate = false
                }) { Text("开会", color = HiveColors.accent) }
            },
            dismissButton = {
                TextButton(onClick = { showCreate = false }) { Text("取消", color = Sub) }
            }
        )
    }
}
