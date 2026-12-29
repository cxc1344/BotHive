package app.opengrok

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException
import java.io.IOException

internal data class CliChatOwner(val botId: String, val engine: String) {
    fun owns(meta: JSONObject, id: String) = meta.optString("id") == id &&
        meta.optString("botId") == botId && meta.optString("engine") == engine && meta.optString("state") != "closed"
}

internal data class CliChatLease(val owner: CliChatOwner, val id: String, val bridge: String)

internal data class CliChatBatch(val lease: CliChatLease, val meta: JSONObject, val events: JSONArray, val replace: Boolean)

private class CliSessionDetached : IOException("会话已断开，正在重新连接")

/** Replay the same app-owned chat; a new bridge epoch may have fewer retained events and pending deltas. */
internal class CliChatLink(private val owner: CliChatOwner) {
    private var sid = ""
    private var epoch = ""
    private var after = 0L
    private var mv = -1
    private var replace = true

    suspend fun follow(
        open: suspend () -> String,
        poll: suspend (id: String, after: Long, version: Int) -> JSONObject,
        batch: (CliChatBatch) -> Unit,
        disconnected: (String) -> Unit,
        pause: suspend (Long) -> Unit = { delay(it) }
    ) {
        var failures = 0
        // Confirm binding once per entry, rather than reviving a stale navigation argument.
        var bind = true
        mv = -1 // First poll on entry/resume must return fresh metadata immediately, not wait 25 seconds.
        while (currentCoroutineContext().isActive) {
            try {
                if (bind) {
                    val next = open()
                    if (!next.matches(Regex("s_[0-9a-f]{12}"))) throw IOException("会话返回无效")
                    if (sid != next) { sid = next; epoch = ""; rewind() }
                    bind = false
                }
                val r = poll(sid, after, mv)
                val meta = r.optJSONObject("meta") ?: throw IOException("没有读到会话状态")
                if (!owner.owns(meta, sid)) throw CliSessionDetached()
                val instance = r.optString("bridgeInstance")
                val next = r.optLong("next", -1L)
                if (instance.isBlank() || next < 0) throw IOException("会话传输格式不完整")
                val newBridge = epoch.isNotEmpty() && epoch != instance
                if (newBridge || r.optBoolean("resync") || next < after) {
                    rewind()
                    epoch = instance
                    continue // Full replay, never append the old cursor's partial batch.
                }
                val events = r.optJSONArray("events") ?: throw IOException("没有读到会话记录")
                val unseen = JSONArray()
                var seq = after
                for (i in 0 until events.length()) {
                    val event = events.optJSONObject(i) ?: continue
                    val number = event.optLong("seq")
                    if (number > seq && number <= next) { unseen.put(event); seq = number }
                }
                batch(CliChatBatch(CliChatLease(owner, sid, instance), meta, unseen, replace))
                epoch = instance
                replace = false
                after = next
                mv = r.optInt("metaVersion", -1)
                failures = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (e is FileNotFoundException || e is CliSessionDetached) bind = true
                mv = -1 // A transient disconnect is followed by an immediate health snapshot.
                disconnected(e.message.orEmpty().ifBlank { "连接中断，正在重新连接" })
                pause(minOf(8_000L, 350L shl minOf(failures++, 5)))
            }
        }
    }

    private fun rewind() { after = 0L; mv = -1; replace = true }
}

internal class CliBridgeRejected(val status: Int, message: String) : IOException(message)

internal data class CliChatEnvelope(val lease: CliChatLease, val id: String, val text: String,
    val selection: BixCliSelection? = null, val draftText: String = text, val profileIntent: Boolean = false,
    val handoff: BixHandoffIntent.Request? = null, val childContext: JSONObject? = null) {
    fun json() = JSONObject().put("clientMsgId", id).put("text", text).put("bridgeInstance", lease.bridge).apply {
        if (selection != null || profileIntent || handoff != null) put("botId", lease.owner.botId).put("engine", lease.owner.engine)
        selection?.let { put("selection", it.json()) }
        if (selection != null && childContext != null) put("childContext", childContext)
        if (profileIntent) put("profileIntent", true)
        handoff?.let { put("handoffIntent", JSONObject().put("targetId",it.targetId)
            .put("targetName",it.targetName).put("requestedTask",it.requestedTask)) }
    }
}

internal data class CliChatSubmission(val envelope: CliChatEnvelope, val warning: String = "")

/** A lost HTTP reply is not a failed engine turn. Retry only against the same bridge and session. */
internal suspend fun deliverCliChat(
    m: CliChatEnvelope,
    stillOwned: () -> Boolean,
    submit: suspend (CliChatEnvelope) -> JSONObject,
    received: suspend (CliChatEnvelope) -> Boolean,
    pause: suspend (Long) -> Unit = { delay(it) }
): String? {
    for (attempt in 0..2) {
        if (!stillOwned()) break
        try {
            val r = submit(m)
            if (r.optBoolean("accepted") || r.optBoolean("queued") || r.optBoolean("duplicate")) return null
            break
        } catch (e: CancellationException) {
            throw e
        } catch (e: CliBridgeRejected) {
            if (e.status !in listOf(401, 409)) return e.message.orEmpty().ifBlank { "消息未能发送" }
            break
        } catch (_: FileNotFoundException) {
            break
        } catch (_: IOException) {
            if (attempt < 2) pause(600L * (attempt + 1))
        }
    }
    if (stillOwned()) {
        try { if (received(m)) return null }
        catch (e: CancellationException) { throw e }
        catch (_: IOException) { /* Delivery remains uncertain. Never send to another session. */ }
    }
    return "上一条消息没有收到确认。先看聊天里是否已发出，再决定要不要重试。"
}
