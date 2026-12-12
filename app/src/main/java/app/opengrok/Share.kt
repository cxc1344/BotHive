package app.opengrok

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.service.quicksettings.TileService
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

// =====================================================================================================
// v0.9.0「瘦身」: three everyday entry points — share sheet, Quick Settings tile, deep-link constants.
// =====================================================================================================

/** openRequest value: open 对话 with the composer focused. */
const val OPEN_COMPOSE = "__compose__"
/** openRequest value: open the 任务 tab. */
const val OPEN_TASKS = "__tasks__"
const val EXTRA_START_VOICE = "start_voice"
const val EXTRA_FOCUS_COMPOSER = "focus_composer"

/** One-shot requests for the Home composer (set by the tile, consumed by HomeScreen). */
object ComposeRequest {
    val focus = mutableStateOf(false)
    val voice = mutableStateOf(false)
}

/** Content shared into the app from another app. */
class SharedPayload(
    val text: String,
    val items: List<AttachItem>,
    /** Files that could not be read or were over the size limit. */
    val skipped: Int
) {
    val isEmpty: Boolean get() = text.isBlank() && items.isEmpty()
    fun summary(): String = buildString {
        if (text.isNotBlank()) append(text.replace(Regex("\\s+"), " ").take(60))
        if (items.isNotEmpty()) {
            if (isNotEmpty()) append(" · ")
            val imgs = items.count { it.mime.startsWith("image/") }
            val files = items.size - imgs
            if (imgs > 0) append("$imgs 张图片")
            if (files > 0) { if (imgs > 0) append("、"); append("$files 个文件") }
        }
    }
}

/**
 * Holds shared content between the share trampoline and the chat it lands in.
 * [pending] drives the「发给哪个 Bot」sheet; [drafts] are picked up once by the chosen chat.
 */
object ShareInbox {
    val pending = mutableStateOf<SharedPayload?>(null)
    private val drafts = mutableStateMapOf<String, SharedPayload>()

    fun choose(chatId: String) {
        val p = pending.value ?: return
        drafts[chatId] = p
        pending.value = null
    }

    fun cancel() { pending.value = null }

    /** Takes (and removes) the draft waiting for [chatId], if any. */
    fun takeDraft(chatId: String): SharedPayload? = drafts.remove(chatId)

    const val MAX_FILES = 10
    const val MAX_BYTES = 25 * 1024 * 1024

    /** Reads a SEND / SEND_MULTIPLE intent. Call off the main thread (it copies file bytes). */
    fun parse(ctx: Context, intent: Intent): SharedPayload? {
        val action = intent.action ?: return null
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return null
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty().trim()
        val body = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty().trim()
        val text = when {
            subject.isNotEmpty() && body.isNotEmpty() && !body.startsWith(subject) -> "$subject\n$body"
            body.isNotEmpty() -> body
            else -> subject
        }
        val uris = mutableListOf<Uri>()
        if (action == Intent.ACTION_SEND) {
            streamExtra(intent)?.let { uris.add(it) }
        } else {
            uris.addAll(streamListExtra(intent))
        }
        val items = mutableListOf<AttachItem>()
        var skipped = 0
        for (uri in uris.distinct()) {
            if (items.size >= MAX_FILES) { skipped++; continue }
            val item = readUri(ctx, uri, intent.type)
            if (item != null) items.add(item) else skipped++
        }
        val payload = SharedPayload(text, items, skipped)
        return if (payload.isEmpty && skipped == 0) null else payload
    }

    @Suppress("DEPRECATION")
    private fun streamExtra(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri

    @Suppress("DEPRECATION")
    private fun streamListExtra(intent: Intent): List<Uri> =
        (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))?.filterNotNull() ?: emptyList()

    /** Copies one shared file into memory the same way the in-app file picker does (≤ 25 MB). */
    private fun readUri(ctx: Context, uri: Uri, fallbackType: String?): AttachItem? = runCatching {
        val cr = ctx.contentResolver
        val mime = cr.getType(uri) ?: fallbackType?.takeIf { !it.endsWith("/*") } ?: "application/octet-stream"
        var name = uri.lastPathSegment?.substringAfterLast('/')?.take(80) ?: "file"
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx)?.let { name = it }
        }
        val bytes = cr.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > MAX_BYTES) return@runCatching null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        } ?: return@runCatching null
        AttachItem(name, mime, bytes)
    }.getOrNull()
}

/**
 * Invisible trampoline registered for ACTION_SEND / SEND_MULTIPLE. It copies the shared content
 * while it still holds the URI grant, then brings MainActivity forward and finishes.
 */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val src = intent
        val app = applicationContext
        Thread {
            val payload = runCatching { ShareInbox.parse(this, src) }.getOrNull()
            runOnUiThread {
                if (payload != null) ShareInbox.pending.value = payload
                runCatching {
                    startActivity(
                        Intent(app, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    )
                }
                if (payload == null) android.widget.Toast.makeText(app, "没有读到可分享的内容", android.widget.Toast.LENGTH_SHORT).show()
                finish()
            }
        }.start()
    }
}

/** Quick Settings tile: opens 对话 with the composer focused and voice input started. */
class QuickComposeTileService : TileService() {
    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(Notify.EXTRA_OPEN_CHAT, OPEN_COMPOSE)
            .putExtra(EXTRA_FOCUS_COMPOSER, true)
            .putExtra(EXTRA_START_VOICE, true)
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                val pi = PendingIntent.getActivity(
                    this, 9001, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
                startActivityAndCollapse(intent)
            }
        }
    }
}

/** Where shared content can go: every Bot, every group, and the device Agent. */
internal fun shareTargets(store: Store): List<Triple<String, String, String>> {
    val out = mutableListOf<Triple<String, String, String>>()
    val recent = UiState.opened
    for (b in store.bots) out.add(Triple("bot:${b.id}", b.name, b.model))
    for (g in store.groups) out.add(Triple("group:${g.id}", g.name, "群聊 · ${g.memberIds.size} 位"))
    store.agent.value?.let { out.add(Triple(AGENT_ID, it.name.ifBlank { "设备 Agent" }, "设备 Agent")) }
    return out.sortedByDescending { recent[it.first] ?: 0L }
}

/** 「发给哪个 Bot」sheet, shown over everything while a share is pending. */
@Composable
fun ShareTargetSheet(store: Store, onOpenChat: (String) -> Unit) {
    val p = ShareInbox.pending.value
    HiveBottomSheet(visible = p != null, title = "发给哪个 Bot", onDismiss = { ShareInbox.cancel() }) {
        if (p == null) return@HiveBottomSheet
        Text(
            p.summary().ifBlank { "分享的内容" } + if (p.skipped > 0) "（${p.skipped} 个文件太大或读不到，已跳过）" else "",
            style = HiveType.caption, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = HiveSpace.margin)
        )
        Spacer(Modifier.height(12.dp))
        val targets = shareTargets(store)
        if (targets.isEmpty()) {
            HiveEmptyState("还没有 Bot，先建一只再来分享")
        } else {
            Column(Modifier.fillMaxWidth()) {
                targets.forEach { (id, name, sub) ->
                    HiveListRow(
                        title = name, subtitle = sub,
                        leading = { Avatar(id, 36.dp, group = id.startsWith("group:")) },
                        onClick = {
                            ShareInbox.choose(id)
                            onOpenChat(id)
                        }
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}
