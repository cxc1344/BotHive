package app.opengrok

import androidx.compose.foundation.gestures.scrollBy

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import app.opengrok.liquid.liquidSource
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import app.opengrok.ThemeAccent
import app.opengrok.ThemeAccentDeep

// v0.9.0「瘦身」: the legacy palette names (~230 call sites) now forward to the theme-aware
// tokens in DesignSystem.kt, so dark / light follow the system and every screen recolours live.
val Bg: Color get() = HiveColors.bg
val Card: Color get() = HiveColors.surface
val Line: Color get() = HiveColors.hairline
val Fg: Color get() = HiveColors.ink
val Sub: Color get() = HiveColors.ink2
val Honey: Color get() = ThemeColor.currentColor
val HoneyDeep: Color get() = ThemeColor.currentDeep
val HoneyPale: Color get() = ThemeColor.currentPale
/** Ink on accent fills (near-black on every accent preset). */
val Ink: Color get() = HiveColors.onAccent
val BeeGreen: Color get() = HiveColors.success
val BeeDanger: Color get() = HiveColors.danger
val BeePanel: Color get() = HiveColors.surface
val BeePanelRaised: Color get() = HiveColors.surfaceHigh

// Resolved at composition time via ThemeColor — use these in composables:
// (getters, not frozen vals: each read re-reads ThemeColor's snapshot state,
//  so a theme change in Settings recolours live — Muse landing repair.)
val ThemeAccent: Color get() = ThemeColor.currentColor
val ThemeAccentDeep: Color get() = ThemeColor.currentDeep
val ThemeAccentPale: Color get() = ThemeColor.currentPale

sealed interface Screen {
    data object Home : Screen
    /** Resolved by App to the most recently opened Bot/group chat. */
    data object BotMode : Screen
    data object BotHub : Screen
    data class Chat(val id: String) : Screen
    data class EditBot(val id: String?) : Screen
    data class EditProvider(val id: String?) : Screen
    data object AgentChat : Screen
    data object EditAgent : Screen
    data object AgentSettings : Screen
    data object Workflows : Screen
    data class EditWorkflow(val id: String?) : Screen
    data class EditMcp(val id: String?) : Screen
    data class EditSkill(val id: String?) : Screen
    data object NewGroup : Screen
    data object Settings : Screen
    data object Search : Screen
    // v0.7.0「蜂巢自治」
    data object Approvals : Screen
    data object Policy : Screen
    data object Routines : Screen
    data object Usage : Screen
    data object Activity : Screen
    data object HiveCenter : Screen
    data object SuperAgent : Screen
    // v0.7.2「蜂巢灵动觉醒 · Pure Android」
    data object PersonalHub : Screen
    data object LinuxDesktop : Screen
    data object HiveForge : Screen
    data object MemoryConstellation : Screen
    data object WarRoom : Screen
    data object ModelArena : Screen
    data object BixEvolution : Screen
    // v0.9.0「瘦身」: the dock's other three tabs (对话 is Home).
    data object Tasks : Screen
    data object Memory : Screen
    data object MyHive : Screen
    // v0.9.2「CLI 舱」: the 对话 tab is the agent list (Screen.Home); 今天 moved one level down.
    data object Today : Screen
    data object CliHub : Screen
    data class CliEngine(val id: String) : Screen
    data class AgentProfile(val id: String) : Screen
    data class AgentComputer(val id: String) : Screen
}

/** The four dock destinations, in dock order. */
val DOCK_TABS: List<Screen> = listOf(Screen.Home, Screen.Tasks, Screen.Memory, Screen.MyHive)

/** Back for the current screen (its parent); screens' back buttons use this so back is consistent. */
val LocalHiveBack = staticCompositionLocalOf<() -> Unit> { {} }

@Composable
fun App(store: Store) {
    val ctx = LocalContext.current
    remember { UiState.init(ctx) }
    remember { ThemeColor.init(ctx); BixPrefs.init(ctx); ModelPrefs.init(ctx); HiveBlackboard.init(ctx); MemoryPod.init(ctx); PersonalAgent.init(ctx); HiveForge.init(ctx); HiveWarRoom.init(ctx); ModelArena.init(ctx); HiveWatchdog.start(store) }
    // v0.9.0: Taste Engine update check at most once per 24 h, silent on failure; an available
    // update shows as a red dot on 我的蜂巢 and a row in settings (no popup).
    // A fresh, local-only workspace must not trigger an unrelated update request.
    val configured = store.bots.isNotEmpty() || store.agent.value?.let {
        it.isCli || EngineSwitch.keyReadiness(store.resolved(it)) == null
    } == true
    LaunchedEffect(configured) { if (configured) SkillUpdater.maybeAutoCheck(ctx) }
    val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
    SideEffect { if (HiveTheme.dark.value != systemDark) HiveTheme.dark.value = systemDark }
    var screen by remember { mutableStateOf<Screen>(Screen.Home) }
    val nav: (Screen) -> Unit = { s ->
        screen = when {
            s == Screen.BotMode -> { UiState.selectAgent(false); Screen.Home }
            s is Screen.Chat && s.id.startsWith("bot:") -> {
                UiState.selectAgent(false)
                if (s.id == "bot:" + store.bix?.id) Screen.Home else s
            }
            else -> s
        }
    }
    // The floating window's stop button cancels the live Agent run.
    remember {
        AgentMode.stopHook = { store.stopChat(AGENT_ID) }
        true
    }
    // v0.7.0: predictive back. While the system back gesture is in progress the current page
    // shrinks and slides toward the gesture edge; releasing goes back, cancelling restores it.
    var backProgress by remember { mutableFloatStateOf(0f) }
    var backFromLeft by remember { mutableStateOf(true) }
    androidx.activity.compose.PredictiveBackHandler(enabled = screen != Screen.Home) { progress ->
        try {
            progress.collect { e ->
                backFromLeft = e.swipeEdge == androidx.activity.BackEventCompat.EDGE_LEFT
                backProgress = e.progress
            }
            backProgress = 0f
            screen = parentOf(screen)
        } catch (e: kotlinx.coroutines.CancellationException) {
            backProgress = 0f
            throw e
        }
    }
    // A notification / share sheet / Quick Settings tile asked to open something.
    val openReq = store.openRequest.value
    LaunchedEffect(openReq) {
        val id = openReq ?: return@LaunchedEffect
        store.openRequest.value = null
        screen = when {
            id == AGENT_ID -> Screen.AgentChat
            id == "approvals" -> Screen.Approvals
            id == OPEN_COMPOSE -> Screen.Home
            id == OPEN_TASKS -> Screen.Tasks
            else -> Screen.Chat(id)
        }
    }
    LaunchedEffect(screen) {
        when (val s = screen) {
            is Screen.Chat -> UiState.touch(s.id)
            Screen.AgentChat -> UiState.touch(AGENT_ID)
            else -> {}
        }
    }
    val dark = HiveTheme.isDark
    val scheme = if (dark) darkColorScheme(
        primary = ThemeAccent, onPrimary = Ink,
        primaryContainer = HiveColors.accentSoft, onPrimaryContainer = Fg,
        secondary = HiveColors.ink2, onSecondary = Bg,
        background = Bg, onBackground = Fg, surface = Bg, onSurface = Fg,
        surfaceVariant = Card, onSurfaceVariant = Sub, outline = Line, outlineVariant = Line,
        surfaceContainer = Card, surfaceContainerHigh = HiveColors.surfaceHigh, surfaceContainerHighest = HiveColors.surfaceHigh,
        error = BeeDanger
    ) else lightColorScheme(
        primary = ThemeAccent, onPrimary = Ink,
        primaryContainer = HiveColors.accentSoft, onPrimaryContainer = Fg,
        secondary = HiveColors.ink2, onSecondary = Bg,
        background = Bg, onBackground = Fg, surface = Bg, onSurface = Fg,
        surfaceVariant = Card, onSurfaceVariant = Sub, outline = Line, outlineVariant = Line,
        surfaceContainer = Card, surfaceContainerHigh = HiveColors.surfaceHigh, surfaceContainerHighest = HiveColors.surfaceHigh,
        error = BeeDanger
    )
    MaterialTheme(typography = hiveTypography(), colorScheme = scheme) {
        CompositionLocalProvider(
            // v0.9.0: the drawer is gone; legacy "open drawer" callers land on 对话 (recents + search).
            LocalOpenDrawer provides { screen = Screen.Home },
            LocalHiveBack provides { screen = parentOf(screen) },
            androidx.compose.material3.LocalTextStyle provides HiveType.body
        ) {
            val onTab = screen in DOCK_TABS
            // v0.9.1「水珠」: the wallpaper is its own backdrop; pages (ScreenHost) sample only it, and each
            // page adds its own content for its top bar / composer. The whole app content is the root
            // backdrop that the dock (in the overlay) samples. No frame capture, no read-back.
            val wallBackdrop = app.opengrok.liquid.rememberLiquidBackdrop()
            app.opengrok.liquid.GlassBox(
                modifier = Modifier.fillMaxSize().background(Bg),
                replaceChain = true,
                content = {
                    HiveWallpaperLayer(Modifier.fillMaxSize().liquidSource(wallBackdrop))
                    CompositionLocalProvider(app.opengrok.liquid.LocalGlassBackdrops provides listOf(wallBackdrop)) {
                        Box(
                            Modifier.fillMaxSize().systemBarsPadding().imePadding().graphicsLayer {
                                val p = if (GlassStyle.motionEnabled) backProgress else 0f
                                val sc = 1f - 0.06f * p
                                scaleX = sc
                                scaleY = sc
                                translationX = (if (backFromLeft) 1f else -1f) * size.width * 0.05f * p
                                alpha = 1f - 0.12f * p
                            }
                        ) {
                            ScreenHost(screen, store, nav)
                        }
                    }
                }
            ) {
                // The floating glass dock: only on the four top-level tabs, hidden while typing.
                val imeOpen = WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) > 0
                androidx.compose.animation.AnimatedVisibility(
                    visible = onTab && !imeOpen,
                    modifier = Modifier.align(Alignment.BottomCenter),
                    enter = fadeIn(tween(GlassMotion.ms(180))) + slideInVertically(if (GlassStyle.motionEnabled) spring(dampingRatio = 0.86f, stiffness = 520f) else androidx.compose.animation.core.snap()) { it / 2 },
                    exit = fadeOut(tween(GlassMotion.ms(120))) + slideOutVertically(tween(GlassMotion.ms(160))) { it / 2 }
                ) {
                    HiveDock(store, current = screen, onSelect = { nav(it) })
                }
                AiBrowserTaskPill(Modifier.align(Alignment.TopEnd))
                // Bix flying between screens is now opt-in (设置 →「Bix 动画」, default off).
                if (BixPrefs.flightEnabled) {
                    BixScreenFlightOverlay(
                        screen = screen,
                        drawerOpen = false,
                        backProgress = backProgress,
                        backFromLeft = backFromLeft,
                        modifier = Modifier.systemBarsPadding()
                    )
                }
                ChildFlightOverlay(store)
                AiBrowserSheetOverlay()
                ShareTargetSheet(store, onOpenChat = { id -> nav(if (id == AGENT_ID) Screen.AgentChat else Screen.Chat(id)) })
            }
        }
    }
}

/** Every destination, rendered without any transition. */
@Composable
private fun ScreenContent(s: Screen, store: Store, nav: (Screen) -> Unit) {
    when (s) {
        Screen.Home -> AgentsScreen(store, nav)
        Screen.Today -> HomeScreen(store, nav)
        Screen.CliHub -> DisclaimerGate(onDecline = { nav(Screen.Home) }) { CliHubScreen(store, nav) }
        is Screen.CliEngine -> DisclaimerGate(onDecline = { nav(Screen.Home) }) { CliEngineScreen(store, s.id, nav) }
        is Screen.AgentProfile -> {
            // v0.9.2: the main agent's 资料 page (engine switch, avatar, proxy); BotHive settings are linked from it.
            if (s.id == AGENT_ID || store.bot(s.id)?.isCli == false) AgentProfileScreen(store, s.id, nav)
            else if (store.bot(s.id)?.isCli == true) DisclaimerGate(onDecline = { nav(Screen.Home) }) { AgentProfileScreen(store, s.id, nav) }
            else if (store.bot(s.id) != null) EditBotScreen(store, s.id, nav) else AgentSettingsScreen(store, nav)
        }
        is Screen.AgentComputer -> DisclaimerGate(onDecline = { nav(Screen.Home) }) { AgentComputerScreen(store, s.id, nav) }
        Screen.BotMode -> {}
        Screen.BotHub -> BotHubScreen(store, nav)
        is Screen.Chat -> key(s.id) {
            if (s.id.startsWith("bot:") && store.bot(s.id.removePrefix("bot:")) == null) {
                LaunchedEffect(s.id) { nav(Screen.BotMode) }
            } else {
                val cliBot = s.id.takeIf { it.startsWith("bot:") }?.let { store.bot(it.removePrefix("bot:")) }?.takeIf { it.isCli }
                if (cliBot != null) DisclaimerGate(onDecline = { nav(Screen.Home) }) { AgentChatScreen(store, cliBot.id, nav) }
                else ChatScreen(store, s.id, nav)
            }
        }
        is Screen.EditBot -> EditBotScreen(store, s.id, nav)
        is Screen.EditProvider -> EditProviderScreen(store, s.id, nav)
        Screen.AgentChat -> {
            // v0.9.2: a main agent on a CLI engine talks in its CLI session (same screen as other CLI agents).
            if (store.agent.value?.isCli == true) DisclaimerGate(onDecline = { nav(Screen.Home) }) { AgentChatScreen(store, AGENT_ID, nav) }
            else AgentChatScreen(store, nav)
        }
        Screen.EditAgent -> EditAgentScreen(store, nav)
        Screen.AgentSettings -> AgentSettingsScreen(store, nav)
        Screen.Workflows -> WorkflowsScreen(store, nav)
        is Screen.EditWorkflow -> EditWorkflowScreen(store, s.id, nav)
        is Screen.EditMcp -> EditMcpScreen(store, s.id, nav)
        is Screen.EditSkill -> EditSkillScreen(store, s.id, nav)
        Screen.NewGroup -> NewGroupScreen(store, nav)
        Screen.Settings -> SettingsScreen(store, nav)
        Screen.Search -> SearchScreen(store, nav)
        Screen.Approvals -> ApprovalInboxScreen(store, nav)
        Screen.Policy -> PolicyScreen(store, nav)
        Screen.Routines -> RoutinesScreen(store, nav)
        Screen.Usage -> UsageScreen(store, nav)
        Screen.Activity -> ActivityScreen(store, nav)
        Screen.HiveCenter -> HiveCenterScreen(store, nav)
        Screen.SuperAgent -> SuperAgentScreen(store, nav)
        Screen.PersonalHub -> PersonalHubScreen(store, nav)
        Screen.LinuxDesktop -> LinuxDesktopScreen(store, nav)
        Screen.HiveForge -> HiveForgeScreen(store, nav)
        Screen.MemoryConstellation -> MemoryConstellationScreen(store, nav)
        Screen.WarRoom -> WarRoomScreen(store, nav)
        Screen.ModelArena -> ModelArenaScreen(store, nav)
        Screen.BixEvolution -> BixEvolutionScreen(store, nav)
        Screen.Tasks -> TasksScreen(store, nav)
        Screen.Memory -> MemoryScreen(store, nav)
        Screen.MyHive -> MyHiveScreen(store, nav)
    }
}

/**
 * Renders the current screen. v0.9.0 motion budget: tab ↔ tab is a short cross-fade; drilling in
 * or out is one small horizontal slide + fade on the shared spring. No zooms, no hub dives.
 * Off tier / system "remove animations" renders screens directly.
 */
@Composable
private fun ScreenHost(screen: Screen, store: Store, nav: (Screen) -> Unit) {
    if (!GlassStyle.motionEnabled) {
        ScreenContent(screen, store, nav)
        return
    }
    val depth = remember(screen) { screenDepth(screen) }
    val previousDepth = remember { mutableStateOf(depth) }
    val forward = depth >= previousDepth.value
    LaunchedEffect(depth) { previousDepth.value = depth }

    AnimatedContent(
        targetState = screen,
        transitionSpec = {
            val tabSwitch = initialState in DOCK_TABS && targetState in DOCK_TABS
            if (tabSwitch) {
                fadeIn(tween(GlassMotion.ms(200))) togetherWith fadeOut(tween(GlassMotion.ms(120)))
            } else {
                val dir = if (forward) 1 else -1
                val enter = slideInHorizontally(
                    animationSpec = spring(dampingRatio = 0.9f, stiffness = 480f),
                    initialOffsetX = { full -> dir * (full / 12) }
                ) + fadeIn(tween(GlassMotion.screenFade()))
                val exit = slideOutHorizontally(
                    animationSpec = tween(GlassMotion.screenSlide(), easing = FastOutSlowInEasing),
                    targetOffsetX = { full -> -dir * (full / 20) }
                ) + fadeOut(tween(GlassMotion.ms(140)))
                enter togetherWith exit
            }
        },
        label = "screen"
    ) { s -> ScreenContent(s, store, nav) }
}

/** Where back goes from [s]. Detail pages return to the dock tab that owns them. */
internal fun parentOf(s: Screen): Screen = when (s) {
    Screen.Today, Screen.CliHub -> Screen.Home
    is Screen.CliEngine -> Screen.CliHub
    is Screen.AgentProfile -> if (s.id == AGENT_ID) Screen.AgentChat else Screen.Chat("bot:${s.id}")
    is Screen.AgentComputer -> Screen.Chat("bot:${s.id}")
    is Screen.EditWorkflow -> Screen.Workflows
    Screen.EditAgent, Screen.AgentSettings -> Screen.AgentChat
    // 任务
    Screen.SuperAgent, Screen.Workflows, Screen.Routines, Screen.Approvals -> Screen.Tasks
    // 记忆
    Screen.MemoryConstellation -> Screen.Memory
    // 我的蜂巢
    Screen.BotHub, Screen.Settings, Screen.Policy, Screen.Usage, Screen.Activity, Screen.HiveCenter,
    Screen.HiveForge, Screen.LinuxDesktop, Screen.PersonalHub, Screen.BixEvolution,
    is Screen.EditProvider, is Screen.EditMcp, is Screen.EditSkill -> Screen.MyHive
    else -> Screen.Home
}

/** Navigation depth used to pick the slide direction. */
private fun screenDepth(s: Screen): Int = when (s) {
    Screen.Home, Screen.Tasks, Screen.Memory, Screen.MyHive -> 0
    Screen.EditAgent, Screen.AgentSettings -> 2
    is Screen.EditBot, is Screen.EditProvider, is Screen.EditWorkflow,
    is Screen.EditMcp, is Screen.EditSkill -> 2
    Screen.Policy, Screen.Usage -> 2
    else -> 1
}

@Composable
fun Avatar(seed: String, size: Dp, group: Boolean = false) {
    // v0.9.2: a photo or monogram the user chose for this agent replaces the generated bee everywhere.
    val custom = if (group) null else avatarSpecFor(LocalContext.current, seed)
    if (custom != null) {
        AvatarFace(custom.first, custom.second, size, seed)
        return
    }
    Box(
        Modifier.size(size).harmonyGlass(thickness = ImmersiveThickness.ULTRA_THIN, radius = 999.dp, fallbackBg = Card),
        contentAlignment = Alignment.Center
    ) {
        PixelBeeAvatar(seed = seed, size = size, group = group)
    }
}

@Composable
fun ChatScreen(store: Store, id: String, go: (Screen) -> Unit) {
    val allMessages = store.chat(id)
    val chatBot = if (id.startsWith("bot:")) store.bot(id.removePrefix("bot:")) else null
    val msgs = if (chatBot == null) allMessages else allMessages.filter {
        it.role == "user" || it.role == "assistant" && splitThinkingContent(it.text).second.isNotBlank()
    }
    var showDialogueSettings by rememberSaveable(id) { mutableStateOf(false) }
    var showKeyTaskSettings by rememberSaveable(id) { mutableStateOf(false) }
    if (showKeyTaskSettings && chatBot != null) BixKeyTaskSettings(store, chatBot) { showKeyTaskSettings = false }
    if (showDialogueSettings && chatBot != null) BixDialogueSettings(store, chatBot) { showDialogueSettings = false }
    val density = androidx.compose.ui.platform.LocalDensity.current
    var headerHeight by remember { mutableStateOf(HiveSpace.pageTop) }
    val busy = id in store.busy
    val taskActive = chatBot != null && (store.bixDialogue.taskBusy[chatBot.id] == true || busy)
    val dialogueEnabled = chatBot?.let(store.bixDialogue::isEnabled) == true
    var footerHeight by remember { mutableStateOf(132.dp) }
    val readOnly = id.startsWith("dm:") || id.startsWith("wf:")
    val isBot = id.startsWith("bot:")
    var input by rememberSaveable(id) { mutableStateOf("") }
    val staged = remember(id) { mutableStateListOf<AttachItem>() }
    var editAsNew by rememberSaveable(id) { mutableStateOf<String?>(null) }
    var preservedText by rememberSaveable(id) { mutableStateOf<String?>(null) }
    val preservedFiles = remember(id) { mutableStateListOf<AttachItem>() }
    var editNotice by remember(id) { mutableStateOf("") }
    fun offerEdit(text: String) {
        if (text.isBlank()) return
        if (preservedText != null && (input.isNotBlank() || staged.isNotEmpty())) {
            editNotice = "还有一份原草稿。先发送当前草稿，或切回原稿再修改旧消息。"
            return
        }
        editNotice = ""
        editAsNew = text
    }
    if (chatBot != null) editAsNew?.let { text ->
        BixEditAsNewDraft(text, input.isNotBlank() || staged.isNotEmpty(),
            onCancel = { editAsNew = null },
            onUse = { edited ->
                if (input.isNotBlank() || staged.isNotEmpty()) {
                    preservedText = input
                    preservedFiles.clear()
                    preservedFiles.addAll(staged)
                    staged.clear()
                }
                input = edited
                editAsNew = null
            })
    }
    fun restoreDraft() {
        val previous = preservedText ?: return
        val currentText = input
        val currentFiles = staged.toList()
        input = previous
        staged.clear()
        staged.addAll(preservedFiles)
        preservedFiles.clear()
        preservedFiles.addAll(currentFiles)
        preservedText = currentText.takeIf { it.isNotBlank() || currentFiles.isNotEmpty() }
        editNotice = ""
    }
    val pickFiles = AttachPickerLauncher { staged.addAll(it) }
    // v0.9.0: content shared from another app lands here as a draft — never sent automatically.
    LaunchedEffect(id) {
        ShareInbox.takeDraft(id)?.let { d ->
            if (d.text.isNotBlank()) input = if (input.isBlank()) d.text else input + "\n" + d.text
            staged.addAll(d.items)
        }
    }
    var confirm by remember { mutableStateOf(false) }
    var showModelSheet by remember { mutableStateOf(false) }
    var showEngineSwitch by remember { mutableStateOf(false) }
    if (showEngineSwitch && isBot) EngineSwitchDialog(store, id.removePrefix("bot:"), go) { showEngineSwitch = false }
    var showFilesSheet by remember { mutableStateOf(false) }
    var showMemorySheet by remember { mutableStateOf(false) }
    var projectMode by remember { mutableStateOf(true) }
    val isManager = isBot && store.bot(id.removePrefix("bot:"))?.isManager == true
    var showProjects by rememberSaveable(id) { mutableStateOf(false) }
    if (showProjects && isManager && chatBot != null) {
        val projects = store.projects.filter { it.managerId == chatBot.id }.reversed()
        HiveBottomSheet(visible = true, title = "团队项目", onDismiss = { showProjects = false }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = HiveSpace.margin, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (projects.isEmpty()) Text("还没有团队项目", style = HiveType.caption)
                for (project in projects) key(project.id) {
                    ProjectCard(store, project.id) { next -> showProjects = false; go(next) }
                }
            }
        }
    }
    fun sendFromComposer(text: String, attachments: List<AttachItem>): Boolean {
        if (text.isBlank() && attachments.isEmpty()) return false
        if (chatBot != null && store.bixRelay.isInput(chatBot.id, text)) {
            if (attachments.isNotEmpty()) {
                editNotice = "子 Bot 转交只支持文字，附件还在输入框里。"
                return false
            }
            return store.bixRelay.fromComposer(chatBot.id, text)
        }
        if (chatBot != null) store.bixHandoff.request(chatBot,text)?.let { request ->
            if (attachments.isNotEmpty()) {
                editNotice = "这次批准只覆盖文字简报，请先移除附件。"
                return false
            }
            val issue = store.bixHandoff.unavailable(chatBot,request)
            if (issue != null) { editNotice = issue; return false }
            return store.bixHandoff.prepareKey(chatBot,text,request)
        }
        if (chatBot != null && attachments.isEmpty() && BixProfileIntent.parse(text) != null)
            return store.bixDialogue.submitProfileRequest(chatBot.id, text)
        if (isManager && projectMode && attachments.isEmpty()) {
            store.startProject(id, text)
            return true
        }
        if (chatBot != null && attachments.isEmpty() && store.bixDialogue.isEnabled(chatBot))
            return store.bixDialogue.submitIfEnabled(chatBot.id, text)
        if (busy && chatBot != null) return false
        store.send(id, text, attachments)
        return true
    }
    val approval = chatBot?.let { store.bixDelegation.inlineDraft(it.id) }
    val handoffDraft = chatBot?.let { store.bixHandoff.drafts[it.id] }
    val listState = rememberLazyListState()
    LaunchedEffect(approval?.id, handoffDraft?.id) {
        if (approval != null || handoffDraft != null) {
            val count = snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > msgs.size }
            listState.scrollToItem(count - 1)
        }
    }
    val last = msgs.lastOrNull()
    // Smart auto-scroll (v0.6.4 fix): track near-bottom continuously while scrolling & after settle.
    val scrollScope = rememberCoroutineScope()
    var atBottom by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.isNearBottom() }
            .collect { (moving, near) -> if (moving) atBottom = near }
    }
    LaunchedEffect(msgs.size, if (chatBot == null) last?.tools?.size else 0, last?.text) {
        if (approval == null && handoffDraft == null && msgs.isNotEmpty() && (atBottom || last?.role == "user")) {
            listState.scrollToChatEnd(msgs.lastIndex)
            atBottom = true
        }
    }
    // HarmonyOS Immersive Light STACK architecture: chat list scrolls cleanly underneath
    // the floating ULTRA_THIN top bar / mode capsule and THIN bottom composer so live text
    // and bubbles refract with true RGB edge dispersion as they pass behind the glass.
    val headerBlurFraction by remember(listState) {
        derivedStateOf {
            when {
                listState.firstVisibleItemIndex > 0 -> 1f
                else -> ((listState.firstVisibleItemScrollOffset - 8f) / 48f).coerceIn(0f, 1f)
            }
        }
    }
    HivePage(
        topFade = if (chatBot == null) HiveSpace.pageTop - 8.dp else 0.dp,
        topBar = {
        Column(Modifier.align(Alignment.TopCenter).fillMaxWidth().onGloballyPositioned {
            headerHeight = with(density) { it.size.height.toDp() }
        }) {
            if (chatBot != null) BixHeader(store, chatBot, go, executing = taskActive) { close ->
                if (isManager) DropdownMenuItem(text = { Text("团队项目") },
                    onClick = { close(); showProjects = true })
                DropdownMenuItem(text = { Text("对话偏好与模型") }, onClick = { close(); showDialogueSettings = true })
                DropdownMenuItem(text = { Text("切换模型") }, onClick = { close(); showModelSheet = true })
                DropdownMenuItem(text = { Text("沙盒文件柜") }, onClick = { close(); showFilesSheet = true })
                DropdownMenuItem(text = { Text("记忆大脑") }, onClick = { close(); showMemorySheet = true })
                DropdownMenuItem(text = { Text("编辑 Bot") }, onClick = { close(); go(Screen.EditBot(chatBot.id)) })
                DropdownMenuItem(text = { Text("切换引擎（Key / CLI）") }, onClick = { close(); showEngineSwitch = true })
                Row(Modifier.padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("导出聊天"); ExportButton(store, id)
                }
            } else HiveTopBar(
                title = store.title(id), scrolled = headerBlurFraction, onBack = LocalHiveBack.current,
                alwaysShowTitle = true
            ) {
                if (id.startsWith("group:")) HiveIconButton(Ic.Group, "蜂巢指挥台", onClick = { go(Screen.BotHub) })
                ExportButton(store, id)
            }
            if (!isBot) ApprovalCards(store, id)
            // Group and device views retain their original execution strips.
            store.groups.firstOrNull { "group:" + it.id == id }?.let { g -> GroupWorkingStrip(store, g.memberIds) }
        }

        },
        overlay = {
        // v0.6.4: Floating Liquid Glass scroll-to-bottom button when scrolled up in a long chat.
        androidx.compose.animation.AnimatedVisibility(
            visible = !atBottom && msgs.isNotEmpty(),
            modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = if (readOnly) 24.dp else if (chatBot != null) footerHeight + 4.dp else 94.dp),
            enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 2 },
            exit = fadeOut(tween(150))
        ) {
            Box(
                Modifier.size(40.dp)
                    .pressBounce {
                        atBottom = true
                        scrollScope.launch { if (msgs.isNotEmpty()) listState.scrollToChatEnd(msgs.lastIndex) }
                    }
                    .floatingGlass(thickness = ImmersiveThickness.THICK, radius = 999.dp),
                contentAlignment = Alignment.Center
            ) { Icon(Ic.Down, "回到底部", tint = Fg, modifier = Modifier.size(20.dp)) }
        }

        if (!readOnly) {
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().onGloballyPositioned {
                if (chatBot != null) footerHeight = with(density) { it.size.height.toDp() }
            }) {
                val composer: @Composable () -> Unit = {
                if (preservedText != null) TextButton(onClick = ::restoreDraft) {
                    Text("切回先前草稿", color = HiveColors.accentInk)
                }
                if (editNotice.isNotBlank()) Text(editNotice, style = HiveType.caption,
                    color = HiveColors.warning, modifier = Modifier.padding(horizontal = 16.dp))
                AttachChips(staged) { staged.remove(it) }
                ChatComposer(
                    value = input,
                    onValueChange = { input = it; editNotice = "" },
                    hint = if (isManager && projectMode) "下达任务,总经理先出分工方案…" else "发消息…",
                    busy = busy && !dialogueEnabled,
                    canSend = input.isNotBlank() || staged.isNotEmpty(),
                    onPickFiles = pickFiles,
                    extraChip = {
                        if (isManager) {
                            Box(
                                Modifier.clip(RoundedCornerShape(UiTokens.RadiusChip))
                                    .background(if (projectMode) ThemeAccent.copy(alpha = 0.18f) else PILL)
                                    .clickable { projectMode = !projectMode }
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    if (projectMode) "立项模式" else "普通对话",
                                    color = if (projectMode) ThemeAccent else Sub, fontSize = 13.sp
                                )
                            }
                        }
                    },
                    onSend = {
                        if (sendFromComposer(input.trim(), staged.toList())) {
                            input = ""
                            staged.clear()
                            editNotice = ""
                        } else if (chatBot != null && editNotice.isBlank()) {
                            editNotice = if (BixProfileIntent.parse(input) != null)
                                "连接对话模型后才能请 Bix 拟资料。也可从侧栏手动新建；草稿已保留。"
                            else "这条消息暂未发出，草稿已保留。"
                        }
                    },
                    onStop = { store.stopChat(id) }
                )
                }
                if (chatBot != null) BixComposerModels(
                    spec = store.bixDialogue.snapshot(chatBot),
                    onDialogue = { choice ->
                        if (choice == "configure") showDialogueSettings = true
                        else store.bixDialogue.chooseDialogue(chatBot.id, choice)
                    },
                    onTask = { choice ->
                        if (choice == BixDialogueConfig.KEY_TASK) showKeyTaskSettings = true
                        else store.bixDialogue.chooseTask(chatBot.id, choice)
                    },
                    onDialogueEffort = {},
                    onTaskEffort = { store.bixDialogue.chooseTaskEffort(chatBot.id, it) },
                    composer = composer
                ) else composer()
            }
        }
            }
    ) {
        LazyColumn(
            state = listState,
            // Keep text inside the measured conversation viewport, even while scrolling.
            modifier = Modifier.fillMaxSize().padding(top = if (chatBot != null) headerHeight else 0.dp,
                bottom = if (chatBot != null && !readOnly) footerHeight else 0.dp),
            contentPadding = PaddingValues(
                start = HiveSpace.margin, end = HiveSpace.margin,
                top = if (chatBot != null) 10.dp else headerHeight + 4.dp,
                bottom = if (readOnly) 24.dp else if (chatBot != null) 10.dp else 96.dp
            ),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            items(msgs, key = { it.id }) { m ->
                // v0.9.0: messages appear without an entrance animation.
                val shown = if (chatBot == null) m else m.copy(
                    text = if (m.role == "assistant") splitThinkingContent(m.text).second else m.text,
                    tools = emptyList()
                )
                MsgView(store, shown, showName = !isBot, thinking = chatBot == null && busy && m.id == msgs.last().id,
                    go = go, chatId = id, editAsNew = if (chatBot != null) ::offerEdit else null)
            }
            if (approval != null) item(key = "profile:" + approval.id) { BixInlineProfileApproval(store, approval) }
            if (handoffDraft != null) item(key = "handoff:" + handoffDraft.id) { reviewHandoff(store, handoffDraft) }
        }
        if (msgs.isEmpty() && approval == null && handoffDraft == null) {
            Column(
                Modifier.fillMaxSize().padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                InteractiveBixHero(isAgent = false)
                Spacer(Modifier.height(10.dp))
                Text("开始对话", style = HiveSerif.Title(22.sp), textAlign = TextAlign.Center)
                Spacer(Modifier.height(6.dp))
                Text(
                    if (isManager) "总经理会先拆解分工再派给团队执行；也可以点右下角切回普通对话。"
                    else "在下方输入消息。工具、进度和审批在上方 Bix 的任务详情里。",
                    color = Sub, fontSize = 13.sp, textAlign = TextAlign.Center, lineHeight = 19.sp
                )
                if (!readOnly) {
                    Spacer(Modifier.height(18.dp))
                    val starters = if (isManager) listOf(
                        "帮我拆解一个新项目并分工",
                        "组织团队头脑风暴产品方案",
                        "先介绍一下你的团队成员"
                    ) else listOf(
                        "先介绍一下你最擅长做什么",
                        "用独立浏览器查下今天科技热点",
                        "在沙盒里跑一段 Python 小测试"
                    )
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        starters.forEach { q ->
                            Box(
                                Modifier.pressBounce {
                                    if (!sendFromComposer(q, emptyList()) && chatBot != null) {
                                        input = q
                                        editNotice = "这条消息暂未发出，草稿已保留。"
                                    }
                                }
                                    .harmonyGlass(thickness = ImmersiveThickness.ULTRA_THIN, radius = 999.dp, fallbackBg = Card)
                                    .padding(horizontal = 13.dp, vertical = 8.dp)
                            ) { Text(q, color = Fg, fontSize = 13.sp) }
                        }
                    }
                }
            }
        }
    }
    if (isBot) {
        val curBot = store.bot(id.removePrefix("bot:"))
        ModelSheet(
            bot = curBot,
            store = store,
            visible = showModelSheet,
            onDismiss = { showModelSheet = false },
            onPick = { m ->
                curBot?.let { b ->
                    store.saveBot(b.copy(model = m))
                }
            }
        )
        SandboxFilesSheet(
            store = store,
            botId = id.removePrefix("bot:"),
            visible = showFilesSheet,
            onDismiss = { showFilesSheet = false }
        )
        MemoryBrainSheet(
            store = store,
            botId = id.removePrefix("bot:"),
            botName = curBot?.name ?: "Bot",
            visible = showMemorySheet,
            onDismiss = { showMemorySheet = false }
        )
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("重置沙盒?") },
            text = { Text("会清空这个 Bot 沙盒里的所有文件,聊天记录保留。") },
            confirmButton = {
                TextButton(onClick = { confirm = false; store.resetSandbox(id.removePrefix("bot:")) }) { Text("重置") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } }
        )
    }
}

/**
 * Eases one chat row in on first composition.
 *
 * The animation lives in its own composable because `ColumnScope.AnimatedVisibility` is a top-level
 * extension in the same package: inside a LazyColumn item, which sits under the chat's Column, that
 * overload wins name resolution and fails as "cannot be called with an implicit receiver". Here no
 * ColumnScope is in scope, so the plain composable is selected.
 */
@Composable
private fun RowEnter(visible: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220)) + slideInVertically(tween(260)) { it / 6 }
    ) { content() }
}

/** True when the list is scrolled to (or very near) its last item — used by the smart auto-scroll. */
internal fun androidx.compose.foundation.lazy.LazyListState.isNearBottom(): Boolean {
    val info = layoutInfo
    val lastVisible = info.visibleItemsInfo.lastOrNull() ?: return true
    val tolerance = (info.viewportSize.height / 10).coerceAtLeast(1)
    return lastVisible.index == info.totalItemsCount - 1 &&
        lastVisible.offset + lastVisible.size <= info.viewportEndOffset + tolerance
}

// A single reply can be taller than the viewport. Align its end without an arbitrary scroll offset.
internal suspend fun androidx.compose.foundation.lazy.LazyListState.scrollToChatEnd(index: Int) {
    if (index < 0) return
    if (layoutInfo.visibleItemsInfo.none { it.index == index }) scrollToItem(index)
    val info = layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return
    val remaining = item.offset + item.size + info.afterContentPadding - info.viewportEndOffset
    if (remaining > 0) scrollBy(remaining.toFloat())
}

@Composable
fun MsgView(
    store: Store, m: Msg, showName: Boolean, thinking: Boolean, go: (Screen) -> Unit,
    chatId: String = "", editAsNew: ((String) -> Unit)? = null
) {
    // Resend only makes sense where a message can actually be sent again; DM/wf threads are read-only.
    val canResend = chatId.startsWith("bot:") || chatId.startsWith("group:") || chatId == AGENT_ID
    when {
        m.role == "project" -> ProjectCard(store, m.text, go)
        m.role == "system" -> Text(m.text, color = Sub, fontSize = 13.sp,
            modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
        (m.from == null && (editAsNew == null || m.role == "user")) -> Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            val ctx = LocalContext.current
            val chatBusy = chatId in store.busy
            var askResend by remember { mutableStateOf(false) }
            var showEdit by remember { mutableStateOf(false) }
            var editDraft by remember(m.id, m.text) { mutableStateOf(m.text) }
            // v0.9.0: the user bubble is a filled surface-high shape; bot replies stay unbubbled.
            if (m.relayedByBix) BixRelayAttribution("Bix", m.authoredByBix)
            Box(
                modifier = Modifier.widthIn(max = 300.dp)
                    .clip(RoundedCornerShape(20.dp)).background(HiveColors.surfaceHigh)
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    if (m.images.isNotEmpty()) {
                        m.images.forEachIndexed { i, name ->
                            val bmp = remember(name) {
                                runCatching {
                                    android.graphics.BitmapFactory.decodeFile(
                                        java.io.File(ctx.filesDir, "attachments/$name").absolutePath
                                    )
                                }.getOrNull()
                            }
                            if (bmp != null) {
                                Image(
                                    bmp.asImageBitmap(), null,
                                    Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(RoundedCornerShape(12.dp))
                                )
                                if (i < m.images.lastIndex || m.text.isNotBlank()) Spacer(Modifier.height(8.dp))
                            }
                        }
                    }
                    // User input stays literal: typing **text** should not become bold.
                    if (m.text.isNotBlank()) SelectionContainer { Text(m.text, style = HiveType.body.copy(fontSize = 16.sp, lineHeight = 24.sp)) }
                }
            }
            // v0.6.4: Compact user message actions — Edit, Copy, Resend (gated on !chatBusy).
            if (!m.relayedByBix && (!chatBusy || editAsNew != null) && canResend) {
                Row(
                    Modifier.padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (m.time > 0) {
                        Text(timeAgo(m.time), color = Sub.copy(alpha = 0.72f), fontSize = 11.sp)
                        Spacer(Modifier.width(4.dp))
                    }
                    if (editAsNew == null || m.text.isNotBlank()) Box(
                        Modifier.size(28.dp).pressBounce {
                            if (editAsNew != null) editAsNew(m.text) else { editDraft = m.text; showEdit = true }
                        }.harmonyGlass(thickness = ImmersiveThickness.ULTRA_THIN, radius = 999.dp, fallbackBg = PILL),
                        contentAlignment = Alignment.Center
                    ) { Icon(Ic.Edit, if (editAsNew != null) "修改后重发" else "修改消息", tint = Sub, modifier = Modifier.size(13.dp)) }
                    if (m.text.isNotBlank()) {
                        Box(
                            Modifier.size(28.dp).pressBounce {
                                val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("message", m.text))
                                android.widget.Toast.makeText(ctx, "已复制", android.widget.Toast.LENGTH_SHORT).show()
                            }.harmonyGlass(thickness = ImmersiveThickness.ULTRA_THIN, radius = 999.dp, fallbackBg = PILL),
                            contentAlignment = Alignment.Center
                        ) { Icon(Ic.Copy, "复制", tint = Sub, modifier = Modifier.size(13.dp)) }
                    }
                    if (editAsNew == null) Box(
                        Modifier.size(28.dp).pressBounce { askResend = true }
                            .harmonyGlass(thickness = ImmersiveThickness.ULTRA_THIN, radius = 999.dp, fallbackBg = PILL),
                        contentAlignment = Alignment.Center
                    ) { Icon(Ic.Refresh, "重发", tint = Sub, modifier = Modifier.size(13.dp)) }
                }
            }
            if (showEdit) {
                AlertDialog(
                    onDismissRequest = { showEdit = false },
                    title = { Text("修改消息") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Field("消息内容", editDraft, { editDraft = it }, singleLine = false, minLines = 3)
                            Text(
                                "「保存并重发」会清除之后的回复并重新发送；也可仅原地修正文字或删除此条。",
                                color = Sub, fontSize = 11.sp, lineHeight = 16.sp
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                SmallChip("仅修改文字") {
                                    if (editDraft.isNotBlank()) {
                                        val list = store.chat(chatId)
                                        val idx = list.indexOfFirst { it.id == m.id }
                                        if (idx >= 0) {
                                            list[idx] = list[idx].copy(text = editDraft.trim())
                                            store.save()
                                        }
                                        showEdit = false
                                    }
                                }
                                Box(
                                    Modifier.pressBounce {
                                        val list = store.chat(chatId)
                                        val idx = list.indexOfFirst { it.id == m.id }
                                        if (idx >= 0) {
                                            list.removeAt(idx)
                                            store.save()
                                        }
                                        showEdit = false
                                    }.clip(RoundedCornerShape(14.dp)).background(BeeDanger.copy(alpha = 0.16f))
                                        .padding(horizontal = 12.dp, vertical = 6.dp)
                                ) { Text("删除消息", color = BeeDanger, fontSize = 13.sp) }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(
                            enabled = editDraft.isNotBlank(),
                            onClick = {
                                val list = store.chat(chatId)
                                val idx = list.indexOfFirst { it.id == m.id }
                                if (idx >= 0) {
                                    list[idx] = list[idx].copy(text = editDraft.trim())
                                    showEdit = false
                                    store.resendFrom(chatId, m.id)
                                } else {
                                    showEdit = false
                                }
                            }
                        ) { Text("保存并重发") }
                    },
                    dismissButton = {
                        TextButton(onClick = { showEdit = false }) { Text("取消") }
                    }
                )
            }
            if (askResend) {
                AlertDialog(
                    onDismissRequest = { askResend = false },
                    title = { Text("重发这条消息?") },
                    text = { Text("这条消息之后的内容会被清除,然后重新发送。") },
                    confirmButton = {
                        TextButton(onClick = {
                            askResend = false
                            store.resendFrom(chatId, m.id)
                        }) { Text("重发") }
                    },
                    dismissButton = { TextButton(onClick = { askResend = false }) { Text("取消") } }
                )
            }
        }
        else -> Column(Modifier.fillMaxWidth()) {
            val (thoughtText, answerText) = remember(m.text) { splitThinkingContent(m.text) }
            if (showName) Text(store.botName(m.from), color = Sub, fontSize = 13.sp, modifier = Modifier.padding(bottom = 4.dp))
            if (m.tools.isNotEmpty() || thoughtText.isNotBlank() || (thinking && answerText.isBlank())) {
                ToolsPanel(
                    tools = m.tools,
                    scopeKey = m.id,
                    live = thinking,
                    store = store,
                    chatId = chatId,
                    botId = m.from,
                    thoughtText = thoughtText,
                    answerBlank = answerText.isBlank()
                )
            }
            if (answerText.isNotBlank()) {
                // Assistant replies are Markdown: headings, lists, code, tables all render as such.
                // vNext: no bubble — plain text laid straight onto the page colour, generous
                // paragraph spacing (the container padding below is the only chrome).
                SelectionContainer {
                    if (m.handoffResultData) Text(m.text,style = HiveType.body)
                    else MarkdownText(answerText, fontSize = 16.sp, lineHeight = 23.sp)
                }
                if (!thinking) ArtifactPreviewRow(answerText)
            }
            // Action row under the assistant message: only the capabilities that exist today —
            // copy and resend (read-out is a 0.5.10 feature and is NOT shown).
            if (!thinking && answerText.isNotBlank() && chatId.isNotBlank() && canResendChat(chatId)) {
                AssistantActions(store, chatId, m, editAsNew)
            }
        }
    }
}

/** Resend is offered exactly where Store.resendFrom can act (bot/group/agent threads). */
private fun canResendChat(chatId: String): Boolean =
    chatId.startsWith("bot:") || chatId.startsWith("group:") || chatId == AGENT_ID

/** Copy / regenerate / delete icons + timestamp under an assistant message (v0.6.4 bugfix). */
@Composable
private fun AssistantActions(store: Store, chatId: String, m: Msg, editAsNew: ((String) -> Unit)? = null) {
    val ctx = LocalContext.current
    val chatBusy = chatId in store.busy
    var askResend by remember { mutableStateOf(false) }
    var askDelete by remember { mutableStateOf(false) }
    val cleanAnswer = remember(m.text) {
        val (_, ans) = splitThinkingContent(m.text)
        ans.ifBlank { m.text }
    }
    Row(
        Modifier.padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(32.dp).pressBounce {
                // v0.7.0 (F16): replies often quote tool output (tokens, keys) — hide from clipboard preview.
                copySensitive(ctx, "message", cleanAnswer)
            }.harmonyGlass(thickness = ImmersiveThickness.ULTRA_THIN, radius = 999.dp, fallbackBg = PILL),
            contentAlignment = Alignment.Center
        ) { Icon(Ic.Copy, "复制", tint = Sub, modifier = Modifier.size(15.dp)) }
        if (!chatBusy || editAsNew != null) {
            Box(
                Modifier.size(32.dp).pressBounce {
                    if (editAsNew != null) {
                        val list = store.chat(chatId)
                        val idx = list.indexOfFirst { it.id == m.id }
                        val human = if (idx > 0) list.subList(0, idx).lastOrNull {
                            it.role == "user" && it.from == null && it.text.isNotBlank()
                        } else null
                        if (human != null && !human.relayedByBix) editAsNew(human.text)
                        else android.widget.Toast.makeText(ctx, "未找到对应的上一条提问", android.widget.Toast.LENGTH_SHORT).show()
                    } else askResend = true
                }
                    .harmonyGlass(thickness = ImmersiveThickness.ULTRA_THIN, radius = 999.dp, fallbackBg = PILL),
                contentAlignment = Alignment.Center
            ) { Icon(Ic.Refresh, if (editAsNew != null) "把上一条提问放回输入框" else "重新生成", tint = Sub, modifier = Modifier.size(15.dp)) }
            Box(
                Modifier.size(32.dp).pressBounce { askDelete = true }
                    .harmonyGlass(thickness = ImmersiveThickness.ULTRA_THIN, radius = 999.dp, fallbackBg = PILL),
                contentAlignment = Alignment.Center
            ) { Icon(Ic.Close, "删除这条回复", tint = Sub, modifier = Modifier.size(14.dp)) }
        }
        // v0.7.0: feedback. Thumbs are stored on the message; "整理反馈" in the memory sheet turns
        // them into rule suggestions the user approves before they take effect.
        if (m.from != null && chatId.isNotEmpty()) {
            val up = m.feedback > 0
            val down = m.feedback < 0
            Box(
                Modifier.size(32.dp).pressBounce { store.setFeedback(chatId, m.id, if (up) 0 else 1) }
                    .harmonyGlass(thickness = ImmersiveThickness.ULTRA_THIN, radius = 999.dp, fallbackBg = if (up) ThemeAccent.copy(alpha = 0.28f) else PILL),
                contentAlignment = Alignment.Center
            ) { Icon(Ic.ThumbUp, "有帮助", tint = if (up) ThemeAccentPale else Sub, modifier = Modifier.size(14.dp)) }
            Box(
                Modifier.size(32.dp).pressBounce { store.setFeedback(chatId, m.id, if (down) 0 else -1) }
                    .harmonyGlass(thickness = ImmersiveThickness.ULTRA_THIN, radius = 999.dp, fallbackBg = if (down) BeeDanger.copy(alpha = 0.22f) else PILL),
                contentAlignment = Alignment.Center
            ) { Icon(Ic.ThumbDown, "没帮助", tint = if (down) BeeDanger else Sub, modifier = Modifier.size(14.dp)) }
        }
        if (m.time > 0) {
            Spacer(Modifier.width(4.dp))
            Text(timeAgo(m.time), color = Sub.copy(alpha = 0.72f), fontSize = 11.sp)
        }
    }
    if (askResend) {
        AlertDialog(
            onDismissRequest = { askResend = false },
            title = { Text("从此处重新生成?") },
            text = { Text("这条回复及之后的内容会被清除,然后让模型重新作答。") },
            confirmButton = {
                TextButton(onClick = {
                    askResend = false
                    // v0.6.4 fix: Store.resendFrom requires a user message id (m.from == null).
                    // Locate the closest preceding user message before this assistant reply.
                    val list = store.chat(chatId)
                    val idx = list.indexOfFirst { it.id == m.id }
                    val prevUser = if (idx > 0) list.subList(0, idx).lastOrNull { it.from == null } else null
                    if (prevUser != null && !prevUser.relayedByBix) {
                        store.resendFrom(chatId, prevUser.id)
                    } else {
                        android.widget.Toast.makeText(ctx, "未找到对应的上一条提问", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }) { Text("重新生成") }
            },
            dismissButton = { TextButton(onClick = { askResend = false }) { Text("取消") } }
        )
    }
    if (askDelete) {
        AlertDialog(
            onDismissRequest = { askDelete = false },
            title = { Text("删除这条回复?") },
            text = { Text("仅删除这一条消息,不影响上下文其余对话。") },
            confirmButton = {
                TextButton(onClick = {
                    askDelete = false
                    val list = store.chat(chatId)
                    val idx = list.indexOfFirst { it.id == m.id }
                    if (idx >= 0) {
                        list.removeAt(idx)
                        store.save()
                    }
                }) { Text("删除", color = BeeDanger) }
            },
            dismissButton = { TextButton(onClick = { askDelete = false }) { Text("取消") } }
        )
    }
}

private val SUMMARY_KEYS = listOf("command", "path", "url", "bot_name", "query", "title", "name", "text", "package", "action")
private val EXIT_RE = Regex("""\[exit (-?\d+)\]""")

private fun parseArgs(args: String): org.json.JSONObject? =
    try { org.json.JSONObject(args) } catch (_: Exception) { null }

/** One-line summary of a tool call's arguments (command / path / target), at most ~60 chars. */
private fun toolSummary(args: String): String {
    val o = parseArgs(args)
    val raw: String = if (o == null) {
        args
    } else {
        var pick: String? = null
        for (k in SUMMARY_KEYS) {
            if (o.has(k) && !o.isNull(k)) { pick = o.opt(k)?.toString().orEmpty(); break }
        }
        if (pick == null) {
            val keys = o.keys()
            if (keys.hasNext()) pick = o.opt(keys.next())?.toString().orEmpty()
        }
        pick ?: ""
    }
    val one = raw.replace(Regex("\\s+"), " ").trim()
    return if (one.length > 60) one.take(60) + "…" else one
}

private fun prettyArgs(args: String): String {
    val o = parseArgs(args) ?: return args
    val keys = o.keys()
    val sb = StringBuilder()
    while (keys.hasNext()) {
        val k = keys.next()
        if (sb.isNotEmpty()) sb.append('\n')
        sb.append(k).append(": ").append(o.opt(k)?.toString().orEmpty())
    }
    return sb.toString().ifBlank { args }
}

/** Coral dot shown when a call did not succeed (blocked by the safety policy, or non-zero exit). */
private fun toolBadge(t: ToolCall): Boolean {
    if (t.output.startsWith("【安全策略已拦截】")) return true
    val m = EXIT_RE.findAll(t.output).lastOrNull()
    return m != null && m.groupValues[1] != "0"
}

/**
 * Unified Bix Execution & Thinking Summary Box:
 *  - Collapsed: ONE single Liquid Glass capsule with animated Bix on the left (typing on pixel laptop,
 *    thinking, or drilling mini-Bix squad) and concise command summary or last-line "…thinking" on the right.
 *  - Expanded: Half-height Liquid Glass bottom sheet ("摘要") so the upper screen stays visible; Bix gets
 *    bounced up onto the top roof of the sheet with squash-and-stretch landing and continues its live action,
 *    while individual rows inside the timeline stay clean without repeating Bix.
 */
@Composable
fun ToolsPanel(
    tools: List<ToolCall>, scopeKey: String, live: Boolean,
    store: Store? = null, chatId: String = "", botId: String? = null,
    thoughtText: String = "", answerBlank: Boolean = false
) {
    var showSummary by remember { mutableStateOf(false) }
    val runningIdx = if (live) tools.indexOfFirst { it.output.isBlank() } else -1
    val done = tools.count { it.output.isNotBlank() }
    val isLiveThinking = live && runningIdx < 0 && (thoughtText.isNotBlank() || answerBlank)

    val currentBixAction = when {
        runningIdx >= 0 -> classifyToolBixAction(tools[runningIdx].name)
        isLiveThinking -> BixAction.Thinking
        tools.any { toolBadge(it) } -> BixAction.Dizzy
        tools.isNotEmpty() -> BixAction.Done
        else -> BixAction.Done
    }

    val collapsedText = when {
        runningIdx >= 0 -> humanToolSummary(tools[runningIdx])
        isLiveThinking -> formatLastThinkingLine(thoughtText)
        tools.size == 1 -> "${humanToolSummary(tools[0])} · 完成"
        tools.size > 1 -> "已完成 $done 步 · ${humanToolSummary(tools.last())}"
        thoughtText.isNotBlank() -> formatLastThinkingLine(thoughtText)
        else -> "已完成"
    }

    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        // v0.9.0: the whole tool timeline is one quiet row (no card); tap for the step list.
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp)
                .clip(RoundedCornerShape(HiveSpace.radiusRow))
                .clickable { showSummary = true }
                .padding(horizontal = 2.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (runningIdx >= 0 || isLiveThinking) {
                BixScene(action = currentBixAction, compact = true)
            } else {
                Box(Modifier.size(20.dp).clip(CircleShape).background(HiveColors.surfaceHigh), contentAlignment = Alignment.Center) {
                    Icon(Ic.Check, null, tint = HiveColors.ink2, modifier = Modifier.size(12.dp))
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(
                collapsedText,
                color = if (runningIdx >= 0 || isLiveThinking) Fg else HiveColors.ink3,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (tools.any { toolBadge(it) }) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(BeeDanger))
                Spacer(Modifier.width(6.dp))
            }
            Icon(Ic.Chevron, null, tint = Sub, modifier = Modifier.size(16.dp))
        }
    }

    if (showSummary) {
        Dialog(
            onDismissRequest = { showSummary = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
        ) {
            val stepBadge = when {
                tools.isNotEmpty() -> "${tools.size} 步"
                thoughtText.isNotBlank() -> "思考"
                else -> ""
            }
            BixSummaryHalfSheet(
                title = "摘要",
                subtitle = stepBadge,
                bixAction = currentBixAction,
                visible = true,
                onDismiss = { showSummary = false }
            ) {
                var expandThought by remember { mutableStateOf(tools.isEmpty()) }
                val expandedTools = remember(scopeKey) {
                    mutableStateListOf<String>().apply {
                        if (tools.size == 1) add(tools[0].id)
                    }
                }

                // Thinking timeline entry (Claude-style subtle dot on rail, NO Bix beside it)
                if (thoughtText.isNotBlank() || isLiveThinking) {
                    val lastLine = formatLastThinkingLine(thoughtText)
                    val isLastRow = tools.isEmpty()
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                            .clickable { expandThought = !expandThought }
                    ) {
                        Column(
                            Modifier.width(36.dp).fillMaxSize().padding(vertical = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                Modifier
                                    .size(if (isLiveThinking) 10.dp else 8.dp)
                                    .clip(CircleShape)
                                    .background(if (isLiveThinking) ThemeAccent else Sub.copy(alpha = 0.55f))
                            )
                            if (!isLastRow) {
                                Spacer(Modifier.height(4.dp))
                                Box(Modifier.width(1.5.dp).weight(1f).background(HAIRLINE))
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f).padding(bottom = 14.dp)) {
                            Text(
                                if (expandThought && thoughtText.isNotBlank()) thoughtText else lastLine,
                                style = HiveSerif.Thinking(),
                                maxLines = if (expandThought) Int.MAX_VALUE else 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                // Tool execution timeline entries (clean terminal rail icons, NO Bix beside rows)
                tools.forEachIndexed { i, t ->
                    val running = live && i == runningIdx
                    val isOpen = t.id in expandedTools
                    val summaryTitle = humanToolSummary(t)
                    val argLine = toolSummary(t.args)
                    SummaryStepRow(
                        icon = Ic.Terminal,
                        name = summaryTitle,
                        detail = if (argLine.isNotBlank() && argLine != summaryTitle) "${t.name} · $argLine" else t.name,
                        running = running,
                        last = i == tools.lastIndex,
                        onClick = {
                            if (isOpen) expandedTools.remove(t.id) else expandedTools.add(t.id)
                        }
                    )
                    if (store != null && !running && isOpen) {
                        ToolDetail(t, ToolActions(store, chatId, botId))
                    }
                }
            }
        }
    }
}

/** What the expanded tool row can do: copy always; re-run only for shell calls in a writable chat. */
class ToolActions(val store: Store, val chatId: String, val botId: String?)

/** Text placed on the clipboard by "复制": the bare command for shell, otherwise the raw JSON arguments. */
private fun copyText(t: ToolCall): String {
    val o = parseArgs(t.args)
    return if (t.name == "shell" && o != null && o.has("command")) o.optString("command") else t.args
}

/** Detail block for one tool call inside the Summary sheet: args, output, copy / re-run actions. */
@Composable
private fun ToolDetail(t: ToolCall, actions: ToolActions) {
    Column(Modifier.fillMaxWidth().padding(start = 44.dp, bottom = 4.dp)) {
        // Tool screenshots (e.g. phone_task captures) — restored during landing verification;
        // the reskin's first pass dropped this block that the old inline rows had.
        if (t.image.isNotBlank()) {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            val bmp = remember(t.image) {
                runCatching { android.graphics.BitmapFactory.decodeFile(t.image) }.getOrNull()
            }
            if (bmp != null) {
                Text("截图", color = Sub, fontSize = 11.sp)
                Image(
                    bmp.asImageBitmap(), "屏幕截图",
                    Modifier.fillMaxWidth().heightIn(max = 320.dp).clip(RoundedCornerShape(10.dp))
                        .padding(top = 4.dp, bottom = 10.dp),
                    contentScale = androidx.compose.ui.layout.ContentScale.FillWidth
                )
            }
        }
        if (t.output.isNotBlank() || t.args.isNotBlank()) {
            Text("参数", color = Sub, fontSize = 11.sp)
            Text(
                prettyArgs(t.args), color = Fg, fontSize = 13.sp, fontFamily = HiveFonts.Mono,
                modifier = Modifier.padding(top = 2.dp, bottom = 8.dp)
            )
            Text("输出", color = Sub, fontSize = 11.sp)
            Box(Modifier.fillMaxWidth().heightIn(max = 220.dp).padding(top = 2.dp)) {
                val empty = t.output.isBlank()
                Text(
                    if (empty) "(无输出)" else t.output,
                    color = if (empty) Sub else Fg, fontSize = 13.sp, fontFamily = HiveFonts.Mono,
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            }
            ToolActionRow(t, actions)
        }
    }
}

@Composable
private fun ToolActionRow(t: ToolCall, a: ToolActions) {
    val ctx = LocalContext.current
    val canRerun = t.name == "shell" && a.botId != null &&
        (a.chatId.startsWith("bot:") || a.chatId.startsWith("group:") || a.chatId == AGENT_ID)
    var ask by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SmallChip("复制" + if (t.name == "shell") "命令" else "参数") { copySensitive(ctx, "tool", copyText(t)) }
        if (t.output.isNotBlank()) SmallChip("复制输出") { copySensitive(ctx, "tool output", t.output) }
        if (canRerun) SmallChip("重跑") { ask = true }
    }
    if (ask) {
        AlertDialog(
            onDismissRequest = { ask = false },
            title = { Text("重跑这条命令?") },
            text = { Text(copyText(t), fontFamily = HiveFonts.Mono, fontSize = 13.sp) },
            confirmButton = {
                TextButton(onClick = {
                    ask = false
                    val msg = a.store.rerunTool(a.chatId, a.botId ?: "", t)
                    if (msg != null) android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
                }) { Text("重跑") }
            },
            dismissButton = { TextButton(onClick = { ask = false }) { Text("取消") } }
        )
    }
}

@Composable
fun SmallChip(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    HiveChipPill(text, selected = false, enabled = enabled, onClick = onClick)
}

/** Three-dot loading indicator shown while a Bot is preparing its reply — coral, sequentially lit. */
@Composable
fun ThinkingDots(compact: Boolean = false) {
    val t = rememberInfiniteTransition(label = "dots")
    val phase by t.animateFloat(
        initialValue = 0f, targetValue = 3f,
        animationSpec = infiniteRepeatable(tween(1200, easing = LinearEasing)),
        label = "phase"
    )
    Row(
        Modifier.padding(vertical = if (compact) 0.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for (i in 0..2) {
            Box(
                Modifier.size(if (compact) 5.dp else 7.dp).clip(CircleShape)
                    .background(if (phase.toInt() == i) ThemeAccent else ThemeAccent.copy(alpha = 0.28f))
            )
        }
    }
}

@Composable
fun Field(
    label: String, value: String, onChange: (String) -> Unit,
    singleLine: Boolean = true, keyboard: KeyboardType = KeyboardType.Text,
    visual: VisualTransformation = VisualTransformation.None, minLines: Int = 1,
    trailing: @Composable (() -> Unit)? = null
) {
    Box(Modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = value, onValueChange = onChange, label = { Text(label) },
            textStyle = HiveType.body,
            singleLine = singleLine, minLines = minLines, visualTransformation = visual,
            keyboardOptions = KeyboardOptions(keyboardType = keyboard),
            trailingIcon = trailing,
            shape = RoundedCornerShape(HiveSpace.radiusRow),
            modifier = Modifier.fillMaxWidth(),
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Fg, unfocusedTextColor = Fg,
                focusedContainerColor = HiveColors.surface, unfocusedContainerColor = HiveColors.surface,
                focusedBorderColor = ThemeAccent, unfocusedBorderColor = HiveColors.hairline,
                focusedLabelColor = ThemeAccent, unfocusedLabelColor = Sub, cursorColor = ThemeAccent
            )
        )
    }
}

@Composable
fun PillButton(text: String, filled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) {
    // v0.9.0: primary = accent pill, secondary = surface-high pill (design-system buttons).
    HiveButton(text, modifier = modifier, kind = if (filled) HiveButtonKind.Primary else HiveButtonKind.Secondary, onClick = onClick)
}

@Composable
fun EditBotScreen(store: Store, botId: String?, go: (Screen) -> Unit) {
    val old = store.bot(botId)
    var confirmRelease by remember { mutableStateOf(false) }
    if (confirmRelease && old != null) BixReleaseDialog(store, old, { confirmRelease = false }) { go(Screen.BotMode) }
    var name by remember { mutableStateOf(old?.name ?: "") }
    var prompt by remember { mutableStateOf(old?.prompt ?: PRESETS[1].prompt) }
    var preset by remember { mutableStateOf(if (old == null) PRESETS[1].name else "自定义") }
    var isManager by remember { mutableStateOf(old?.isManager ?: PRESETS[1].manager) }
    val skillSel = remember { mutableStateListOf<String>().apply { addAll(old?.skillIds ?: emptyList()) } }
    val ctxBot = LocalContext.current
    var shellAppr by remember { mutableStateOf(old?.shellApproval ?: false) }
    var multimodal by remember { mutableStateOf(old?.let { ModelPrefs.isMultimodal(it.id, ctxBot) } ?: true) }
    var reasoningEffort by remember { mutableStateOf(old?.let { ModelPrefs.reasoningEffort(it.id, ctxBot) } ?: "auto") }
    var baseUrl by remember { mutableStateOf(old?.baseUrl ?: "https://api.openai.com/v1") }
    var model by remember { mutableStateOf(old?.model ?: "gpt-4o-mini") }
    var key by remember { mutableStateOf(old?.apiKey ?: "") }
    var allowInsecureHttp by remember { mutableStateOf(old?.allowInsecureHttp ?: false) }
    var showKey by remember { mutableStateOf(false) }
    var providerId by remember { mutableStateOf(old?.providerId ?: "") }
    var models by remember { mutableStateOf<List<String>>(emptyList()) }
    var modelMsg by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val back = { go(if (botId != null) Screen.Chat("bot:$botId") else Screen.Home) }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            HiveIconButton(Ic.Back, "返回", onClick = { back() })
            Spacer(Modifier.width(12.dp))
            Text(if (old == null) "新建 Bot" else "编辑 Bot", style = HiveSerif.SheetTitle())
        }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Field("名字", name, { name = it })
            Text("预设", color = Sub, fontSize = 13.sp)
            LiquidChoice(
                options = PRESETS.map { it.name },
                selected = PRESETS.indexOfFirst { it.name == preset },
                onSelect = { i ->
                    val p = PRESETS[i]
                    preset = p.name; prompt = p.prompt; isManager = p.manager
                    if (name.isBlank() && p.prompt.isNotEmpty()) name = p.name
                }
            )
            Field("System Prompt", prompt, { prompt = it; preset = "自定义" }, singleLine = false, minLines = 5)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("总经理", color = Fg, fontSize = 15.sp)
                    Text("可立项、派工、审查员工成果", color = Sub, fontSize = 13.sp)
                }
                LiquidSwitch(checked = isManager, onCheckedChange = { isManager = it })
            }
            HorizontalDivider(color = Line)
            Text("连接(Provider 预设一次配置、处处复用;或为这个 Bot 单独填写)", color = Sub, fontSize = 13.sp)
            LiquidChoice(
                options = listOf("自定义") + store.providers.map { it.name },
                selected = if (providerId.isEmpty()) 0 else store.providers.indexOfFirst { it.id == providerId }.let { if (it < 0) -1 else it + 1 },
                onSelect = { i ->
                    if (i == 0) providerId = "" else { providerId = store.providers[i - 1].id; models = emptyList(); modelMsg = "" }
                }
            )
            val prov = store.provider(providerId)
            if (prov != null) {
                Text("使用预设「${prov.name}」:${prov.baseUrl} · Key 已保存在预设中(在设置里管理)", color = Sub, fontSize = 13.sp)
            } else {
                if (store.providers.isEmpty()) Text("还没有预设:可在「设置 → Provider 预设」里添加,之后所有 Bot 直接选用", color = Sub, fontSize = 13.sp)
                Field("Base URL", baseUrl, { baseUrl = it }, keyboard = KeyboardType.Uri)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("允许 HTTP 明文连接", color = Fg, fontSize = 15.sp)
                        Text("仅对可信的本地或内网 API 开启,HTTP 可能泄露 API Key", color = Sub, fontSize = 11.sp)
                    }
                    LiquidSwitch(checked = allowInsecureHttp, onCheckedChange = { allowInsecureHttp = it })
                }
                // Plain text keyboard + visual masking: never triggers the system secure keyboard,
                // so paste/copy always works.
                Field(
                    "API Key", key, { key = it }, keyboard = KeyboardType.Uri,
                    visual = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailing = {
                        TextButton(onClick = { showKey = !showKey }) { Text(if (showKey) "隐藏" else "显示", color = Sub) }
                    }
                )
            }
            Field("模型名", model, { model = it }, keyboard = KeyboardType.Uri)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = {
                    val eu = prov?.baseUrl ?: baseUrl; val ek = prov?.apiKey ?: key; val eh = prov?.allowInsecureHttp ?: allowInsecureHttp
                    modelMsg = "拉取中…"
                    scope.launch {
                        try {
                            models = ModelsApi.list(eu, ek, eh)
                            modelMsg = "共 ${models.size} 个模型,点选即可填入"
                        } catch (e: Exception) {
                            modelMsg = "拉取失败:${e.message}"
                        }
                    }
                }) { Text("从服务商拉取模型列表", color = Fg, fontSize = 13.sp) }
                if (modelMsg.isNotBlank()) Text(modelMsg, color = Sub, fontSize = 13.sp, modifier = Modifier.weight(1f))
            }
            if (models.isNotEmpty()) {
                SearchableModelList(
                    models = models,
                    selectedModel = model,
                    onPick = { model = it },
                    inlineMaxHeight = 240.dp
                )
            }
            ModelCapabilitiesSection(
                botId = old?.id ?: "",
                multimodal = multimodal,
                onMultimodalChange = { multimodal = it },
                reasoningEffort = reasoningEffort,
                onReasoningChange = { reasoningEffort = it }
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Shell 命令先经我批准", color = Fg, fontSize = 15.sp)
                    Text("开启后,它每次想执行命令都会先在对话里发一张批准卡,你点执行才会真跑(安全策略拦截仍然先生效)", color = Sub, fontSize = 11.sp)
                }
                LiquidSwitch(checked = shellAppr, onCheckedChange = { shellAppr = it })
            }
            Text("技能包", color = Fg, fontSize = 15.sp)
            SkillsPicker(store, skillSel)
            store.persistenceError.value?.let {
                Text(it, color = BeeDanger, fontSize = 13.sp)
            }
            Spacer(Modifier.height(4.dp))
        }
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            PillButton("保存", modifier = Modifier.fillMaxWidth()) {
                if (name.isNotBlank()) {
                    val id = old?.id ?: UUID.randomUUID().toString().take(8)
                    val provToSave = store.provider(providerId)
                    // v0.9.2: keep what this screen does not edit (engine mode, CLI settings, avatar, parked
                    // settings of the other mode) — editing the Key-mode model must not reset a CLI agent.
                    fun keep(nb: Bot) = BixIdentity.keepSettings(old, nb)
                    val saved = if (provToSave != null) {
                        store.saveBot(keep(Bot(id, name.trim(), prompt, provToSave.baseUrl, "", model.trim(), isManager, provToSave.allowInsecureHttp, provToSave.id, skillSel.toList(), shellAppr)))
                    } else {
                        store.saveBot(keep(Bot(id, name.trim(), prompt, baseUrl.trim(), key.trim(), model.trim(), isManager, allowInsecureHttp, "", skillSel.toList(), shellAppr)))
                    }
                    if (saved) {
                        ModelPrefs.setMultimodal(ctxBot, id, multimodal)
                        ModelPrefs.setReasoningEffort(ctxBot, id, reasoningEffort)
                        go(Screen.Chat("bot:$id"))
                    }
                }
            }
            if (old != null) PillButton("复制这个 Bot(不含对话)", filled = false, modifier = Modifier.fillMaxWidth()) {
                val copy = store.duplicateBot(old.id)
                if (copy != null) go(Screen.EditBot(copy.id))
            }
            if (old != null && BixRetention.eligible(old)) PillButton("释放这个 Bot", filled = false, modifier = Modifier.fillMaxWidth()) {
                confirmRelease = true
            }
        }
    }
}

@Composable
fun NewGroupScreen(store: Store, go: (Screen) -> Unit) {
    var name by remember { mutableStateOf("") }
    val picked = remember { mutableStateListOf<String>() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            HiveIconButton(Ic.Back, "返回", onClick = LocalHiveBack.current)
            Spacer(Modifier.width(12.dp))
            Text("新建群聊", style = HiveSerif.SheetTitle())
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            Field("群名", name, { name = it })
            Spacer(Modifier.height(12.dp))
            Text("选择成员", color = Sub, fontSize = 13.sp)
            if (store.bots.isEmpty()) Text("还没有 Bot,先去新建几个", color = Sub, modifier = Modifier.padding(top = 12.dp))
            // v0.9.2: at most GroupRules.MAX_MEMBERS agents per group; the 7th cannot be picked.
            val full = !GroupRules.canAdd(picked.size)
            Text("已选 ${picked.size} / ${GroupRules.MAX_MEMBERS}" + if (full) " · ${GroupRules.FULL_MESSAGE}，取消一个才能再选" else "",
                color = if (full) HiveColors.danger else Sub, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            store.bots.forEach { b ->
                val on = b.id in picked
                val enabled = on || !full
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = enabled) { if (on) picked.remove(b.id) else if (GroupRules.canAdd(picked.size)) picked.add(b.id) }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Avatar("bot:${b.id}", 40.dp)
                    Spacer(Modifier.width(12.dp))
                    Text(b.name, color = if (enabled) Fg else Sub, modifier = Modifier.weight(1f))
                    Checkbox(checked = on, enabled = enabled, onCheckedChange = { if (!it) picked.remove(b.id) else if (GroupRules.canAdd(picked.size)) picked.add(b.id) })
                }
            }
        }
        var groupError by remember { mutableStateOf("") }
        if (groupError.isNotBlank()) Text(groupError, color = HiveColors.danger, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 20.dp))
        PillButton("创建", modifier = Modifier.fillMaxWidth().padding(20.dp)) {
            if (name.isNotBlank()) {
                val g = Group(UUID.randomUUID().toString().take(8), name.trim(), picked.toList())
                val err = store.addGroup(g)
                if (err == null) go(Screen.Chat("group:${g.id}")) else groupError = err
            } else groupError = "先给群起个名字"
        }
    }
}
