package app.opengrok

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun BixDialogueSettings(store: Store, bot: Bot, dismiss: () -> Unit) {
    var selected by rememberSaveable(bot.id) { mutableStateOf(bot.bixDialogueProvider) }
    var model by rememberSaveable(bot.id) { mutableStateOf(bot.bixDialogueModel) }
    var error by rememberSaveable(bot.id) { mutableStateOf("") }
    val ready = store.providers.filter { p ->
        p.apiKey.isNotBlank() && runCatching {
            ApiEndpoint.validate(bot.copy(baseUrl = p.baseUrl, allowInsecureHttp = p.allowInsecureHttp))
        }.isSuccess
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("配置独立对话模型") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("对话模型只收当前聊天的文字，不执行工具。任务仍交给你选好的任务模型。", style = HiveType.body)
                HiveChipPill(if (bot.isCli) "沿用当前 CLI · 按队列" else "沿用当前 API · 聊天任务分开",
                    selected.isBlank(), onClick = { selected = ""; error = "" })
                if (!bot.isCli) HiveChipPill("不分流 · 直接用原 API", selected == BixDialogueConfig.OFF,
                    onClick = { selected = BixDialogueConfig.OFF; error = "" })
                if (ready.isEmpty()) Text("没有其他可用的 API 服务商。先在服务商设置里保存 Key。", style = HiveType.caption)
                for (p in ready) HiveChipPill(p.name, selected == p.id, onClick = { selected = p.id; error = "" })
                if (selected.isNotBlank() && selected != BixDialogueConfig.OFF) {
                    OutlinedTextField(model, { model = it.take(160); error = "" }, label = { Text("服务商的模型名") },
                        singleLine = true, modifier = Modifier.fillMaxWidth())
                    Text("普通 Chat Completions 配置无法可靠核实思考强度，不会发送未经确认的设置。", style = HiveType.caption)
                }
                if (error.isNotBlank()) Text(error, color = HiveColors.danger, style = HiveType.caption)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val fresh = store.bot(bot.id) ?: return@TextButton
                val separate = selected.isNotBlank() && selected != BixDialogueConfig.OFF
                if (separate && (ready.none { it.id == selected } || model.isBlank() || model.any(Char::isISOControl))) {
                    error = "请选择已有服务商并填写模型名"; return@TextButton
                }
                if (store.saveBot(fresh.copy(bixDialogueProvider = selected, bixDialogueModel = if (separate) model.trim() else ""))) dismiss()
                else error = "暂时不能保存"
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } }
    )
}

@Composable
internal fun BixKeyTaskSettings(store: Store, bot: Bot, dismiss: () -> Unit) {
    var model by rememberSaveable(bot.id) { mutableStateOf(bot.bixTaskModel.ifBlank { bot.model }) }
    var error by rememberSaveable(bot.id) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("API 任务型号") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("沿用这个 Bot 已配置的接口和 Key，不更换服务商。", style = HiveType.caption)
                OutlinedTextField(model, { model = it.take(160); error = false }, label = { Text("具体型号") },
                    singleLine = true, isError = error, modifier = Modifier.fillMaxWidth())
                Text("这个接口没有可信的强度选项，使用提供方默认设置。", style = HiveType.caption)
            }
        },
        confirmButton = { TextButton(onClick = {
            if (store.bixDialogue.chooseKeyTaskModel(bot.id, model)) dismiss() else error = true
        }) { Text("保存") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } }
    )
}

/** Editing copies text into the composer. It never touches the original Msg or launches a turn. */
@Composable
internal fun BixEditAsNewDraft(text: String, hasOldDraft: Boolean, onCancel: () -> Unit, onUse: (String) -> Unit) {
    var copy by rememberSaveable(text) { mutableStateOf(text) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("编辑为新消息") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("原消息、已执行工具和之前的对话都会保留。放到输入框后，由你再点发送。",
                    style = HiveType.caption)
                if (hasOldDraft) Text("当前草稿先保留为备份，可以随时恢复。", style = HiveType.caption)
                OutlinedTextField(copy, { copy = it }, label = { Text("新消息草稿") }, maxLines = 6,
                    modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(enabled = copy.isNotBlank(), onClick = { onUse(copy) }) { Text("放到输入框") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } }
    )
}
