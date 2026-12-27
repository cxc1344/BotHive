package app.opengrok

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

/** One App-owned follow-up after a confirmed collaboration action. Never chains. */
internal object BixResume {
    private val pending = mutableSetOf<String>()
    private val used = mutableSetOf<String>()

    fun afterApproval(store: Store, ownerId: String, key: String, text: String) {
        if (ownerId.isBlank() || key.isBlank() || text.isBlank() || key.startsWith("resume:") || !used.add(key)) return
        store.scope.launch {
            delay(350)
            once(store, ownerId, key, text)
        }
    }

    suspend fun afterGroup(store: Store, ownerId: String, groupId: String, brief: String) {
        val key = "group:$groupId"
        if (!used.add(key)) return
        val chatId = "group:$groupId"
        var waits = 0
        while (chatId in store.busy && waits < 80) {
            delay(400)
            waits++
        }
        val replies = withContext(Dispatchers.Main) {
            store.chat(chatId).filter { it.role == "assistant" && it.text.isNotBlank() }
                .takeLast(8).joinToString("\n\n") { row ->
                    val name = row.from?.let { store.bot(it)?.name }.orEmpty().ifBlank { "成员" }
                    name + "：\n" + LeakGuard.mask(Vault.redact(row.text)).take(1200)
                }
        }
        once(store, ownerId, key, "协作群这一轮已经结束。请根据下面的回复汇总一次，然后停下，不要再拉人。\n分工：$brief\n\n$replies")
    }

    private suspend fun once(store: Store, ownerId: String, key: String, text: String) {
        if (!pending.add(ownerId)) return
        try {
            val owner = withContext(Dispatchers.Main) { store.bix?.takeIf { it.id == ownerId && it.isCli } } ?: return
            val sid = owner.cliSessionId
            if (!sid.matches(Regex("s_[a-f0-9]{12}"))) return
            val leaseBridge = CliHub.aget(store.appContext(), "/v1/sessions/$sid/events?after=999999999", 8)
                .optString("bridgeInstance")
            if (leaseBridge.isBlank()) return
            val selection = store.bixDialogue.cliSelection(owner, BixLane.DIALOGUE) ?: return
            val cid = "resume_" + UUID.randomUUID()
            CliHub.apost(store.appContext(), "/v1/sessions/$sid/send", JSONObject()
                .put("clientMsgId", cid).put("text", text.take(2400)).put("bridgeInstance", leaseBridge)
                .put("botId", owner.id).put("engine", owner.engine).put("resumeTurn", true)
                .put("selection", selection.json()).put("roster", BixRoster.json(store)), 12)
        } catch (_: Exception) {
            used.remove(key)
        } finally {
            pending.remove(ownerId)
        }
    }
}
