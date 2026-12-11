package app.opengrok

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * v0.8.0 Hive Forge Screen (蜂巢自造工具工坊).
 * Lets the user forge, toggle, delete, and live-test custom tools that are immediately available
 * to all Bots and the Device Agent as `forge_<name>`.
 */
@Composable
fun HiveForgeScreen(store: Store, go: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var showCreate by remember { mutableStateOf(false) }
    var testTool by remember { mutableStateOf<ForgeTool?>(null) }
    var runningTest by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf("") }

    Column(
        Modifier
            .fillMaxSize()
            .background(Bg)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        HivePageHeader(
            title = "蜂巢工具工坊",
            bix = BixAction.Forge,
            onBack = { go(Screen.Home) },
            trailing = {
                HiveChip("+ 锻造工具", selected = true) { showCreate = true }
            }
        )

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            HiveSection(
                title = "热插拔自造工具（Agent 自动可调用）",
                bix = BixAction.Forge,
                subtitle = "这里锻造的工具会实时注册为 forge_<名称> 供全蜂巢 Bot 调用，并受权限与哨兵保护；Bot 也能通过 forge_create 自主造工具。"
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    val enabledCount = HiveForge.tools.count { it.enabled }
                    val totalCalls = HiveForge.tools.sumOf { it.calls }
                    ForgeStatTile("已启用工具", "$enabledCount / ${HiveForge.tools.size}", Color(0xFFC8FF00), Modifier.weight(1f))
                    ForgeStatTile("累计调用", "$totalCalls 次", Color(0xFF5CE1E6), Modifier.weight(1f))
                }
            }

            if (HiveForge.tools.isEmpty()) {
                BixEmptyState(
                    action = BixAction.Forge,
                    title = "工坊里还没有自造工具",
                    hint = "点击右上角「+ 锻造工具」，用 {{参数}} 语法就能做出沙盒脚本、HTTP 探测或模板工具"
                )
            } else {
                HiveForge.tools.forEach { tool ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .tasteMatteCard(radius = 18.dp, accentBorder = if (tool.enabled) Color(0xFFC8FF00) else null)
                            .padding(15.dp),
                        verticalArrangement = Arrangement.spacedBy(9.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(tool.title, color = Fg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                                    TasteEventBadge(tool.kind.label, Color(0xFFFFD166))
                                }
                                Text(
                                    "forge_${tool.name} · 调用 ${tool.calls} 次",
                                    color = BeeGreen,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            LiquidSwitch(checked = tool.enabled, onCheckedChange = { HiveForge.toggle(tool.id) })
                        }
                        if (tool.description.isNotBlank()) {
                            Text(tool.description, color = Sub, fontSize = 12.sp, lineHeight = 17.sp)
                        }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF0E1015))
                                .padding(10.dp)
                        ) {
                            Text(
                                tool.body,
                                color = Color(0xFFD6DAE3),
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (tool.params.isNotEmpty()) {
                            Text(
                                "参数槽位：${tool.params.joinToString("  ") { "{{$it}}" }}",
                                color = Color(0xFF5CE1E6),
                                fontSize = 11.sp
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            HiveChip("试跑测试", selected = true) {
                                testResult = tool.lastOutput
                                testTool = tool
                            }
                            Spacer(Modifier.weight(1f))
                            HiveChip("删除", selected = false) {
                                HiveForge.delete(tool.id)
                                Toast.makeText(ctx, "已移除工具 forge_${tool.name}", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(18.dp))
        }
    }

    if (showCreate) {
        var name by remember { mutableStateOf("") }
        var title by remember { mutableStateOf("") }
        var desc by remember { mutableStateOf("") }
        var body by remember { mutableStateOf("") }
        var kind by remember { mutableStateOf(ForgeToolKind.SHELL) }

        AlertDialog(
            onDismissRequest = { showCreate = false },
            containerColor = Card,
            title = { Text("锻造新工具", color = Fg, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ForgeToolKind.entries.forEach { k ->
                            HiveChip(k.label, selected = kind == k) { kind = k }
                        }
                    }
                    Field("英文标识（如 weather_check）", name, { name = it })
                    Field("显示名称", title, { title = it })
                    Field("功能说明（给 Agent 看）", desc, { desc = it })
                    Field(
                        label = when (kind) {
                            ForgeToolKind.SHELL -> "Shell 命令（支持 {{参数}}）"
                            ForgeToolKind.HTTP -> "URL（可加 POST 前缀，支持 {{参数}}）"
                            ForgeToolKind.TEMPLATE -> "模板内容（支持 {{参数}}）"
                        },
                        value = body,
                        onChange = { body = it },
                        singleLine = false,
                        minLines = 3
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (body.isBlank()) {
                        Toast.makeText(ctx, "请填写工具执行体", Toast.LENGTH_SHORT).show()
                        return@TextButton
                    }
                    val created = HiveForge.createOrUpdate(
                        name = name.ifBlank { title.ifBlank { "tool_${System.currentTimeMillis() % 1000}" } },
                        title = title,
                        description = desc,
                        kind = kind,
                        body = body
                    )
                    Toast.makeText(ctx, "已热注册 forge_${created.name}", Toast.LENGTH_SHORT).show()
                    showCreate = false
                }) { Text("锻造并注册", color = Color(0xFFFFD166)) }
            },
            dismissButton = {
                TextButton(onClick = { showCreate = false }) { Text("取消", color = Sub) }
            }
        )
    }

    val activeTest = testTool
    if (activeTest != null) {
        val paramValues = remember(activeTest.id) { mutableStateMapOf<String, String>() }
        AlertDialog(
            onDismissRequest = { if (!runningTest) testTool = null },
            containerColor = Card,
            title = { Text("试跑 · ${activeTest.title}", color = Fg) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.verticalScroll(rememberScrollState())) {
                    activeTest.params.forEach { p ->
                        Field("参数 $p", paramValues[p].orEmpty(), { paramValues[p] = it })
                    }
                    if (runningTest) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            BixScene(action = BixAction.Forge, compact = true)
                            Text("正在执行 forge_${activeTest.name}…", color = Color(0xFFFFD166), fontSize = 12.sp)
                        }
                    } else if (testResult.isNotBlank()) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF0E1015))
                                .padding(10.dp)
                        ) {
                            Text(testResult, color = Fg, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !runningTest,
                    onClick = {
                        runningTest = true
                        scope.launch {
                            val botId = store.bots.firstOrNull()?.id ?: "forge_default"
                            testResult = HiveForge.execute(ctx, botId, activeTest, paramValues.toMap())
                            runningTest = false
                        }
                    }
                ) { Text(if (runningTest) "执行中…" else "立即试跑", color = Color(0xFFC8FF00)) }
            },
            dismissButton = {
                TextButton(enabled = !runningTest, onClick = { testTool = null }) { Text("关闭", color = Sub) }
            }
        )
    }
}

@Composable
private fun ForgeStatTile(label: String, value: String, accent: Color, modifier: Modifier = Modifier) {
    Column(
        modifier
            .tasteMatteCard(radius = 14.dp, accentBorder = accent)
            .padding(13.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(label, color = Sub, fontSize = 11.sp)
        Text(value, color = accent, fontSize = 18.sp, fontWeight = FontWeight.Bold)
    }
}
