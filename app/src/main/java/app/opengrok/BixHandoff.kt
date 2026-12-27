package app.opengrok

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal data class BixHandoffDraft(val id: String, val ownerId: String, val targetId: String, val targetName: String,
    val requestedTask: String, val brief: String, val expiresAt: Long)

/** A model may only draft. The foreground approval below is the sole send entry. A result is
 * one attributed plain-text observation, never a prompt, tool request, file grant or next turn. */
internal class BixHandoff(private val store: Store) {
    private data class Native(val session: String, val epoch: String, val human: String)
    private data class Pending(val draft: BixHandoffDraft, val recipient: Bot, val endpoint: String,
        val ownerEngine: String, val native: Native?, val keyHuman: String = "", val keyRoute: String = "")
    private data class Watch(val id: String, val owner: String, val targetId: String, val name: String,
        val session: String, val engine: String, val expiresAt: Long)
    val drafts = mutableStateMapOf<String, BixHandoffDraft>()
    val issues = mutableStateMapOf<String, String>()
    val busy = mutableStateMapOf<String, Boolean>()
    private val pending = mutableMapOf<String, Pending>()
    private val quiet = mutableSetOf<String>()
    private val preparing = mutableSetOf<String>()
    private val refresh = mutableSetOf<String>()
    private val watches = linkedMapOf<String, Watch>()
    private val activeWatches = mutableSetOf<String>()
    private val draftId = Regex("d_[a-f0-9]{12}")
    private val messageId = Regex("(?:handoff_[a-f0-9]{12}|key_handoff_[a-f0-9-]{36})")
    private val sid = Regex("s_[a-f0-9]{12}")
    private val nativeHuman = Regex("(?:u|resume)_[a-f0-9-]{36}")
    private val identity = Regex("[A-Za-z0-9_-]{1,100}")
    private val ttl = 30 * 60_000L

    private fun foreground(id: String) = store.appVisible && store.visibleBot.value == id &&
        store.bix?.id == id && id !in store.changingBots

    private fun local(b: Bot) = b.computer == "local" && b.cloudMachineId.isBlank() &&
        b.id !in store.changingBots && (b.bixRoot || !b.isCli || b.cliMode !in setOf("auto", "bypass"))

    private fun targets() = store.bots.filter { BixRetention.eligible(it) && local(it) && identity.matches(it.id) }
    private fun target(id: String) = targets().singleOrNull { it.id == id }
    private fun roster() = targets().map { BixHandoffIntent.Target(it.id, it.name, BixRoster.roleOf(it)) }

    fun request(owner: Bot, text: String): BixHandoffIntent.Request? = if (!owner.bixRoot) null else
        BixHandoffIntent.parse(text, roster())

    fun unavailable(owner: Bot, r: BixHandoffIntent.Request): String? {
        val child = target(r.targetId) ?: return "这位子 Bot 目前不在可用的本机列表。"
        if (!local(owner) || owner.isCli != child.isCli)
            return "暂不支持跨这两类运行环境委派。你可以打开子 Bot 对话，或明确使用原话转交。"
        if (drafts[owner.id] != null || busy[owner.id] == true || owner.id in preparing)
            return "先处理当前待批准的委派，本条草稿已保留。"
        if (store.bixRelay.drafts[owner.id] != null || store.bixRelay.busy[owner.id] == true)
            return "还有一条原话转交待处理，本条草稿已保留。"
        return null
    }

    private fun fingerprint(b: Bot) = store.bixRelay.providerFingerprint(b)
    private fun same(a: Bot, b: Bot) = a.copy(cliSessionId = "", bixTouchedAt = 0L, handoff = "") ==
        b.copy(cliSessionId = "", bixTouchedAt = 0L, handoff = "")

    private fun note(owner: String, id: String, text: String) {
        val b = store.bix?.takeIf { it.id == owner } ?: return
        val rows = store.chat("bot:$owner")
        if (rows.none { it.id == id }) {
            rows.add(Msg(id = id, role = "assistant", from = b.id, text = text))
            store.save()
        }
    }

    /** A Key dialogue uses only the explicitly chosen, already configured chat model; no tools. */
    fun prepareKey(owner: Bot, text: String, r: BixHandoffIntent.Request): Boolean {
        if (!foreground(owner.id) || owner.isCli || unavailable(owner, r) != null) return false
        val child = target(r.targetId) ?: return false
        val api = store.bixDialogue.handoffKeyRoute(owner)
        val msg = Msg(role = "user", text = text)
        store.chat("bot:" + owner.id).add(msg)
        store.touchBot(owner.id)
        store.save()
        if (api == null) {
            note(owner.id, "handoff_issue_" + msg.id, "没有可用的对话模型，未拟委派简报。请先配置一条 Key 对话路线。")
            return true
        }
        val keyRoute = fingerprint(api)
        val targetRoute = fingerprint(child)
        preparing.add(owner.id)
        store.scope.launch {
            try {
                val requested = JSONObject().put("target", child.name).put("approvedGoalPreview", r.requestedTask).toString()
                val raw = withTimeoutOrNull(40_000L) { Agent.once(store, api, BRIEF_SYSTEM, requested, omitReasoningOverride = true) }.orEmpty()
                val live = store.bix?.takeIf { it.id == owner.id && !it.isCli && local(it) }
                val next = target(child.id)
                val freshRoute = live?.let(store.bixDialogue::handoffKeyRoute)
                val brief = parseBrief(raw)
                if (live == null || next == null || !same(next, child) || freshRoute == null ||
                    fingerprint(freshRoute) != keyRoute || freshRoute.model != api.model || fingerprint(next) != targetRoute ||
                    brief == null || store.chat("bot:" + owner.id).none { it.id == msg.id && it.role == "user" && it.from == null && it.text == text }) {
                    note(owner.id, "handoff_issue_" + msg.id, "没有得到可核实的委派简报，未发送。")
                    return@launch
                }
                val draft = BixHandoffDraft("key_" + UUID.randomUUID(), owner.id, child.id, child.name,
                    r.requestedTask, brief, System.currentTimeMillis() + ttl)
                pending[owner.id] = Pending(draft, child, targetRoute, owner.engine, null, msg.id, keyRoute)
                drafts[owner.id] = draft
                issues.remove(owner.id)
                note(owner.id, "handoff_draft_" + msg.id, "委派简报已拟好。你批准后我才会发送，子 Bot 的回复会回到这里。")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                note(owner.id, "handoff_issue_" + msg.id, "拟简报时没有取得有效结果，未发送。")
            } finally { preparing.remove(owner.id) }
        }
        return true
    }

    private fun parseBrief(raw: String): String? {
        if (raw.length > BixHandoffIntent.MAX_BRIEF * 2) return null
        val value = runCatching { JSONObject(raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()) }.getOrNull() ?: return null
        if (value.length() != 1 || value.opt("brief") !is String) return null
        return BixHandoffIntent.safeBrief(value.getString("brief"))
    }

    suspend fun syncNative(ownerId: String, lease: CliChatLease) = withContext(Dispatchers.Main) {
        val owner = store.bix?.takeIf { it.id == ownerId && it.isCli && it.cliSessionId == lease.id && local(it) }
            ?: return@withContext
        if (!sid.matches(lease.id) || !identity.matches(ownerId) || !refresh.add(ownerId)) return@withContext
        try {
            val values = CliHub.aget(store.appContext(), "/v1/hive/handoffs?botId=$ownerId&sessionId=${lease.id}", 6)
                .optJSONArray("calls") ?: return@withContext
            if (store.bix?.let { it.id == ownerId && it.cliSessionId == lease.id && it.engine == owner.engine } != true ||
                busy[ownerId] == true) return@withContext
            val loaded = (0 until minOf(8, values.length())).mapNotNull { i ->
                val json = values.optJSONObject(i) ?: return@mapNotNull null
                nativeDraft(json, owner, lease)
            }
            if (loaded.size != 1) {
                if (pending[ownerId]?.native != null) clear(ownerId)
                return@withContext
            }
            val found = loaded.single()
            if (found.draft.id in quiet || messageIdFor(found.draft) in watches ||
                notesExist(ownerId, messageIdFor(found.draft))) return@withContext
            if (pending[ownerId]?.draft?.id == found.draft.id &&
                pending[ownerId]?.native == found.native && pending[ownerId]?.draft == found.draft) return@withContext
            pending[ownerId] = found
            drafts[ownerId] = found.draft
            issues.remove(ownerId)
            if (BixPrefs.freeDispatch && found.native?.human?.startsWith("resume_") != true) approve(ownerId, found.draft.id)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) { /* Preserve card on a transient error; server rechecks on approve. */ }
        finally { refresh.remove(ownerId) }
    }

    private fun nativeDraft(json: JSONObject, owner: Bot, lease: CliChatLease): Pending? {
        val id = json.optString("id")
        val child = target(json.optString("targetId"))?.takeIf { it.isCli && it.name == json.optString("targetName") } ?: return null
        val human = json.optString("humanId")
        val requested = json.optString("requestedTask").ifBlank { json.optString("brief") }
        val brief = BixHandoffIntent.safeBrief(json.optString("brief")) ?: return null
        val created = json.optLong("createdAt")
        val expiry = json.optLong("expiresAt")
        val now = System.currentTimeMillis()
        if (!draftId.matches(id) || json.optString("botId") != owner.id || json.optString("sessionId") != lease.id ||
            !nativeHuman.matches(human) || requested.length !in 1..BixHandoffIntent.MAX_TASK ||
            BixRelayIntent.containsCredential(requested) || created !in (now - ttl)..(now + 2_000) ||
            expiry <= now || expiry - created != ttl) return null
        val draft = BixHandoffDraft(id, owner.id, child.id, child.name, requested, brief, expiry)
        return Pending(draft, child, fingerprint(child), owner.engine, Native(lease.id, lease.bridge, human))
    }

    fun dismiss(ownerId: String, id: String) {
        val p = pending[ownerId]?.takeIf { it.draft.id == id } ?: return
        if (!foreground(ownerId) || busy[ownerId] == true) return
        if (quiet.add(id) && quiet.size > 96) quiet.remove(quiet.first())
        clear(ownerId)
        p.native?.let { n ->
            store.scope.launch {
                runCatching { CliHub.apost(store.appContext(), "/v1/hive/handoffs/$id/dismiss",
                    JSONObject().put("botId", ownerId).put("sessionId", n.session).put("humanId", n.human), 6) }
            }
        }
    }

    fun approve(ownerId: String, id: String) {
        val p = pending[ownerId]?.takeIf { it.draft.id == id } ?: return
        if (busy[ownerId] == true || !foreground(ownerId)) return
        if (!allowed(p)) {
            issues[ownerId] = "原对话、目标或批准时限已改变，未送出。"
            return
        }
        busy[ownerId] = true
        store.scope.launch {
            try {
                if (p.native != null) deliverNative(p) else deliverKey(p)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fail(p, "没能核实委派连接，没有自动重发。请先查看子 Bot。")
            } finally { busy.remove(ownerId) }
        }
    }

    private fun allowed(p: Pending): Boolean {
        val d = p.draft
        val owner = store.bix?.takeIf { it.id == d.ownerId && it.engine == p.ownerEngine && local(it) } ?: return false
        val child = target(d.targetId)?.takeIf { it.name == d.targetName && it.isCli == owner.isCli } ?: return false
        if (!foreground(owner.id) || p.draft != pending[owner.id]?.draft || d.expiresAt <= System.currentTimeMillis() ||
            !same(child, p.recipient) || fingerprint(child) != p.endpoint) return false
        return if (p.native != null) owner.isCli && owner.cliSessionId == p.native.session else {
            val api = store.bixDialogue.handoffKeyRoute(owner) ?: return false
            !owner.isCli && fingerprint(api) == p.keyRoute && store.chat("bot:${owner.id}").any {
                it.id == p.keyHuman && it.role == "user" && it.from == null &&
                    request(owner, it.text)?.let { r -> r.targetId == child.id && r.requestedTask == d.requestedTask } == true
            }
        }
    }

    private fun messageIdFor(d: BixHandoffDraft) =
        if (draftId.matches(d.id)) "handoff_" + d.id.removePrefix("d_") else "key_handoff_" + d.id.removePrefix("key_")
    private fun notesExist(owner: String, cid: String) =
        store.chat("bot:$owner").any { it.id == "handoff_sent_$cid" || it.id == "handoff_result_$cid" }

    private fun clear(owner: String) {
        pending.remove(owner); drafts.remove(owner); issues.remove(owner)
    }

    private fun fail(p: Pending, issue: String, terminal: Boolean = false) {
        val owner = p.draft.ownerId
        if (terminal) {
            quiet.add(p.draft.id); clear(owner)
            note(owner, "handoff_result_" + messageIdFor(p.draft), issue)
        } else issues[owner] = issue
    }

    private suspend fun deliverNative(p: Pending) {
        val d = p.draft; val n = p.native ?: return
        val child = target(d.targetId) ?: return fail(p, "子 Bot 已不可用，未送出。")
        val ctx = store.appContext()
        if (store.bixDialogue.cliSelection(child, BixLane.TASK) == null)
            store.bixDialogue.reportCatalog(child, CliHub.models(ctx, child.engine, false))
        val pick = store.bixDialogue.cliSelection(child, BixLane.TASK)
            ?: return fail(p, "尚不能验证子 Bot 选定的任务模型，未送出。")
        val parent = store.bix?.takeIf { it.id == d.ownerId } ?: return fail(p, "原 Bix 不可用，未送出。")
        val origin = CliHub.aget(ctx, "/v1/sessions/${n.session}/events?after=999999999", 6)
        if (!allowed(p) || origin.optString("bridgeInstance") != n.epoch ||
            !CliChatOwner(parent.id,parent.engine).owns(origin.optJSONObject("meta") ?: JSONObject(),n.session))
            return fail(p, "原会话连接已改变，未送出。")
        val targetSid = CliAgents.ensureSession(store, child.id, child.engine)
        val live = CliHub.aget(ctx, "/v1/sessions/$targetSid/events?after=999999999", 6)
        val childMeta = live.optJSONObject("meta") ?: JSONObject()
        if (!allowed(p) || !sid.matches(targetSid) || live.optString("bridgeInstance") != n.epoch ||
            !CliChatOwner(child.id,child.engine).owns(childMeta,targetSid) || childMeta.optBoolean("bixRoot"))
            return fail(p, "子 Bot 的会话或配置已改变，未送出。")
        val cid = messageIdFor(d)
        val body = JSONObject().put("id", d.id).put("sourceBotId", d.ownerId).put("sourceSessionId", n.session)
            .put("humanId", n.human).put("targetBotId", d.targetId).put("targetSessionId", targetSid)
            .put("bridgeInstance",n.epoch).put("brief",d.brief).put("selection",pick.json())
        val acknowledged = try {
            val r = CliHub.apost(ctx,"/v1/bix/handoff",body,12)
            r.optBoolean("ok") && r.optBoolean("accepted") && r.optString("clientMsgId") == cid
        } catch (e: CancellationException) { throw e }
        catch (e: CliBridgeRejected) {
            if (e.status in setOf(400,401,403,404,409,413,422,503,507)) {
                fail(p,"会话、授权或工作状态核对未通过，未加入队列。"); return
            }
            false
        } catch (_: Exception) { false }
        val received = acknowledged || try {
            CliHub.aget(ctx, "/v1/sessions/$targetSid/turn?clientMsgId=$cid", 5).optBoolean("received") &&
                store.bot(child.id)?.cliSessionId == targetSid
        } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
        if (!received) return fail(p, "暂不能核实子 Bot 是否收到，没有重发。请先查看它的对话。",terminal=true)
        val watch = Watch(cid,d.ownerId,d.targetId,d.targetName,targetSid,child.engine,System.currentTimeMillis()+ttl)
        watches[cid] = watch
        clear(d.ownerId)
        note(d.ownerId, "handoff_sent_$cid", "Bix 的简报已交给「${d.targetName}」。这里只等待它的一次回复，不会继续派活。")
        store.save()
        startWatch(watch)
        if (p.native?.human?.startsWith("resume_") != true)
            BixResume.afterApproval(store, d.ownerId, "handoff:" + d.id,
                "已经把事情交给「${d.targetName}」。请用平常话告诉用户这件事已经送出，并等对方的回复；不要再开一轮自动续跑。")
    }

    private suspend fun deliverKey(p: Pending) {
        val d = p.draft
        val child = target(d.targetId) ?: return fail(p, "子 Bot 已不可用，未送出。")
        val cid = messageIdFor(d)
        val w = Watch(cid,d.ownerId,d.targetId,d.targetName,"",child.engine,System.currentTimeMillis()+ttl)
        val result = store.bixDialogue.submitRelayedKey(child,d.brief,cid,p.endpoint,authored=true,
             onFinished={ text -> finishWatch(w,text) }, allowed={ allowed(p) })
        when (result) {
            "accepted" -> {
                watches[cid] = w
                clear(d.ownerId)
                note(d.ownerId,"handoff_sent_$cid","Bix 的简报已交给「${d.targetName}」。这里只等待它的一次回复，不会继续派活。")
                store.save()
            }
            "saved" -> fail(p,"简报已保存进子 Bot 对话，但没有开始执行；请打开它确认。",terminal=true)
            "unknown" -> fail(p,"未能确认是否送达，没有重发。请先查看子 Bot。",terminal=true)
            else -> fail(p,"子 Bot 的任务模型不可用或队列已满，未送出。")
        }
    }

    private fun startWatch(w: Watch) {
        if (w.session.isBlank() || !activeWatches.add(w.id)) return
        store.scope.launch {
            val deadline = android.os.SystemClock.elapsedRealtime() +
                (w.expiresAt - System.currentTimeMillis()).coerceIn(0L,ttl)
            try {
                while (android.os.SystemClock.elapsedRealtime() < deadline && watches[w.id] == w) {
                    if (store.bix?.id != w.owner || store.bot(w.targetId)?.let { it.engine == w.engine && it.cliSessionId == w.session } != true)
                        return@launch finishWatch(w,null)
                    val r = try { CliHub.aget(store.appContext(), "/v1/sessions/${w.session}/turn?clientMsgId=${w.id}&wait=12", 20) }
                    catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                    if (r?.optBoolean("received") == true && r.optBoolean("done")) {
                        val turn = r.optJSONObject("turn")
                        return@launch finishWatch(w,turn?.optString("text")?.takeIf {
                            turn.optString("clientMsgId") == w.id && turn.optString("status") == "completed" && it.isNotBlank()
                        })
                    }
                    delay(if (r == null) 2_000L else 600L)
                }
                if (watches[w.id] == w) finishWatch(w,null)
            } finally { activeWatches.remove(w.id) }
        }
    }

    private fun finishWatch(w: Watch, text: String?) {
        val safe = text?.take(4200)?.let { LeakGuard.mask(Vault.redact(it)) }?.trim()?.takeIf { it.isNotBlank() }
        if (store.bix?.id == w.owner) {
            val bound = store.bot(w.targetId)?.let { it.engine == w.engine &&
                (w.session.isBlank() || it.cliSessionId == w.session) } == true
            note(w.owner,"handoff_result_" + w.id, when {
                !bound -> "子 Bot「${w.name}」的会话已改变或不可用，未核实回复，也没有重新委派。"
                safe == null -> "没有核实到「${w.name}」的已完成回复，没有重发。可以打开子 Bot 查看任务。"
                else -> "「${w.name}」回复给 Bix：\n\n$safe"
            })
        }
        watches.remove(w.id)
        store.save()
    }

    fun resume(owner: String) {
        if (store.bix?.id != owner) return
        for (w in watches.values.toList().filter { it.owner == owner }) {
            if (w.session.isNotBlank()) startWatch(w)
            else if (!w.id.startsWith("key_handoff_") || w.expiresAt <= System.currentTimeMillis()) finishWatch(w,null)
        }
    }

    fun encode(): JSONArray = JSONArray(watches.values.take(40).filter { it.session.isNotBlank() }.map {
        JSONObject().put("id",it.id).put("owner",it.owner).put("target",it.targetId).put("name",it.name)
            .put("session",it.session).put("engine",it.engine).put("expiry",it.expiresAt)
    })

    fun restore(a: JSONArray?) {
        val now = System.currentTimeMillis()
        for (i in 0 until (a?.length() ?: 0).coerceAtMost(40)) {
            val j = a?.optJSONObject(i) ?: continue
            val w = Watch(j.optString("id"),j.optString("owner"),j.optString("target"),j.optString("name"),
                j.optString("session"),j.optString("engine"),j.optLong("expiry"))
            if (w.id.startsWith("handoff_") && messageId.matches(w.id) && sid.matches(w.session) &&
                w.expiresAt in (now-ttl)..(now+ttl+2_000L) && store.bix?.id == w.owner &&
                store.bot(w.targetId)?.let { !it.bixRoot && it.name == w.name && it.cliSessionId == w.session && it.engine == w.engine } == true &&
                store.chat("bot:${w.owner}").none { it.id == "handoff_result_" + w.id }) watches[w.id] = w
        }
    }

    private companion object {
        const val BRIEF_SYSTEM = "你是 Bix。用户明确要给现有本地子 Bot 委派一个任务。只拟一份用你自己措辞的明确简报，忠实于本次确切目标，不扩大权限或任务，不读取数据、不调用工具、不实施任务、不触发继续委派。不要把自己说成用户。只返回一个 JSON 对象，唯一字段 brief 为简明文本。App 批准前不会发送。"
    }
}
