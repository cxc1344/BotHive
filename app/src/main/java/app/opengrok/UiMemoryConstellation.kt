package app.opengrok

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * v0.8.0 Memory Constellation (交互式蜂巢记忆星图).
 *
 * Pannable & zoomable Titanium Obsidian star-map Canvas unifying:
 *  - MemoryPod records (golden stars)
 *  - HiveBlackboard notes (cyan relay nodes)
 *  - SuperAgent tickets (volt mission beacons)
 *  - HivePipeline runs (coral multi-stage clusters)
 *  - HiveForge tools (emerald forge nodes)
 * With golden semantic links, tap-to-inspect Liquid Glass bottom card, and an orbiting 8-bit Bix firefly.
 */
private enum class StarKind(val label: String, val color: Color) {
    ALL("全部星域", HiveColors.accent),
    MEMORY("记忆档案", HiveColors.accent),
    BOARD("共享黑板", HiveColors.ink2),
    TICKET("调度工单", HiveColors.accent),
    PIPELINE("接力流水线", HiveColors.danger),
    FORGE("自造工具", HiveColors.success)
}

private data class StarNode(
    val id: String,
    val title: String,
    val detail: String,
    val tag: String,
    val kind: StarKind,
    val normX: Float, // -1..1
    val normY: Float, // -1..1
    val radius: Float,
    val deletableMemoryId: String? = null
)

@Composable
fun MemoryConstellationScreen(store: Store, go: (Screen) -> Unit, embedded: Boolean = false) {
    var filter by remember { mutableStateOf(StarKind.ALL) }
    var scale by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var selected by remember { mutableStateOf<StarNode?>(null) }

    // Build live star catalog from all Hive stores
    val allNodes = remember(
        MemoryPod.records.size,
        HiveBlackboard.notes.size,
        SuperAgent.tickets.size,
        HivePipeline.pipelines.size,
        HiveForge.tools.size
    ) {
        val list = mutableListOf<StarNode>()
        fun addRing(items: List<Triple<String, String, String>>, kind: StarKind, ringRadius: Float, phaseOffset: Double, delIds: List<String?> = emptyList()) {
            val n = items.size.coerceAtLeast(1)
            items.forEachIndexed { i, (id, title, detail) ->
                val angle = phaseOffset + (2.0 * PI * i / n)
                val jitter = ((id.hashCode() and 0xFF) / 255f - 0.5f) * 0.14f
                val r = (ringRadius + jitter).coerceIn(0.16f, 0.90f)
                list.add(
                    StarNode(
                        id = id,
                        title = title,
                        detail = detail,
                        tag = kind.label,
                        kind = kind,
                        normX = (cos(angle) * r).toFloat(),
                        normY = (sin(angle) * r).toFloat(),
                        radius = if (kind == StarKind.PIPELINE) 15f else 11.5f,
                        deletableMemoryId = delIds.getOrNull(i)
                    )
                )
            }
        }
        addRing(
            MemoryPod.records.map { Triple("mem_${it.id}", it.content.take(26), "分类：${it.category.label} · 置信：${it.confidence.label}\n来源：${it.source}\n\n${it.content}") },
            StarKind.MEMORY, 0.36f, 0.2,
            MemoryPod.records.map { it.id }
        )
        addRing(
            HiveBlackboard.notes.map { Triple("brd_${it.key}", it.key, "标签：${it.tag} · 写入者：${it.authorBotId}\n\n${it.value}") },
            StarKind.BOARD, 0.58f, 0.9
        )
        addRing(
            SuperAgent.tickets.map { Triple("tk_${it.id}", "${it.id} ${it.title}", "状态：${it.status.label} · 负责人：${it.ownerBotId}\n检查点：${it.checkpoints.lastOrNull() ?: "无"}") },
            StarKind.TICKET, 0.74f, 1.7
        )
        addRing(
            HivePipeline.pipelines.map { p ->
                val done = p.stages.count { it.status == StageStatus.DONE }
                Triple("pl_${p.id}", p.title, "模板：${p.title} · 进度：$done/${p.stages.size}\n目标：${p.goal}")
            },
            StarKind.PIPELINE, 0.24f, 2.4
        )
        addRing(
            HiveForge.tools.map { Triple("fg_${it.id}", "forge_${it.name}", "类型：${it.kind.label} · 调用次数：${it.calls}\n${it.description}") },
            StarKind.FORGE, 0.84f, 3.1
        )
        list
    }

    val visibleNodes = remember(allNodes, filter) {
        if (filter == StarKind.ALL) allNodes else allNodes.filter { it.kind == filter }
    }

    val inf = rememberInfiniteTransition(label = "constellation")
    val orbit by inf.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(9000, easing = LinearEasing), RepeatMode.Restart),
        label = "bix-orbit"
    )
    val pulse by inf.animateFloat(
        initialValue = 0.65f,
        targetValue = 1.15f,
        animationSpec = infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Reverse),
        label = "star-pulse"
    )

    Column(
        Modifier
            .fillMaxSize()
            .background(Bg)
            .then(if (embedded) Modifier else Modifier.statusBarsPadding().navigationBarsPadding())
    ) {
        // v0.9.0: embedded in the 记忆 tab's「星图」segment the tab provides the header.
        if (!embedded) HivePageHeader(
            title = "蜂巢记忆星图",
            bix = BixAction.Constellation,
            onBack = { go(Screen.Home) },
            trailing = {
                HiveChip("归位", selected = false) {
                    scale = 1f
                    pan = Offset.Zero
                    selected = null
                }
            }
        )

        // Filter row
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StarKind.entries.forEach { k ->
                val count = if (k == StarKind.ALL) allNodes.size else allNodes.count { it.kind == k }
                HiveChip("${k.label} $count", selected = filter == k) {
                    filter = k
                    selected = null
                }
            }
        }

        // Interactive Star-Map Canvas
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(24.dp))
                .harmonyGlass(thickness = ImmersiveThickness.REGULAR, radius = 24.dp, fallbackBg = Card)
                .tasteSpecularRim(radius = 24.dp, accent = HiveColors.ink2)
        ) {
            var canvasSize by remember { mutableStateOf(Offset(1f, 1f)) }

            Canvas(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTransformGestures { _, drag, zoom, _ ->
                            scale = (scale * zoom).coerceIn(0.65f, 2.8f)
                            pan = Offset(
                                (pan.x + drag.x).coerceIn(-600f, 600f),
                                (pan.y + drag.y).coerceIn(-600f, 600f)
                            )
                        }
                    }
                    .pointerInput(visibleNodes, scale, pan) {
                        detectTapGestures { tap ->
                            val cx = size.width * 0.5f + pan.x
                            val cy = size.height * 0.5f + pan.y
                            val spread = minOf(size.width, size.height) * 0.44f * scale
                            var best: StarNode? = null
                            var bestDist = 48f * density
                            visibleNodes.forEach { n ->
                                val sx = cx + n.normX * spread
                                val sy = cy + n.normY * spread
                                val d = hypot(tap.x - sx, tap.y - sy)
                                if (d < bestDist) {
                                    bestDist = d
                                    best = n
                                }
                            }
                            selected = best
                        }
                    }
            ) {
                canvasSize = Offset(size.width, size.height)
                val cx = size.width * 0.5f + pan.x
                val cy = size.height * 0.5f + pan.y
                val spread = minOf(size.width, size.height) * 0.44f * scale

                // Radial nebula glow
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(HiveColors.accent.copy(alpha = 0.10f), Color.Transparent),
                        center = Offset(cx, cy),
                        radius = spread * 1.15f
                    ),
                    radius = spread * 1.15f,
                    center = Offset(cx, cy)
                )

                // Concentric hexagonal hive rings
                listOf(0.28f, 0.54f, 0.80f).forEach { frac ->
                    val r = spread * frac
                    val path = Path()
                    for (k in 0..5) {
                        val ang = (PI / 3.0) * k - PI / 6.0
                        val px = cx + (cos(ang) * r).toFloat()
                        val py = cy + (sin(ang) * r).toFloat()
                        if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    }
                    path.close()
                    drawPath(path, color = HiveColors.hairline, style = Stroke(width = 1.2.dp.toPx()))
                }

                // Semantic constellation links (center hub + same-cluster neighbors)
                visibleNodes.forEachIndexed { idx, node ->
                    val p1 = Offset(cx + node.normX * spread, cy + node.normY * spread)
                    drawLine(
                        color = node.kind.color.copy(alpha = 0.16f),
                        start = Offset(cx, cy),
                        end = p1,
                        strokeWidth = 1.dp.toPx()
                    )
                    if (idx + 1 < visibleNodes.size) {
                        val next = visibleNodes[idx + 1]
                        if (next.kind == node.kind) {
                            val p2 = Offset(cx + next.normX * spread, cy + next.normY * spread)
                            drawLine(
                                color = node.kind.color.copy(alpha = 0.30f),
                                start = p1,
                                end = p2,
                                strokeWidth = 1.3.dp.toPx()
                            )
                        }
                    }
                }

                // Core Hive Nucleus
                drawCircle(HiveColors.accent.copy(alpha = 0.2f), radius = 22.dp.toPx() * pulse, center = Offset(cx, cy))
                drawCircle(HiveColors.accent, radius = 7.dp.toPx(), center = Offset(cx, cy))

                // Orbiting 8-bit Bix Firefly
                val bx = cx + cos(orbit) * spread * 0.44f
                val by = cy + sin(orbit) * spread * 0.44f
                drawCircle(HiveColors.accent.copy(alpha = 0.27f), radius = 13.dp.toPx(), center = Offset(bx, by))
                drawCircle(HiveColors.accent, radius = 4.5.dp.toPx(), center = Offset(bx, by))

                // Star Nodes
                visibleNodes.forEach { n ->
                    val pos = Offset(cx + n.normX * spread, cy + n.normY * spread)
                    val isSel = selected?.id == n.id
                    val glowR = (if (isSel) n.radius * 2.4f else n.radius * 1.5f) * pulse
                    drawCircle(
                        color = n.kind.color.copy(alpha = if (isSel) 0.38f else 0.18f),
                        radius = glowR,
                        center = pos
                    )
                    drawCircle(
                        color = n.kind.color,
                        radius = if (isSel) n.radius * 1.15f else n.radius * 0.72f,
                        center = pos
                    )
                    if (isSel) {
                        drawCircle(
                            color = HiveColors.ink,
                            radius = n.radius * 1.65f,
                            center = pos,
                            style = Stroke(width = 2.dp.toPx())
                        )
                    }
                }
            }

            // Floating Legend Pill top-left
            Row(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(HiveColors.surface.copy(alpha = 0.8f))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(HiveColors.accent))
                Text(
                    "双指缩放 · 拖拽漫游 · 点击星点查看（共 ${visibleNodes.size} 颗星）",
                    color = Sub,
                    fontSize = 11.sp
                )
            }

            if (visibleNodes.isEmpty()) {
                Box(Modifier.align(Alignment.Center).padding(24.dp)) {
                    BixEmptyState(
                        action = BixAction.Constellation,
                        title = "这片星域还是空的",
                        hint = "创建记忆档案、共享黑板、工单或自造工具后，它们会自动在这里点亮星图"
                    )
                }
            }
        }

        // Selected Star Inspector Card
        val cur = selected
        if (cur != null) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .tasteMatteCard(radius = 20.dp, accentBorder = cur.kind.color)
                    .padding(15.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(10.dp).clip(CircleShape).background(cur.kind.color))
                    Text(cur.title, color = Fg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(cur.tag, color = cur.kind.color, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                }
                Text(cur.detail, color = Sub, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 5, overflow = TextOverflow.Ellipsis)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (cur.deletableMemoryId != null) {
                        HiveChip("删除此记忆", selected = false) {
                            MemoryPod.delete(cur.deletableMemoryId)
                            selected = null
                        }
                    }
                    if (cur.kind == StarKind.FORGE) {
                        HiveChip("去工具工坊", selected = true) { go(Screen.HiveForge) }
                    } else if (cur.kind == StarKind.TICKET || cur.kind == StarKind.PIPELINE) {
                        HiveChip("去 Super-Agent", selected = true) { go(Screen.SuperAgent) }
                    }
                    Spacer(Modifier.weight(1f))
                    HiveChip("收起", selected = false) { selected = null }
                }
            }
        } else {
            Spacer(Modifier.height(6.dp))
        }
    }
}
