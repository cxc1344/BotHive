package app.opengrok

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class BixGroupDraft(
    val id: String, val ownerId: String, val name: String, val memberIds: List<String>,
    val memberNames: List<String>, val brief: String, val expiresAt: Long
)

/** Model may only propose a group. The foreground card is the sole create-and-kickoff entry.
 * Approval never resumes the parent model. */
internal class BixGroup(private val store: Store) {
    private data class Native(val session: String, val human: String)
    private data class Pending(val draft: BixGroupDraft, val native: Native)
    val drafts = mutableStateMapOf<String, BixGroupDraft>()
    val issues = mutableStateMapOf<String, String>()
    val busy = mutableStateMapOf<String, Boolean>()
    private val pending = mutableMapOf<String, Pending>()
    private val quiet = mutableSetOf<String>()
    private val refresh = mutableSetOf<String>()
    private val draftId = Regex("g_[a-f0-9]{12}")
    private val sid = Regex("s_[a-f0-9]{12}")
    private val nativeHuman = Regex("(?:u|resume)_[a-f0-9-]{36}")
    private val identity = Regex("[A-Za-z0-9_-]{1,64}")
    private val ttl = 30 * 60_000L
    private val delivered = mutableSetOf<String>()

    private fun foreground(id: String) = store.appVisible && store.visibleBot.value == id &&
        store.bix?.id == id && id !in store.changingBots

    private fun local(b: Bot) = b.computer == "local" && b.cloudMachineId.isBlank() &&
        b.id !in store.changingBots && (b.bixRoot || !b.isCli || b.cliMode !in setOf("auto", "bypass"))

    private fun members() = store.bots.filter { BixRoster.available(it, store.changingBots.keys) }

    suspend fun syncNative(ownerId: String, lease: CliChatLease) = withContext(Dispatchers.Main) {
        val owner = store.bix?.takeIf { it.id == ownerId && it.isCli && it.cliSessionId == lease.id && local(it) }
            ?: return@withContext
        if (!sid.matches(lease.id) || !refresh.add(ownerId)) return@withContext
        try {
            val values = CliHub.aget(store.appContext(), "/v1/hive/groups?botId=$ownerId&sessionId=${lease.id}", 6)
                .optJSONArray("calls") ?: return@withContext
            if (store.bix?.let { it.id == ownerId && it.cliSessionId == lease.id && it.engine == owner.engine } != true ||
                busy[ownerId] == true) return@withContext
            val loaded = (0 until minOf(8, values.length())).mapNotNull { i ->
                nativeDraft(values.optJSONObject(i) ?: return@mapNotNull null, owner, lease)
            }
            if (loaded.size != 1) {
                if (pending[ownerId] != null) clear(ownerId)
                return@withContext
            }
            val found = loaded.single()
            if (found.draft.id in quiet) return@withContext
            if (pending[ownerId]?.draft?.id == found.draft.id && pending[ownerId]?.draft == found.draft) return@withContext
            pending[ownerId] = found
            drafts[ownerId] = found.draft
            issues.remove(ownerId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { /* Keep the card; approve rechecks. */ }
        finally { refresh.remove(ownerId) }
    }

    private fun nativeDraft(json: JSONObject, owner: Bot, lease: CliChatLease): Pending? {
        val id = json.optString("id")
        val name = json.optString("name").trim()
        val brief = BixHandoffIntent.safeBrief(json.optString("brief")) ?: return null
        val ids = json.optJSONArray("memberIds") ?: return null
        val names = json.optJSONArray("memberNames") ?: return null
        if (ids.length() != names.length()) return null
        val memberIds = (0 until ids.length()).map { ids.optString(it) }
        val memberNames = (0 until names.length()).map { names.optString(it) }
        val live = memberIds.mapIndexed { i, memberId ->
            members().singleOrNull { it.id == memberId && it.name == memberNames[i] }
        }
        if (live.any { it == null } || GroupRules.validate(memberIds) != null) return null
        val human = json.optString("humanId")
        val created = json.optLong("createdAt")
        val expiry = json.optLong("expiresAt")
        val now = System.currentTimeMillis()
        if (!draftId.matches(id) || json.optString("botId") != owner.id || json.optString("sessionId") != lease.id ||
            !nativeHuman.matches(human) || name.length !in 1..32 || BixRelayIntent.containsCredential(name) ||
            created !in (now - ttl)..(now + 2_000) || expiry <= now || expiry - created != ttl) return null
        return Pending(BixGroupDraft(id, owner.id, name, memberIds, memberNames, brief, expiry), Native(lease.id, human))
    }

    fun dismiss(ownerId: String, id: String) {
        val p = pending[ownerId]?.takeIf { it.draft.id == id } ?: return
        if (!foreground(ownerId) || busy[ownerId] == true) return
        if (quiet.add(id) && quiet.size > 96) quiet.remove(quiet.first())
        clear(ownerId)
        store.scope.launch {
            runCatching { CliHub.apost(store.appContext(), "/v1/hive/groups/$id/dismiss",
                JSONObject().put("botId", ownerId).put("sessionId", p.native.session).put("humanId", p.native.human), 6) }
        }
    }

    fun approve(ownerId: String, id: String) {
        val p = pending[ownerId]?.takeIf { it.draft.id == id } ?: return
        if (busy[ownerId] == true || !foreground(ownerId)) return
        if (!allowed(p)) {
            issues[ownerId] = "成员、对话或确认时限已经变了，没有建群。"
            return
        }
        busy[ownerId] = true
        store.scope.launch {
            try { deliver(p) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { issues[ownerId] = "没能建好这个协作群，没有自动重试。" }
            finally { busy.remove(ownerId) }
        }
    }

    private fun allowed(p: Pending): Boolean {
        val d = p.draft
        val owner = store.bix?.takeIf { it.id == d.ownerId && local(it) && it.isCli } ?: return false
        if (!foreground(owner.id) || pending[owner.id]?.draft != d || d.expiresAt <= System.currentTimeMillis()) return false
        if (owner.cliSessionId != p.native.session) return false
        return d.memberIds.mapIndexed { i, id -> members().singleOrNull { it.id == id && it.name == d.memberNames[i] } }
            .none { it == null } && GroupRules.validate(d.memberIds) == null
    }

    private suspend fun deliver(p: Pending) {
        val d = p.draft
        if (!allowed(p)) return fail(p, "成员或会话已变化，没有建群。")
        val ctx = store.appContext()
        val origin = CliHub.aget(ctx, "/v1/sessions/${p.native.session}/events?after=999999999", 6)
        if (!allowed(p) || origin.optJSONObject("meta")?.optString("botId") != d.ownerId)
            return fail(p, "原会话连接已改变，没有建群。")
        val acknowledged = try {
            val r = CliHub.apost(ctx, "/v1/bix/group", JSONObject()
                .put("id", d.id).put("botId", d.ownerId).put("sessionId", p.native.session)
                .put("humanId", p.native.human).put("name", d.name)
                .put("memberIds", JSONArray(d.memberIds)).put("brief", d.brief)
                .put("bridgeInstance", origin.optString("bridgeInstance")), 12)
            r.optBoolean("ok") && r.optBoolean("accepted")
        } catch (e: CancellationException) { throw e }
        catch (e: CliBridgeRejected) {
            if (e.status in setOf(400, 401, 403, 404, 409, 413, 422, 507)) {
                fail(p, "核对没有通过，没有建群。"); return
            }
            false
        } catch (_: Exception) { false }
        if (!acknowledged) return fail(p, "暂时不能确认这次建群，没有重试。")
        val groupId = groupIdFor(d.id)
        val existing = store.groups.firstOrNull { it.id == groupId }
        if (existing == null) {
            val err = store.addGroup(Group(groupId, d.name, d.memberIds))
            if (err != null) return fail(p, err)
        } else if (existing.memberIds != d.memberIds || existing.name != d.name) {
            return fail(p, "这个协作群已经存在，但成员或名字对不上，没有再建一次。")
        }
        clear(d.ownerId)
        note(d.ownerId, "group_created_" + d.id, "协作群「${d.name}」已经建好。成员会先各自看自己那一块，没有新内容就保持安静。你可以在侧栏打开这个群。")
        if (delivered.add(d.id) && store.chat("group:$groupId").none { it.role == "user" && it.from == null && it.text == d.brief })
            store.send("group:$groupId", d.brief)
        store.save()
        store.scope.launch { BixResume.afterGroup(store, d.ownerId, groupId, d.brief) }
    }

    internal fun groupIdFor(draftId: String) = draftId.removePrefix("g_")

    private fun fail(p: Pending, issue: String) { issues[p.draft.ownerId] = issue }

    private fun clear(owner: String) {
        pending.remove(owner); drafts.remove(owner); issues.remove(owner)
    }

    private fun note(owner: String, id: String, text: String) {
        val b = store.bix?.takeIf { it.id == owner } ?: return
        val rows = store.chat("bot:$owner")
        if (rows.none { it.id == id }) {
            rows.add(Msg(id = id, role = "assistant", from = b.id, text = text))
            store.save()
        }
    }
}
