package app.opengrok

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import app.opengrok.ThemeAccent
import java.util.Calendar

/** Opens the app-wide history / work-status drawer (provided by [App]). */
val LocalOpenDrawer = staticCompositionLocalOf<() -> Unit> { {} }

val ACTIVE_STAGES = setOf(Stage.PLANNING, Stage.AWAIT_CONFIRM, Stage.EXECUTING, Stage.REVIEWING, Stage.REPORTING)

// ---------------------------------------------------------------- UI-only persisted state

/** Remembers when each chat was last opened (drawer ordering) and the last Bot-mode chat (mode switch target). */
object UiState {
    private var prefs: SharedPreferences? = null
    val opened = mutableStateMapOf<String, Long>()
    var lastBotChat: String? = null
        private set

    var deviceMode by mutableStateOf(false)
        private set
    fun selectAgent(value: Boolean) {
        deviceMode = value
        prefs?.edit()?.putBoolean("device_mode", value)?.apply()
    }

    fun init(ctx: Context) {
        if (prefs != null) return
        val p = ctx.applicationContext.getSharedPreferences("ui_state", Context.MODE_PRIVATE)
        prefs = p
        deviceMode = p.getBoolean("device_mode", false)
        lastBotChat = p.getString("last_bot_chat", null)
        try {
            val o = JSONObject(p.getString("opened", "{}") ?: "{}")
            for (k in o.keys()) opened[k] = o.optLong(k)
        } catch (_: Exception) {
        }
    }

    fun touch(id: String) {
        opened[id] = System.currentTimeMillis()
        if (opened.size > 300) {
            val drop = opened.entries.sortedBy { it.value }.take(opened.size - 300).map { it.key }
            for (k in drop) opened.remove(k)
        }
        if (id.startsWith("bot:") || id.startsWith("group:")) lastBotChat = id
        prefs?.edit()?.putString("opened", JSONObject(opened.toMap()).toString())?.putString("last_bot_chat", lastBotChat)?.apply()
    }
}

/** Where the "Bot" capsule leads: the most recently opened Bot/group chat, else the first one, else Bot creation. */
fun resolveBotTarget(store: Store): Screen {
    val chats = store.chatList().filter { it.startsWith("bot:") || it.startsWith("group:") }
    val last = UiState.lastBotChat
    return when {
        last != null && last in chats -> Screen.Chat(last)
        chats.isNotEmpty() -> Screen.Chat(chats.first())
        else -> Screen.EditBot(null)
    }
}

// ---------------------------------------------------------------- greetings

private fun hello(): String {
    val h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
    return when {
        h < 5 -> "夜深了"
        h < 11 -> "早上好"
        h < 14 -> "中午好"
        h < 18 -> "下午好"
        else -> "晚上好"
    }
}

fun timeAgo(ms: Long): String {
    if (ms <= 0) return ""
    val d = System.currentTimeMillis() - ms
    return when {
        d < 60_000L -> "刚刚"
        d < 3_600_000L -> "${d / 60_000L} 分钟前"
        d < 86_400_000L -> "${d / 3_600_000L} 小时前"
        d < 7 * 86_400_000L -> "${d / 86_400_000L} 天前"
        else -> java.text.SimpleDateFormat("MM-dd", java.util.Locale.getDefault()).format(java.util.Date(ms))
    }
}

// ---------------------------------------------------------------- history model

data class ChatEntry(
    val key: String,
    val title: String,
    val preview: String,
    val tag: String,
    val seed: String,
    val group: Boolean,
    val busy: Boolean,
    val time: Long,
    val screen: Screen,
    val sessionId: String? = null,
    val pinned: Boolean = false
)

private fun oneLine(s: String) = s.replace(Regex("\\s+"), " ").trim().take(80)

/** All conversations (Bots, groups, private threads, the live Agent chat and archived Agent chats), newest first; pinned ones first. */
fun buildEntries(store: Store): List<ChatEntry> {
    val out = mutableListOf<ChatEntry>()
    for (id in store.chatList()) {
        val last = store.chat(id).lastOrNull { it.text.isNotBlank() }?.text ?: store.subtitle(id)
        val tag = when {
            id.startsWith("bot:") -> "Bot"
            id.startsWith("group:") -> "群聊"
            else -> "私聊"
        }
        out.add(ChatEntry(id, store.title(id), oneLine(last), tag, id, !id.startsWith("bot:"),
            id in store.busy, UiState.opened[id] ?: 0L, Screen.Chat(id), pinned = id in store.pinned))
    }
    if (store.agent.value != null) {
        val last = store.chat(AGENT_ID).lastOrNull { it.text.isNotBlank() }?.text ?: "设备 Agent"
        out.add(ChatEntry(AGENT_ID, store.title(AGENT_ID), oneLine(last), "Agent", AGENT_ID, false,
            AGENT_ID in store.busy, UiState.opened[AGENT_ID] ?: 0L, Screen.AgentChat, pinned = AGENT_ID in store.pinned))
    }
    for (s in store.agentSessions) {
        val last = store.chat("agentarc:${s.id}").lastOrNull { it.text.isNotBlank() }?.text ?: ""
        out.add(ChatEntry("agentarc:${s.id}", s.title, oneLine(last), "Agent", "agentarc:${s.id}", false,
            false, s.time, Screen.AgentChat, s.id, pinned = false))
    }
    // Pinned entries float to the top (still newest-first within each group).
    return out.sortedWith(compareByDescending<ChatEntry> { it.pinned }.thenByDescending { it.time })
}

private fun openEntry(store: Store, e: ChatEntry, go: (Screen) -> Unit) {
    if (e.sessionId != null) store.openAgentSession(e.sessionId)
    go(e.screen)
}

// ---------------------------------------------------------------- shared pieces

/** Shared small desktop-companion mark used in empty states and the drawer. */
@Composable
fun BrandOrb(size: Dp) {
    Box(Modifier.size(size * 2.25f), contentAlignment = Alignment.Center) {
        PixelBeePet(size = size * 1.55f, mood = BeeMood.Cheerful)
    }
}

/** v0.9.0: slim top bar for the older full-screen pages — back on the left, settings on the right. */
@Composable
fun AppTopBar(store: Store, current: String, go: (Screen) -> Unit) {
    Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        HiveIconButton(Ic.Back, "返回", onClick = LocalHiveBack.current)
        Spacer(Modifier.weight(1f))
        HiveIconButton(Ic.Gear, "设置", onClick = { go(Screen.Settings) })
    }
}

/** Conversation header under the top bar: serif title centred, actions right (STUDY §2.4). */
@Composable
fun ChatSubHeader(seed: String, group: Boolean, title: String, subtitle: String, actions: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 2.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            // Bot (project) name carries the serif — the reference app sets project names in serif.
            Text(title, style = HiveType.headline, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) Text(subtitle, style = HiveType.caption, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        actions()
    }
}

/** Small rounded text button for chat headers. */
@Composable
fun HeaderPill(text: String, icon: ImageVector, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.pressBounce(enabled = enabled, onClick = onClick)
            .harmonyGlass(thickness = ImmersiveThickness.ULTRA_THIN, radius = 999.dp, fallbackBg = Card)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = if (enabled) Fg else Sub, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text(text, color = if (enabled) Fg else Sub, fontSize = 13.sp)
    }
}

/** Shown in the middle of an empty conversation: interactive Bix mascot, serif title, grey hint. */
@Composable
fun EmptyChatHint(title: String, hint: String) {
    val isAgent = title.contains("Agent", ignoreCase = true) || hint.contains("Agent", ignoreCase = true)
    Column(Modifier.fillMaxSize().padding(horizontal = 40.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        InteractiveBixHero(isAgent = isAgent)
        Spacer(Modifier.height(10.dp))
        Text(title, style = HiveSerif.Title(22.sp), textAlign = TextAlign.Center)
        Spacer(Modifier.height(6.dp))
        Text(hint, color = Sub, fontSize = 13.sp, textAlign = TextAlign.Center, lineHeight = 19.sp)
    }
}
