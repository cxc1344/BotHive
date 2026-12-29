package app.opengrok

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.opengrok.liquid.glassPress

/** Opaque, app-validated selections. This UI does not probe engines or infer capabilities. */
internal data class BixComposerChoice(val id: String, val label: String, val detail: String = "")

internal data class BixComposerModelLane(
    val options: List<BixComposerChoice> = emptyList(),
    val selectedId: String? = null,
    val selectedLabel: String = "",
    val efforts: List<BixComposerChoice> = emptyList(),
    val selectedEffortId: String? = null,
    val emptyText: String = ""
) {
    val currentLabel: String get() = selectedLabel.ifBlank {
        options.firstOrNull { it.id == selectedId }?.label.orEmpty().ifBlank { "未选择" }
    }

    /** No configuration is inferred from an extra label provided by the caller. */
    val effortLabel: String? get() =
        efforts.firstOrNull { it.id == selectedEffortId }?.label
            ?: if (efforts.isNotEmpty()) "默认强度" else null
}

internal data class BixComposerModelSpec(
    val dialogue: BixComposerModelLane = BixComposerModelLane(),
    val task: BixComposerModelLane = BixComposerModelLane()
)

/**
 * Composer model selectors live in the page overlay rather than a native popup window: the same
 * [floatingGlass] compositor can sample the conversation underneath the model panel and rail.
 * Passing the input as [composer] puts the expanded panel above it, with both arrows still below.
 */
@Composable
internal fun BixComposerModels(
    spec: BixComposerModelSpec,
    onDialogue: (String) -> Unit,
    onTask: (String) -> Unit,
    onDialogueEffort: (String) -> Unit,
    onTaskEffort: (String) -> Unit,
    modifier: Modifier = Modifier,
    composer: @Composable (() -> Unit)? = null
) {
    var open by rememberSaveable { mutableStateOf(false) }
    var taskPanel by rememberSaveable { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val close = {
        focus.clearFocus()
        open = false
    }
    BackHandler(open, onBack = close)
    fun toggle(task: Boolean) {
        if (open && taskPanel == task) close()
        else {
            focus.clearFocus()
            taskPanel = task
            open = true
        }
    }

    Column(modifier.fillMaxWidth()) {
        val speed = if (GlassStyle.motionEnabled) GlassMotion.ms(180) else 0
        AnimatedVisibility(
            visible = open,
            enter = fadeIn(tween(speed)) + expandVertically(tween(speed), expandFrom = Alignment.Bottom),
            exit = fadeOut(tween(speed)) + shrinkVertically(tween(speed), shrinkTowards = Alignment.Bottom)
        ) {
            // Independent search and scroll state for each lane; do not carry a search term over.
            key(taskPanel) {
                BixModelGlassPanel(
                    lane = if (taskPanel) spec.task else spec.dialogue,
                    task = taskPanel,
                    selectModel = if (taskPanel) onTask else onDialogue,
                    selectEffort = if (taskPanel) onTaskEffort else onDialogueEffort,
                    close = close
                )
            }
        }
        composer?.invoke()
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 6.dp)
                .height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BixModelGlassPill(spec.dialogue, false, open && !taskPanel, Modifier.weight(1f)) { toggle(false) }
            BixModelGlassPill(spec.task, true, open && taskPanel, Modifier.weight(1f)) { toggle(true) }
        }
    }
}

private fun bixLaneTitle(task: Boolean) = if (task) "任务模型" else "对话模型"

@Composable
private fun BixModelGlassPill(
    lane: BixComposerModelLane,
    task: Boolean,
    expanded: Boolean,
    modifier: Modifier,
    onOpen: () -> Unit
) {
    val title = bixLaneTitle(task)
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(if (GlassStyle.motionEnabled) GlassMotion.ms(140) else 0),
        label = "bix-model-chevron"
    )
    val effortLabel = lane.effortLabel
    val titleInk = if (expanded) HiveColors.accentInk else HiveColors.ink2
    Column(
        modifier.fillMaxHeight().heightIn(min = 52.dp)
            .floatingGlass(
                thickness = ImmersiveThickness.THICK,
                radius = 21.dp,
                tint = if (expanded) HiveColors.accent.copy(alpha = 0.13f) else Color.Transparent,
                glowBoost = if (expanded) 0.35f else 0.08f
            )
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = title
                stateDescription = listOfNotNull(lane.currentLabel,
                    effortLabel?.let { if (it == "默认强度") it else "思考强度：$it" },
                    if (expanded) "已展开" else null).joinToString("，")
            }
            .glassPress(swell = 0.045f, motion = { GlassStyle.motionEnabled })
            .hivePress(onClick = onOpen)
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(if (task) Ic.Bolt else Ic.ChatBubbles, null, tint = titleInk, modifier = Modifier.size(13.dp))
            Text(title, style = HiveType.micro.copy(color = titleInk),
                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (effortLabel != null) {
                Text(if (effortLabel == "默认强度") effortLabel else "强度 · $effortLabel",
                    style = HiveType.micro.copy(color = titleInk), modifier = Modifier.widthIn(max = 64.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(Ic.Down, null, tint = titleInk, modifier = Modifier.size(14.dp).rotate(rotation))
        }
        Text(lane.currentLabel, style = HiveType.bodyStrong,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun BixModelGlassPanel(
    lane: BixComposerModelLane,
    task: Boolean,
    selectModel: (String) -> Unit,
    selectEffort: (String) -> Unit,
    close: () -> Unit
) {
    val title = bixLaneTitle(task)
    var query by rememberSaveable { mutableStateOf("") }
    val modelOptions = lane.options.distinctBy { it.id }
    val efforts = lane.efforts.distinctBy { it.id }
    val hasSearch = modelOptions.size > 8
    val term = if (hasSearch) query.trim() else ""
    val matches = if (term.isEmpty()) modelOptions else modelOptions.filter {
        it.label.contains(term, ignoreCase = true) || it.detail.contains(term, ignoreCase = true)
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).heightIn(max = 360.dp)
            .floatingGlass(thickness = ImmersiveThickness.ULTRA_THICK, radius = 26.dp,
                tint = HiveColors.accent.copy(alpha = 0.035f), fallbackBg = HiveColors.glassVeil, glowBoost = 0.28f)
            .testTag(if (task) "bix-task-model-panel" else "bix-dialogue-model-panel")
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, top = 10.dp, end = 7.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp)
        ) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(
                    Brush.linearGradient(listOf(HiveColors.accentSoft, HiveColors.surfaceHigh.copy(alpha = 0.42f)))
                ),
                contentAlignment = Alignment.Center
            ) {
                Icon(if (task) Ic.Bolt else Ic.ChatBubbles, null,
                    tint = HiveColors.accentInk, modifier = Modifier.size(19.dp))
            }
            Column(Modifier.weight(1f)) {
                Text("选择$title", style = HiveType.headline, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (task) "用于新任务，不改正在跑的任务" else "用于接下来的对话回复",
                    style = HiveType.caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            HiveIconButton(Ic.Close, "关闭$title", tint = HiveColors.ink2, onClick = close)
        }

        if (hasSearch) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp).heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(14.dp)).background(HiveColors.surfaceHigh.copy(alpha = 0.58f))
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Ic.Search, null, tint = HiveColors.ink2, modifier = Modifier.size(17.dp))
                BasicTextField(
                    value = query, onValueChange = { query = it.take(100) }, singleLine = true,
                    textStyle = HiveType.body, cursorBrush = SolidColor(HiveColors.accent), modifier = Modifier.weight(1f)
                        .semantics { contentDescription = "搜索$title" },
                    decorationBox = { field ->
                        Box { if (query.isEmpty()) Text("搜索模型", style = HiveType.caption); field() }
                    }
                )
            }
        }

        LazyColumn(
            Modifier.fillMaxWidth().weight(1f, fill = false),
            contentPadding = PaddingValues(start = 11.dp, end = 11.dp, top = 2.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            if (efforts.isNotEmpty()) {
                item("effort-heading") {
                    Text("思考强度", style = HiveType.caption.copy(color = HiveColors.ink),
                        modifier = Modifier.padding(start = 7.dp, top = 8.dp, bottom = 3.dp))
                }
                item("efforts") {
                    BixEffortChips(efforts, lane.selectedEffortId, selectEffort)
                }
            } else if (lane.selectedId != null || lane.selectedLabel.isNotBlank()) {
                item("effort-unavailable") {
                    Text("当前模型未提供可调强度", style = HiveType.caption,
                        modifier = Modifier.padding(start = 7.dp, top = 5.dp, bottom = 4.dp))
                }
            }
            if (modelOptions.isNotEmpty()) {
                item("model-heading") {
                    Text("可用模型", style = HiveType.caption,
                        modifier = Modifier.padding(start = 7.dp, top = 7.dp, bottom = 3.dp))
                }
            }
            if (matches.isEmpty()) {
                item("empty") {
                    Text(
                        if (term.isNotEmpty()) "没有匹配的模型" else lane.emptyText.ifBlank { "暂无可用模型" },
                        style = HiveType.caption,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp)
                    )
                }
            }
            items(matches, key = { "model:${it.id}" }) { option ->
                BixGlassModelOption(option, option.id == lane.selectedId) { selectModel(option.id) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BixEffortChips(
    efforts: List<BixComposerChoice>,
    selectedId: String?,
    select: (String) -> Unit
) {
    FlowRow(
        Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        efforts.forEach { item ->
            val chosen = item.id == selectedId
            Box(
                Modifier.heightIn(min = HiveSpace.touch).clip(RoundedCornerShape(15.dp))
                    .background(if (chosen) HiveColors.accentSoft else HiveColors.surfaceHigh.copy(alpha = 0.62f))
                    .selectable(selected = chosen, role = Role.RadioButton) { select(item.id) }
                    .padding(horizontal = 13.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(item.label, style = HiveType.caption.copy(color = if (chosen) HiveColors.accentInk else HiveColors.ink))
            }
        }
    }
}

@Composable
private fun BixGlassModelOption(option: BixComposerChoice, selected: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = HiveSpace.touch).clip(RoundedCornerShape(14.dp))
            .background(if (selected) HiveColors.accentSoft else Color.Transparent)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 11.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(option.label, style = HiveType.bodyStrong, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (option.detail.isNotBlank()) {
                Text(option.detail, style = HiveType.caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (selected) Icon(Ic.Check, null, tint = HiveColors.accentInk, modifier = Modifier.size(18.dp))
    }
}
