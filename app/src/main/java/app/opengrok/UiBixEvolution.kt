package app.opengrok

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * v0.8.0 Bix Evolution & Holographic Report Screen (Bix 成长档案 · 限定衣橱 · 液态玻璃战报).
 */
@Composable
fun BixEvolutionScreen(store: Store, go: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val snap = BixEvolution.snapshot()
    val accent = Color(snap.tier.accentHex)
    var showPreview by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxSize()
            // v0.9.1: no opaque page fill, the wallpaper shows through
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        HivePageHeader(
            title = "Bix 成长档案",
            bix = BixAction.Done,
            onBack = { go(Screen.Home) },
            trailing = {
                HiveChip("导出战报", selected = true) {
                    BixEvolution.exportAndShareReport(ctx)
                        .onSuccess { Toast.makeText(ctx, it, Toast.LENGTH_LONG).show() }
                        .onFailure { Toast.makeText(ctx, "导出失败：${it.message}", Toast.LENGTH_SHORT).show() }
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
            // Hero Rank Card (Taste Engine v5.1 One Set Piece: specular Liquid Glass + 3D touch tilt)
            Column(
                Modifier
                    .fillMaxWidth()
                    .tasteTouchTilt(maxTiltDeg = 5f, pressScaleTarget = 0.98f) {
                        Toast.makeText(ctx, "Bix · LV.${snap.tier.level} ${snap.tier.title}", Toast.LENGTH_SHORT).show()
                    }
                    .harmonyGlass(thickness = ImmersiveThickness.REGULAR, radius = 24.dp, fallbackBg = Card)
                    .tasteSpecularRim(radius = 24.dp, accent = accent)
                    .padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                BixScene(action = BixAction.Done, compact = false)
                Text(
                    "LV.${snap.tier.level}  ${snap.tier.title}",
                    color = accent,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    if (snap.nextTier != null)
                        "当前 ${snap.xp} XP · 距离「${snap.nextTier.title}」还差 ${(snap.nextTier.minXp - snap.xp).coerceAtLeast(0)} XP"
                    else
                        "当前 ${snap.xp} XP · 已达成创世蜂王满级形态！",
                    color = Sub,
                    fontSize = 13.sp
                )
                // Progress bar
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(HiveColors.hairline)
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(snap.progress.coerceAtLeast(0.05f))
                            .height(10.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(accent)
                    )
                }
            }

            // 8-bit Accessory Wardrobe (synced to all Compose views + Floating Island!)
            HiveSection(
                title = "8-bit Bix 限定配饰衣橱",
                bix = BixAction.Island,
                subtitle = "换装后实时同步至首页、跨屏飞行动画、悬浮灵动蜂巢岛与液态玻璃战报。"
            ) {
                val rows = BixAccessory.entries.chunked(4)
                rows.forEach { rowItems ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                        rowItems.forEach { acc ->
                            val selected = BixPrefs.accessory == acc
                            val earned = BixEvolution.isMilestoneEarned(acc, snap.xp)
                            Box(Modifier.weight(1f)) {
                                HiveChip(
                                    text = if (earned) acc.label else "${acc.label}✦",
                                    selected = selected
                                ) {
                                    BixPrefs.setAccessory(ctx, acc)
                                    Toast.makeText(ctx, "Bix 已换上「${acc.label}」", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                }
            }

            // Rank Ladder
            HiveSection(
                title = "蜂巢段位图鉴",
                bix = BixAction.Briefing,
                subtitle = "工单 +25 · 流水线 +40 · 自造工具 +35 · 圆桌 +30 · 盲测 +20 · 记忆 +12 · 黑板 +10"
            ) {
                BixEvolution.tiers.forEach { tier ->
                    val reached = snap.xp >= tier.minXp
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .tasteMatteCard(radius = 13.dp, accentBorder = if (reached) Color(tier.accentHex) else null)
                            .padding(horizontal = 13.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "LV.${tier.level} ${tier.title}",
                                color = if (reached) Color(tier.accentHex) else Sub,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(tier.unlockHint, color = Sub, fontSize = 11.sp)
                        }
                        Text(
                            if (reached) "已达成" else "${tier.minXp} XP",
                            color = if (reached) BeeGreen else Sub,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            // Live Liquid Glass Report Preview & Export
            HiveSection(
                title = "液态玻璃创世战报卡",
                bix = BixAction.Constellation,
                subtitle = "原生 Canvas 高清渲染 1080×1440 钛金黑曜石战报，一键保存相册并分享。"
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    PillButton(
                        text = if (showPreview) "收起预览" else "实时预览战报",
                        filled = false,
                        modifier = Modifier.weight(1f)
                    ) { showPreview = !showPreview }
                    PillButton(
                        text = "保存并分享 PNG",
                        filled = true,
                        modifier = Modifier.weight(1f)
                    ) {
                        BixEvolution.exportAndShareReport(ctx)
                            .onSuccess { Toast.makeText(ctx, it, Toast.LENGTH_LONG).show() }
                            .onFailure { Toast.makeText(ctx, "导出失败：${it.message}", Toast.LENGTH_SHORT).show() }
                    }
                }
                if (showPreview) {
                    val bmp = remember(snap.xp, BixPrefs.accessory) {
                        BixEvolution.renderReportBitmap(snap, BixPrefs.accessory)
                    }
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "BotHive 创世战报预览",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(0.75f)
                            .clip(RoundedCornerShape(18.dp))
                    )
                }
            }

            Spacer(Modifier.height(18.dp))
        }
    }
}
