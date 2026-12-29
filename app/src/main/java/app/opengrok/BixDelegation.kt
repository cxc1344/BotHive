package app.opengrok

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class BixProfileDraft(
    val id: String, val ownerId: String, val name: String, val systemPrompt: String, val source: String = "",
    val modelProposed: Boolean = false, val relayText: String = "", val expiresAt: Long = 0L
)

internal data class BixProfileReceipt(
    val proposalId: String, val ownerId: String, val requestId: String, val childId: String,
    val name: String, val byModel: Boolean, val at: Long = System.currentTimeMillis()
)

internal data class BixDispatchReceipt(
    val id: String, val ownerId: String, val childId: String, val childName: String, val task: String, val phase: String,
    val sessionId: String = "", val taskId: String = "", val at: Long = System.currentTimeMillis(), val error: String = ""
)

/** An explicit human turn can prepare data, but only the trusted, foreground approval can create
 * a profile. Recording the draft never blocks a model turn or starts a child. */
internal class BixDelegation(private val store: Store) {
    val profileDrafts = mutableStateMapOf<String, BixProfileDraft>()
    val profileReceipts = mutableStateListOf<BixProfileReceipt>()
    val receipts = mutableStateListOf<BixDispatchReceipt>() // historical tasks; never updated by creation
    private val staged = mutableMapOf<String, BixProfileReceipt>()
    private val proposals = mutableMapOf<String, PendingProfile>()
    private val saves = mutableStateMapOf<String, String>()
    private val recording = mutableStateMapOf<String, Boolean>()
    private val closed = linkedMapOf<String, Long>()
    private val refreshing = mutableSetOf<String>()
    private val ttl = 30L * 60_000L
    val profileIssues = mutableStateMapOf<String, String>()
    val profileEditors = mutableStateMapOf<String, String>()
    fun modelEditor(ownerId: String, id: String) {
        if (foreground(ownerId) && profileDrafts[id]?.let { it.ownerId == ownerId && it.modelProposed } == true)
            profileEditors[ownerId] = id
    }
    private val validCallId = Regex("^h_[a-f0-9]{12}$")
    private val validSession = Regex("^s_[a-f0-9]{12}$")
    private val validHumanId = Regex("^[A-Za-z0-9_-]{1,120}$")
    // Keep parity with the native bridge's receipt checks; never preserve a hard credential in
    // model-origin profile fields or echo it in a result. Ordinary manually written profiles are unchanged.
    private val profileCredential = Regex("""(?i)\b(?:(?:sk-(?:proj-)?|sk-ant-|ibk_|gh[pousr]_)[A-Za-z0-9_-]{12,}|Bearer\s+[A-Za-z0-9._+/=-]{12,})|(?:https?|socks5h?)://[^/?#@\s]+@""")
    private fun containsProfileCredential(s: String): Boolean =
        profileCredential.containsMatchIn(s) || LeakGuard.scan(s).any {
            it == LeakGuard.PRIVATE_KEY || it == LeakGuard.BEARER || it == LeakGuard.API_KEY
        }
    private data class NativeProfile(
        val callId: String, val botId: String, val sessionId: String, val primary: String, val humanId: String,
        val source: String, val name: String, val instructions: String, val relayOriginal: String,
        val createdAt: Long, val expiresAt: Long
    ) {
        fun json() = JSONObject().put("id", callId).put("botId", botId).put("sessionId", sessionId)
            .put("primarySessionId", primary).put("humanId", humanId).put("humanRequest", source)
            .put("relayOriginal", relayOriginal).put("hiveScope", "bix-profile").put("tool", "bix_create_profile")
            .put("createdAt", createdAt).put("expiresAt", expiresAt)
            .put("args", JSONObject().put("name", name).put("instructions", instructions))
    }
    private data class PendingProfile(
        val ownerId: String, val requestId: String, val native: NativeProfile?, val original: String,
        val engine: String, val expiresAt: Long
    )
    private data class Provision(val draftId: String? = null, val issue: String = "") {
        val ok get() = draftId != null
        fun text() = if (ok) "子 Bot 草稿已准备好。请点对话里的批准卡；批准前不会创建或转交。" else issue
        fun json(): JSONObject = JSONObject().put("recorded", ok).put("ok", ok).put("isError", !ok)
            .put("draftId", draftId.orEmpty()).put("text", text())
    }

    fun isBusy(child: String) = saves.containsValue(child)
    fun profileSaving(id: String) = saves.containsKey(id)
    fun inlineDraft(ownerId: String) = profileDrafts.values.firstOrNull {
        it.ownerId == ownerId && it.modelProposed && recording[it.id] != true
    }

    fun openProfileDraft(ownerId: String, name: String = "", systemPrompt: String = "", source: String = ""): String? {
        if ((ownerId.isNotEmpty() && store.bot(ownerId) == null) || ownerId in store.changingBots) return null
        val existing = profileDrafts.values.firstOrNull { it.ownerId == ownerId && !it.modelProposed }
        if (existing != null) return existing.id
        val id = "profile_" + UUID.randomUUID()
        profileDrafts[id] = BixProfileDraft(id, ownerId, name.trim().takeIf(::validName) ?: suggestProfileName(),
            systemPrompt.takeIf(::validPrompt).orEmpty(), LeakGuard.mask(Vault.redact(source.take(500))))
        return id
    }

    private fun originalApiHuman(ownerId: String, requestId: String): Msg? {
        if (!requestId.startsWith("p_")) return null
        val humanId = requestId.removePrefix("p_")
        if (!validHumanId.matches(humanId)) return null
        return store.chat("bot:$ownerId").firstOrNull {
            it.id == humanId && it.role == "user" && it.from == null && !it.relayedByBix
        }
    }

    suspend fun proposeFromChat(ownerId: String, requestId: String, name: String, systemPrompt: String,
        source: String): Pair<String, Boolean> = withContext(Dispatchers.Main) {
        val outcome = if (originalApiHuman(ownerId, requestId)?.text == source)
            recordModel(ownerId, requestId, name, systemPrompt, source, null)
        else Provision(issue = "未核实到由你发出的创建请求，没有创建资料。")
        outcome.text() to !outcome.ok
    }

    /** Only used with a ready proposal read from the authenticated session list, never a Device call. */
    suspend fun proposeNative(c: JSONObject): JSONObject = withContext(Dispatchers.Main) {
        val n = readNative(c)
        val b = n?.let { store.bot(it.botId) }
        val outcome = if (n != null && b?.isCli == true && b.cliSessionId == n.primary)
            recordModel(n.botId, "n_" + n.humanId, n.name, n.instructions, n.source, n)
        else Provision(issue = "没有核实到这段 Bot 对话的创建授权，未创建资料。")
        outcome.json()
    }

    suspend fun syncNative(ownerId: String, sid: String) = withContext(Dispatchers.Main) {
        val current = store.bot(ownerId)?.takeIf { it.isCli && it.cliSessionId == sid } ?: return@withContext
        if (!validSession.matches(sid) || !validHumanId.matches(ownerId) || !refreshing.add(ownerId)) return@withContext
        try {
            val state = CliHub.aget(store.appContext(), "/v1/hive/profiles?botId=" + ownerId + "&sessionId=" + sid, 6)
            val data = state.optJSONArray("calls") ?: return@withContext
            if (store.bot(ownerId)?.let { it.cliSessionId == sid && it.engine == current.engine } != true)
                return@withContext
            val currentIds = (0 until data.length().coerceAtMost(16)).mapNotNull { i ->
                data.optJSONObject(i)?.takeIf { it.optString("botId") == ownerId && it.optString("sessionId") == sid }
            }
            val live = currentIds.mapTo(mutableSetOf()) { it.optString("id") }
            var changed = false
            for ((id, pending) in proposals.toMap()) if (pending.ownerId == ownerId && pending.native != null &&
                (pending.native.sessionId != sid || id !in live) && !profileSaving(id) && recording[id] != true) {
                removeDraft(id); changed = true
            }
            if (changed) store.save()
            for (c in currentIds) proposeNative(c)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { /* Retain the pending card on a temporary transport error; check on click. */ }
        finally { refreshing.remove(ownerId) }
    }

    private fun readNative(call: JSONObject): NativeProfile? {
        val id = call.optString("id")
        val bot = call.optString("botId")
        val session = call.optString("sessionId")
        val primary = call.optString("primarySessionId").ifBlank { session }
        val human = call.optString("humanId")
        val source = call.optString("humanRequest")
        val created = call.optLong("createdAt")
        val expires = call.optLong("expiresAt")
        val args = call.optJSONObject("args") ?: return null
        val now = System.currentTimeMillis()
        if (call.optString("hiveScope") != "bix-profile" || call.optString("tool") != "bix_create_profile" ||
            !validCallId.matches(id) || !validSession.matches(session) || session != primary ||
            !validHumanId.matches(bot) || !validHumanId.matches(human) || source.isBlank() || source.length > 2400 ||
            created !in (now - ttl)..(now + 2_000) || expires <= now || expires - created !in 1..ttl ||
            args.length() != 2 || args.opt("name") !is String || args.opt("instructions") !is String) return null
        val relayOriginal = call.optString("relayOriginal")
        if (relayOriginal.isNotBlank()) {
            val combo = BixRelayIntent.combined(relayOriginal) ?: return null
            if (BixProfileIntent.withoutRelay(combo.creation) != BixProfileIntent.withoutRelay(source) ||
                BixRelayIntent.containsCredential(combo.text)) return null
        }
        return NativeProfile(id, bot, session, primary, human, source, args.getString("name"), args.getString("instructions"),
            relayOriginal, created, expires)
    }

    private fun foreground(ownerId: String): Boolean =
        ownerId.isNotBlank() && ownerId != AGENT_ID && store.appVisible && store.visibleBot.value == ownerId &&
            store.bot(ownerId) != null && ownerId !in store.changingBots

    private suspend fun recordModel(ownerId: String, requestId: String, name: String, instructions: String,
        source: String, native: NativeProfile?): Provision {
        val owner = store.bot(ownerId)?.takeIf { it.id != AGENT_ID && it.id !in store.changingBots }
        val intent = BixProfileIntent.parse(source)
        if (owner == null || intent == null) return Provision(issue = "没有有效的创建授权，没有创建子 Bot。")
        if (containsProfileCredential(name) || containsProfileCredential(instructions))
            return Provision(issue = "资料里疑似含密钥或令牌，未保存。请去掉凭据后重试。")
        profileReceipts.firstOrNull { it.ownerId == ownerId && it.requestId == requestId }?.let { receipt ->
            if (native != null && receipt.proposalId == native.callId) nativeResult(native, receipt)
            return Provision(issue = "这次申请已保存过，不会再建一次。")
        }
        val already = proposals.entries.firstOrNull { it.value.ownerId == ownerId && it.value.requestId == requestId }
        if (already != null) return Provision(already.key)
        val now = System.currentTimeMillis()
        if (proposals.values.count { it.ownerId == ownerId && it.expiresAt > now } >= 3)
            return Provision(issue = "已有三份资料等你批准，先处理对话里的批准卡。")
        val id = native?.callId ?: "profile_" + UUID.randomUUID()
        if (id in profileDrafts || closed[id]?.let { it > now } == true)
            return Provision(issue = "这份申请已经处理过。")
        val original = if (native == null) source else native.relayOriginal
        val task = BixRelayIntent.combined(original)?.text.orEmpty()
        if (BixRelayIntent.containsCredential(task)) return Provision(issue = "转交原话疑似包含凭据，没有提交。")
        val expiry = native?.expiresAt ?: (now + ttl)
        val wanted = intent.name.ifBlank { name }.trim()
        if (intent.name.isNotBlank() && taken(wanted)) {
            val existing = store.bots.any { it.name.equals(wanted, true) }
            val issue = if (existing) "已经有「$wanted」了。想找它的话，直接说要转告什么就好。"
                else "「$wanted」还在已释放列表里，可以从侧栏恢复。"
            if (native != null) {
                closeId(id, expiry)
                note(ownerId, issue)
                nativeResult(native, null, issue)
            }
            return Provision(issue = issue)
        }
        val safeName = wanted.takeIf { validName(it) && !taken(it) } ?: suggestProfileName()
        val prompt = intent.systemPrompt.ifBlank { instructions }.trim().takeIf(::validPrompt) ?: BixProfileIntent.DEFAULT_ROLE
        if (containsProfileCredential(safeName) || containsProfileCredential(prompt))
            return Provision(issue = "资料里疑似含密钥或令牌，未保存。")
        recording[id] = true
        proposals[id] = PendingProfile(ownerId, requestId, native, original, owner.engine, expiry)
        profileDrafts[id] = BixProfileDraft(id, ownerId, safeName, prompt,
            LeakGuard.mask(Vault.redact(source.take(500))), true, task, expiry)
        return try {
            if (store.save() && store.awaitSaved()) Provision(id)
            else {
                removeDraft(id)
                Provision(issue = "草稿暂未保存成功，没有创建子 Bot。可以再试一次。")
            }
        } finally { recording.remove(id) }
    }

    fun suggestProfileName(): String {
        val set = listOf("纸鸢", "松灯", "墨禾", "小砚", "星澄", "风栖", "浮羽", "霜叶", "拾光", "篁响", "青岫", "白渡")
        val used = store.bots.map { it.name } + store.releasedBots.map { it.bot.name } + profileDrafts.values.map { it.name }
        return set.shuffled().firstOrNull { name -> used.none { it.equals(name, ignoreCase = true) } }
            ?: generateSequence(2) { it + 1 }.map { "纸鸢 $it" }.first { name -> used.none { it.equals(name, ignoreCase = true) } }
    }

    fun declineProfile(id: String) {
        if (profileSaving(id) || recording[id] == true) return
        val pending = proposals[id]
        if (pending != null && !foreground(pending.ownerId)) return
        if (profileDrafts[id] == null) return
        removeDraft(id)
        if (pending != null) {
            closeId(id, pending.expiresAt)
            store.save()
            pending.native?.let { n -> store.scope.launch { nativeResult(n, null) } }
        }
    }

    /** Only explicit App UI approval reaches this. Relay approval covers exactly draft.relayText. */
    fun confirmProfile(id: String, name: String, systemPrompt: String, relayApproved: Boolean = false,
        onResult: (botId: String?, error: String?) -> Unit): String? {
        val draft = profileDrafts[id] ?: return "这次确认已结束"
        val pending = proposals[id]
        val owner = if (draft.ownerId.isBlank()) store.bix else
            store.bot(draft.ownerId)?.takeIf { it.id !in store.changingBots } ?: return "这段对话的 Bot 已不可用"
        val exactName = name.trim()
        val prompt = systemPrompt.trim()
        if (!validName(exactName)) return "名字限 1–32 字，不能包含控制字符"
        if (!validPrompt(prompt)) return "请输入系统提示词，最多 8000 字"
        if (draft.modelProposed && (containsProfileCredential(exactName) || containsProfileCredential(prompt)))
            return "资料里疑似含密钥或令牌，请删除这部分再保存"
        if (taken(exactName)) return "这个名字已经在使用，请换一个"
        if (recording[id] == true || profileSaving(id) || saves.isNotEmpty()) return "正在保存资料，请稍等"
        if (draft.modelProposed && (pending == null || !foreground(draft.ownerId))) return "请先回到提出创建的对话"
        if (pending != null && pending.expiresAt <= System.currentTimeMillis()) {
            removeDraft(id)
            store.save()
            return "批准卡已过期，没有创建。请重新发起。"
        }
        val child = createProfile(owner, exactName, prompt)
        val receipt = BixProfileReceipt(id, draft.ownerId, pending?.requestId ?: id, child.id, child.name, pending != null)
        profileIssues.remove(id)
        saves[id] = child.id
        store.scope.launch {
            var durable = false
            try {
                val native = pending?.native
                if (native != null && !stillNative(native)) {
                    val issue = "未能重新核实这张批准卡。没有创建；回到原对话重试。"
                    profileIssues[id] = issue
                    onResult(null, issue)
                    return@launch
                }
                if (pending != null && (!foreground(pending.ownerId) || pending.expiresAt <= System.currentTimeMillis() ||
                        store.bot(pending.ownerId)?.engine != pending.engine ||
                        (native == null && originalApiHuman(pending.ownerId, pending.requestId)?.text != pending.original))) {
                    val issue = "原对话、设置或批准时限已变化，没有创建。"
                    onResult(null, issue)
                    return@launch
                }
                if (taken(exactName)) {
                    onResult(null, "这个名字已经在使用，请换一个")
                    return@launch
                }
                // Preserve atomicity: the staged receipt and the profile are one local snapshot.
                staged[id] = receipt
                val scheduled = store.saveBot(child, announce = false)
                if (scheduled) store.changingBots[child.id] = true
                durable = scheduled && store.awaitSaved()
                if (!durable) {
                    onResult(null, "没有保存成功，资料还在这儿，可以重试")
                    return@launch
                }
                val saved = store.bot(child.id) ?: run {
                    onResult(null, "未找到新资料，请查看子 Bot 列表")
                    return@launch
                }
                profileReceipts.add(0, receipt)
                while (profileReceipts.size > 180) profileReceipts.removeAt(profileReceipts.lastIndex)
                removeDraft(id)
                store.flight.value = BixFlight(saved, true)
                store.changingBots.remove(child.id)
                store.save()
                if (pending != null) {
                    note(pending.ownerId, "已创建子 Bot「" + saved.name + "」。" + if (draft.relayText.isBlank()) "现在可以直接告诉我要转达什么。" else "")
                    store.bixRelay.afterCreated(pending.ownerId, pending.original, saved.id,
                        authorizeImmediately = relayApproved && draft.relayText.isNotBlank())
                    if (native != null) nativeResult(native, receipt)
                }
                onResult(saved.id, null)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onResult(null, "没有确认结果，请先查看子 Bot 列表")
            } finally {
                staged.remove(id)
                if (!durable && store.bots.removeAll { it.id == child.id }) store.save()
                store.changingBots.remove(child.id)
                saves.remove(id)
            }
        }
        return null
    }

    private fun removeDraft(id: String) {
        profileEditors.entries.removeAll { it.value == id }
        profileDrafts.remove(id)
        proposals.remove(id)
        profileIssues.remove(id)
    }

    private fun closeId(id: String, expiry: Long) {
        closed[id] = expiry
        closed.entries.removeAll { it.value <= System.currentTimeMillis() }
        while (closed.size > 180) closed.remove(closed.keys.first())
    }

    private fun note(ownerId: String, text: String) {
        if (store.bot(ownerId) != null) {
            store.chat("bot:$ownerId").add(Msg(role = "assistant", from = ownerId, text = text))
            store.save()
        }
    }

    private suspend fun stillNative(n: NativeProfile): Boolean {
        val body = JSONObject().put("botId", n.botId).put("sessionId", n.sessionId).put("humanId", n.humanId).put("commit", true)
        val response = try { CliHub.apost(store.appContext(), "/v1/hive/" + n.callId + "/check", body, 8) }
                       catch (e: CancellationException) { throw e } catch (_: Exception) { return false }
        val permit = response.optJSONObject("call") ?: return false
        return response.optBoolean("ok") && response.optBoolean("pending") && readNative(permit) == n &&
            store.bot(n.botId)?.let { it.isCli && it.cliSessionId == n.primary } == true
    }

    private suspend fun nativeResult(n: NativeProfile, r: BixProfileReceipt?, reason: String = "用户取消创建子 Bot。") {
        val body = JSONObject().put("sourceBotId", n.botId).put("sessionId", n.sessionId).put("humanId", n.humanId)
            .put("ok", r != null).put("isError", r == null)
            .put("text", if (r == null) reason else "App 已保存子 Bot。")
        if (r != null) body.put("botId", r.childId).put("name", r.name)
        try { CliHub.apost(store.appContext(), "/v1/hive/" + n.callId + "/result", body, 6) }
        catch (e: CancellationException) { throw e } catch (_: Exception) { /* Local durable receipt prevents repeats. */ }
    }

    private fun createProfile(owner: Bot?, name: String, prompt: String): Bot {
        val id = "bix_" + UUID.randomUUID().toString().replace("-", "").take(20)
        if (owner?.isCli == true) {
            val preferred = store.bixDialogue.taskSelection(owner)
            return Bot(id, name, prompt, "", "", "", engine = owner.engine,
                cliModel = preferred?.model ?: owner.cliModel, cliEffort = preferred?.effort.orEmpty(),
                cliMode = "default", shellApproval = true, computer = "local", allowDispatch = false)
        }
        val preset = store.provider(owner?.providerId)
        return Bot(id, name, prompt, "", "", owner?.model.orEmpty(), providerId = preset?.id.orEmpty(),
            shellApproval = true, computer = "local", allowDispatch = false)
    }

    private fun taken(name: String) = (store.bots + store.releasedBots.map { it.bot }).any { it.name.equals(name, true) }
    private fun validName(name: String) = name.isNotBlank() && name.length <= 32 &&
        name.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }
    private fun validPrompt(prompt: String) = prompt.isNotBlank() && prompt.length <= 8000 && '\u0000' !in prompt

    fun expireChild(id: String) {
        receipts.removeAll { it.childId == id }
        profileDrafts.filterValues { it.ownerId == id }.keys.forEach(::declineProfile)
        // Keep a minimal tombstone/idempotency key even after a released profile is purged.
        for (i in profileReceipts.indices) if (profileReceipts[i].childId == id)
            profileReceipts[i] = profileReceipts[i].copy(name = "")
    }

    internal fun encodeDrafts(): JSONObject {
        val now = System.currentTimeMillis()
        val items = proposals.mapNotNull { (id, p) ->
            val d = profileDrafts[id] ?: return@mapNotNull null
            if (p.expiresAt <= now || id in staged) return@mapNotNull null
            JSONObject().put("id", id).put("owner", p.ownerId).put("request", p.requestId)
                .put("engine", p.engine).put("expiresAt", p.expiresAt).put("original", p.original)
                .put("name", d.name).put("prompt", d.systemPrompt).put("source", d.source)
                .putOpt("native", p.native?.json())
        }.take(64)
        return JSONObject().put("pending", JSONArray(items)).put("closed", JSONArray(
            closed.filterValues { it > now }.map { JSONObject().put("id", it.key).put("at", it.value) }
        ))
    }

    internal fun restoreDrafts(o: JSONObject?) {
        val now = System.currentTimeMillis()
        val closedItems = o?.optJSONArray("closed")
        for (i in 0 until (closedItems?.length() ?: 0).coerceAtMost(180)) {
            val record = closedItems?.optJSONObject(i) ?: continue
            val id = record.optString("id")
            val at = record.optLong("at")
            if (id.length in 1..80 && at in (now + 1)..(now + ttl + 2_000)) closed[id] = at
        }
        val items = o?.optJSONArray("pending")
        for (i in 0 until (items?.length() ?: 0).coerceAtMost(64)) {
            val j = items?.optJSONObject(i) ?: continue
            val id = j.optString("id")
            val ownerId = j.optString("owner")
            val request = j.optString("request")
            val expiry = j.optLong("expiresAt")
            val owner = store.bot(ownerId) ?: continue
            val name = j.optString("name")
            val prompt = j.optString("prompt")
            val original = j.optString("original")
            val native = if (j.has("native")) readNative(j.optJSONObject("native") ?: continue) ?: continue else null
            if (id in closed || id in profileDrafts || expiry !in (now + 1)..(now + ttl + 2_000) ||
                !validName(name) || !validPrompt(prompt) || containsProfileCredential(name) || containsProfileCredential(prompt) ||
                owner.engine != j.optString("engine") || profileReceipts.any { it.ownerId == ownerId && it.requestId == request })
                continue
            if (native != null) {
                if (!owner.isCli || owner.cliSessionId != native.primary || native.botId != ownerId ||
                    id != native.callId || request != "n_" + native.humanId || expiry != native.expiresAt ||
                    original != native.relayOriginal) continue
            } else if (!id.startsWith("profile_") || originalApiHuman(ownerId, request)?.text != original ||
                BixProfileIntent.parse(original) == null) continue
            val words = BixRelayIntent.combined(original)?.text.orEmpty()
            if (BixRelayIntent.containsCredential(words)) continue
            proposals[id] = PendingProfile(ownerId, request, native, original, owner.engine, expiry)
            profileDrafts[id] = BixProfileDraft(id, ownerId, name, prompt, j.optString("source").take(500), true, words, expiry)
        }
    }

    internal fun encodeProfiles(): JSONArray = JSONArray(
        (staged.values + profileReceipts).distinctBy { it.proposalId }.take(180).map {
            JSONObject().put("id", it.proposalId).put("owner", it.ownerId).put("request", it.requestId)
                .put("child", it.childId).put("name", it.name).put("model", it.byModel).put("at", it.at)
        }
    )

    internal fun restoreProfiles(j: JSONArray?) {
        profileReceipts.clear()
        if (j == null) return
        for (i in 0 until j.length().coerceAtMost(180)) {
            val o = j.optJSONObject(i) ?: continue
            val id = o.optString("id")
            val request = o.optString("request")
            val child = o.optString("child")
            if (id.length !in 1..80 || request.length !in 1..125 || !child.matches(Regex("bix_[a-f0-9]{20}")) ||
                profileReceipts.any { it.proposalId == id }) continue
            profileReceipts.add(BixProfileReceipt(id, o.optString("owner"), request, child, o.optString("name").take(32),
                o.optBoolean("model"), o.optLong("at")))
        }
    }

    internal fun encode(): JSONArray = JSONArray(receipts.map { r ->
        JSONObject().put("id", r.id).put("owner", r.ownerId).put("child", r.childId).put("name", r.childName)
            .put("task", r.task).put("phase", r.phase).put("session", r.sessionId).put("tid", r.taskId)
            .put("at", r.at).put("err", r.error)
    })
    internal fun restore(j: JSONArray?) {
        receipts.clear()
        if (j == null) return
        for (i in 0 until j.length().coerceAtMost(60)) {
            val o = j.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank() || id.length > 80 || receipts.any { it.id == id }) continue
            val status = o.optString("phase")
            receipts.add(BixDispatchReceipt(id, o.optString("owner"), o.optString("child"), o.optString("name"),
                o.optString("task").take(4000), if (status in setOf("saving","created")) "unknown" else status,
                o.optString("session"), o.optString("tid"), o.optLong("at"), o.optString("err")))
        }
    }
}
