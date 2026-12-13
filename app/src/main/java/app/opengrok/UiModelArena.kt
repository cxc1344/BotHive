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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * v0.8.0 Model Blind Arena Screen (多模型同屏盲测擂台).
 */
@Composable
fun ModelArenaScreen(store: Store, go: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var prompt by remember { mutableStateOf("") }
    val pickedIds = remember {
        mutableStateListOf<String>().apply {
            addAll(store.bots.take(2).map { it.id })
        }
    }

    val match = ModelArena.currentMatch.value
    val revealed = match != null && match.winnerLabel.isNotBlank()

    Column(
        Modifier
            .fillMaxSize()
            // v0.9.1: no opaque page fill, the wallpaper shows through
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        HivePageHeader(
            title = "多模型盲测擂台",
            bix = BixAction.Arena,
            onBack = { go(Screen.Home) },
            trailing = {
                if (ModelArena.leaders.isNotEmpty()) {
                    HiveChip("清空战绩", selected = false) {
                        ModelArena.clearHistory()
                        Toast.makeText(ctx, "已重置盲测排行榜", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Setup & Launch Card
            HiveSection(
                title = "匿名出题 · 并发对决",
                bix = BixAction.Arena,
                subtitle = "挑选 2~3 个 Bot 同时盲答同一道题；你先投票选出最佳回答，再揭晓背后的真实模型与延迟！"
            ) {
                if (store.bots.size < 2) {
                    Text("至少需要 2 个已配置的 Bot 才能开启盲测对决。", color = HiveColors.danger, fontSize = 13.sp)
                } else {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        store.bots.forEach { b ->
                            val on = b.id in pickedIds
                            HiveChip("${if (on) "✓ " else ""}${b.name}", selected = on) {
                                if (on) pickedIds.remove(b.id)
                                else if (pickedIds.size < 3) pickedIds.add(b.id)
                                else Toast.makeText(ctx, "单场最多选择 3 位选手", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
                Field("输入盲测题目（如：用 50 字解释量子纠缠）", prompt, { prompt = it }, singleLine = false, minLines = 2)
                PillButton(
                    text = if (ModelArena.running.value) "各位选手正在并发作答…" else "开始匿名对决（${pickedIds.size} 选手）",
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (ModelArena.running.value) return@PillButton
                    if (pickedIds.size < 2) {
                        Toast.makeText(ctx, "请至少勾选 2 个 Bot 参赛", Toast.LENGTH_SHORT).show()
                        return@PillButton
                    }
                    if (prompt.isBlank()) {
                        Toast.makeText(ctx, "请输入测试题目", Toast.LENGTH_SHORT).show()
                        return@PillButton
                    }
                    scope.launch {
                        ModelArena.runBattle(store, prompt, pickedIds.toList())
                    }
                }
            }

            // Active Match Cards
            if (match != null) {
                Text(
                    if (revealed) "揭晓结果 · 胜者：${match.winnerLabel}" else "匿名答卷已就绪 · 点击最满意的选手揭晓身份",
                    color = if (revealed) BeeGreen else HiveColors.accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
                match.slots.forEach { slot ->
                    val isWinner = revealed && slot.label == match.winnerLabel
                    val badgeColor = if (isWinner) HiveColors.accent else HiveColors.ink2
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .tasteMatteCard(radius = 18.dp, accentBorder = if (isWinner) HiveColors.accent else null)
                            .padding(15.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (revealed) "${slot.label} · ${slot.botName} (${slot.modelName})" else "${slot.label} · 身份已隐藏",
                                color = badgeColor,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                "${slot.latencyMs} ms",
                                color = Sub,
                                fontSize = 11.sp
                            )
                        }
                        Text(slot.reply, color = Fg, fontSize = 13.sp, lineHeight = 19.sp)
                        if (!revealed) {
                            PillButton("投 ${slot.label} 为本场最佳", filled = false, modifier = Modifier.fillMaxWidth()) {
                                ModelArena.voteWinner(slot.label)
                                Toast.makeText(ctx, "身份已揭晓！排行榜已更新", Toast.LENGTH_SHORT).show()
                            }
                        } else if (isWinner) {
                            TasteEventBadge("★ 本场盲测冠军", HiveColors.accent)
                        }
                    }
                }
            }

            // Persistent Leaderboard
            HiveSection(
                title = "本地盲测胜率榜",
                bix = BixAction.Briefing,
                subtitle = "你的真实盲投偏好沉淀（本地保存，不上传任何数据）"
            ) {
                if (ModelArena.leaders.isEmpty()) {
                    Text("完成第一场盲测投票后，这里会自动统计各模型胜率与平均耗时。", color = Sub, fontSize = 13.sp)
                } else {
                    ModelArena.leaders.forEachIndexed { idx, entry ->
                        val rate = if (entry.matches == 0) 0 else (entry.wins * 100 / entry.matches)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .tasteMatteCard(radius = 12.dp, accentBorder = if (idx == 0) HiveColors.accent else null)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("#${idx + 1}", color = HiveColors.accent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.padding(horizontal = 4.dp))
                            Column(Modifier.weight(1f)) {
                                Text(entry.key, color = Fg, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                Text("${entry.wins} 胜 / ${entry.matches} 场 · 平均 ${entry.avgLatencyMs} ms", color = Sub, fontSize = 11.sp)
                            }
                            Text("$rate%", color = BeeGreen, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            Spacer(Modifier.height(18.dp))
        }
    }
}
