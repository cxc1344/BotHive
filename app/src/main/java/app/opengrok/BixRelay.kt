package app.opengrok

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal data class BixRelayDraft(
    val id: String,
    val ownerId: String,
    val recipientId: String,
    val recipientName: String,
    val originName: String,
    val text: String,
    internal val recipient: Bot,
    internal val providerFingerprint: String,
    internal val openedAt: Long = android.os.SystemClock.elapsedRealtime()
)
internal data class BixRelayResult(val recipientId: String, val recipientName: String, val phase: String, val detail: String)

/** Local action, never a model tool. A human-owned direct message or the unchanged current
 * creation request can open review; the only mutation path is the separate review button. */
internal class BixRelay(private val store: Store) {
    val drafts = mutableStateMapOf<String, BixRelayDraft>()
    val followups = mutableStateMapOf<String, BixRelayFollowupDraft>()
    private val createdHandoffs = linkedSetOf<String>()
    val results = mutableStateMapOf<String, BixRelayResult>()
    val busy = mutableStateMapOf<String, Boolean>()

    private fun foreground(ownerId: String) =
        store.appVisible && store.visibleBot.value == ownerId && ownerId != AGENT_ID &&
            ownerId !in store.changingBots && store.bix?.id == ownerId

    private fun eligible(bot: Bot) = BixRetention.eligible(bot) && bot.computer == "local" &&
        bot.cloudMachineId.isBlank() && bot.id !in store.changingBots

    private fun validTarget(id: String) = store.bot(id)?.takeIf(::eligible)

    private fun available() = store.bots.filter(::eligible)
    private fun recentId(ownerId: String) =
        BixChildContext.recent(ownerId, store.bixDelegation.profileReceipts, System.currentTimeMillis())

    fun summary(ownerId: String): String {
        val known = available()
        val pending = store.bixDelegation.inlineDraft(ownerId)
        val current = known.singleOrNull { it.id == recentId(ownerId) }
        return when {
            known.isEmpty() && pending != null -> "「${pending.name}」还在等你确认。点对话里的批准卡就能保存它。"
            known.isEmpty() -> "我在本机暂时没找到可转交的助手。可以去侧栏看看已释放列表。"
            known.size == 1 -> "「${known.single().name}」在呢。想让我给它捎句话吗？"
            else -> "本机有 ${known.size} 个可用助手：" + known.joinToString("、") { it.name } +
                (current?.let { "。刚建好的是「${it.name}」。" } ?: "。")
        }
    }

    private fun say(ownerId: String, text: String) {
        store.chat("bot:$ownerId").add(Msg(role = "assistant", text = text, from = ownerId))
        store.save()
    }

    private fun pick(ownerId: String, known: List<Bot>, selected: Bot?, words: String?, suggestion: String = ""): Boolean {
        if (known.isEmpty()) {
            say(ownerId, summary(ownerId))
            return true
        }
        results.remove(ownerId)
        followups[ownerId] = BixRelayFollowupDraft("relay_pick_" + UUID.randomUUID(), ownerId,
            known.map { BixRelayRecipient(it.id, it.name) }, words, selected?.id, suggestion)
        return true
    }

    fun compose(ownerId: String, childId: String? = null): Boolean {
        if (!foreground(ownerId) || ownerId in drafts || ownerId in followups || busy[ownerId] == true) return false
        val known = available()
        val target = childId?.let { id -> known.singleOrNull { it.id == id } ?: return false }
        return pick(ownerId, known, target ?: known.singleOrNull(), null)
    }

    /** Only fresh composer input can open a review. Creation stays on its own approval path. */
    fun isInput(ownerId: String, raw: String): Boolean {
        if (store.bix?.id != ownerId || raw.isBlank() || raw.startsWith("/")) return false
        if (BixRelayFollowupIntent.matches(raw)) return true
        if (BixProfileIntent.parse(raw) != null) return false
        val names = available().map { it.name }
        return BixChildReference.parse(raw, names) != null || BixRelayIntent.direct(raw, names) != null
    }

    fun fromComposer(ownerId: String, raw: String, previousHuman: String? = null): Boolean {
        if (!foreground(ownerId) || ownerId in drafts || ownerId in followups || busy[ownerId] == true) return false
        val known = available()
        if (BixRelayFollowupIntent.matches(raw)) return followUp(ownerId, raw, previousHuman, known)
        if (BixProfileIntent.parse(raw) != null) return false
        val names = known.map { it.name }
        val ref = BixChildReference.parse(raw, names)
        val direct = if (ref == null) BixRelayIntent.direct(raw, names) ?: return false else null
        val words = ref?.words ?: direct?.text
        if (BixRelayIntent.containsCredential(raw) || words?.let(BixRelayIntent::containsCredential) == true) {
            show(ownerId, "", "", "failed", "这段话里好像有密钥或验证码。我没保存也没转发，去掉后再试吧。", null)
            return true
        }
        val label = ref?.name ?: direct?.recipient?.takeUnless { it in setOf("它", "他", "她", "这个子 Bot") }
        val now = System.currentTimeMillis()
        val previous = previousHuman ?: if (store.bix?.isCli == true) null else store.chat("bot:$ownerId")
            .lastOrNull { it.role == "user" }?.takeIf { it.from == null && !it.relayedByBix &&
                it.tools.isEmpty() && it.images.isEmpty() && now - it.time in 0..600_000L }?.text
        val mentioned = previous?.let { BixChildReference.parse(it, names) }
            ?.takeIf { it.kind == BixChildReference.Kind.LOOKUP }?.name
        val recent = recentId(ownerId)
        val chosen = when {
            label != null -> known.singleOrNull { it.name.equals(label, true) }
            ref?.recent != true && mentioned != null -> known.singleOrNull { it.name.equals(mentioned, true) }
            recent != null -> known.singleOrNull { it.id == recent }
            else -> null
        }
        recordHuman(ownerId, raw)
        when (ref?.kind) {
            BixChildReference.Kind.LIST -> say(ownerId, summary(ownerId))
            BixChildReference.Kind.LOOKUP -> when {
                chosen != null -> {
                    val writing = raw.trim().equals(chosen.name, true) ||
                        previous?.let { BixChildReference.parse(it, names)?.kind } == BixChildReference.Kind.WRITE
                    say(ownerId, if (writing) "「${chosen.name}」在呢。想给它发什么？" else "找到了，「${chosen.name}」就在你的蜂巢里。")
                    if (writing) return pick(ownerId, known, chosen, null)
                }
                label != null && known.isNotEmpty() -> return pick(ownerId, known, null, null)
                else -> say(ownerId, summary(ownerId))
            }
            else -> {
                if (chosen != null && words != null) return stage(ownerId, chosen, words)
                val suggestion = if (ref?.recent == true && words == null) previous
                    ?.let { BixRelayIntent.combined(it)?.text }
                    ?.takeUnless { BixRelayIntent.containsCredential(it) }.orEmpty() else ""
                return pick(ownerId, known, chosen, words, suggestion)
            }
        }
        return true
    }

    private fun recordHuman(ownerId: String, raw: String) {
        store.chat("bot:$ownerId").add(Msg(role = "user", text = raw.trim()))
        store.touchBot(ownerId)
        store.save()
    }

    private fun followUp(ownerId: String, raw: String, previousHuman: String?, known: List<Bot>): Boolean {
        val owner = store.bix?.takeIf { it.id == ownerId } ?: return false
        // CLI callers supply the last owned, fresh human row. Never fall back to an unrelated
        // Key-mode history when CLI has no such row. Key history likewise rejects bot/relay input.
        val earlier = previousHuman ?: if (owner.isCli) null else store.chat("bot:$ownerId")
            .lastOrNull { it.role == "user" }?.takeIf {
                it.from == null && !it.relayedByBix && it.tools.isEmpty() && it.images.isEmpty() &&
                    System.currentTimeMillis() - it.time in 0..600_000L
            }?.text
        val exact = earlier?.let(BixRelayIntent::combined)?.text
        if (exact != null && BixRelayIntent.containsCredential(exact)) {
            show(ownerId, "", "", "failed", "上一条指令疑似含凭据，没有转交。请另写一条不含凭据的原话。", null)
            return true
        }
        val chosenId = BixRelayFollowupIntent.target(ownerId, known.map { it.id },
            store.bixDelegation.profileReceipts.map {
                BixRelayFollowupIntent.Creation(it.ownerId, it.childId, it.byModel, it.at)
            }, System.currentTimeMillis())
        val chosen = known.singleOrNull { it.id == chosenId }
        recordHuman(ownerId, raw)
        if (chosen != null && exact != null) return stage(ownerId, chosen, exact)
        return pick(ownerId, known, chosen, exact)
    }

    fun dismissFollowup(ownerId: String, id: String) {
        if (followups[ownerId]?.id == id) followups.remove(ownerId)
    }

    fun chooseFollowup(ownerId: String, id: String, recipientId: String, text: String) {
        val p = followups[ownerId]?.takeIf { it.id == id } ?: return
        if (!foreground(ownerId)) return
        val target = validTarget(recipientId)?.takeIf { b -> p.recipients.any { it.id == b.id && it.name == b.name } }
        if (target == null || android.os.SystemClock.elapsedRealtime() - p.openedAt !in 0..120_000L) {
            followups.remove(ownerId)
            show(ownerId, "", "", "failed", "收件人已改变或选择已超时，没有转交。请重新发起。", null)
            return
        }
        val exact = p.exactText ?: text.trim()
        if (exact.isBlank() || exact.length > BixRelayIntent.MAX_TEXT || exact.any {
                (it.isISOControl() && it !in setOf('\n', '\t', '\r')) || Character.getType(it) == Character.FORMAT.toInt()
            }) return
        followups.remove(ownerId)
        if (BixRelayIntent.containsCredential(exact)) {
            show(ownerId, "", "", "failed", "这段话疑似含凭据，没有保存或转发。请去掉凭据后重试。", null)
            return
        }
        stage(ownerId, target, exact)
    }

    /** Call strictly after a reviewed creation has durably stored the exact returned child.
     * The original user text is not reconstructed from a model proposal or a redacted preview. */
    fun afterCreated(ownerId: String, original: String, childId: String, authorizeImmediately: Boolean = false) {
        if (!foreground(ownerId)) return
        val p = BixRelayIntent.combined(original) ?: return
        val target = validTarget(childId) ?: return
        if (BixRelayIntent.containsCredential(p.text)) {
            show(ownerId, target.id, target.name, "failed", "资料已保存。这段话疑似含凭据，没有转发。", null)
            return
        }
        val idempotency = "$ownerId:$childId"
        if (idempotency in createdHandoffs || !stage(ownerId, target, p.text)) return
        createdHandoffs.add(idempotency)
        if (createdHandoffs.size > 180) createdHandoffs.remove(createdHandoffs.first())
        if (authorizeImmediately) drafts[ownerId]?.let { confirm(ownerId, it.id) }
    }

    private fun stage(ownerId: String, target: Bot, text: String): Boolean {
        if (!foreground(ownerId) || !eligible(target) || ownerId in drafts || ownerId in followups || busy[ownerId] == true) return false
        val source = store.bix ?: return false
        results.remove(ownerId)
        drafts[ownerId] = BixRelayDraft("relay_" + UUID.randomUUID(), ownerId, target.id, target.name, source.name, text,
            target, providerFingerprint(target))
        return true
    }

    fun dismiss(ownerId: String, id: String) {
        if (busy[ownerId] != true && drafts[ownerId]?.id == id) drafts.remove(ownerId)
    }

    fun closeResult(ownerId: String) { results.remove(ownerId) }

    fun confirm(ownerId: String, id: String) {
        val d = drafts[ownerId]?.takeIf { it.id == id } ?: return
        if (!foreground(ownerId) || busy[ownerId] == true) return
        if (!stillAllowed(d)) {
            done(d, "failed", "确认已超时或子 Bot 的资料、连接有变化，未发送。请重新发起。")
            return
        }
        busy[ownerId] = true
        store.scope.launch {
            try {
                val target = validTarget(d.recipientId)
                if (target == null || !sameProfile(target, d.recipient))
                    done(d, "failed", "子 Bot 的资料或连接已变更，未转发。请重新打开确认。")
                else if (target.isCli) deliverCli(d, target)
                else {
                    when (store.bixDialogue.submitRelayedKey(target, d.text, d.id, d.providerFingerprint, allowed = { stillAllowed(d) })) {
                        "accepted" -> done(d, "accepted", "消息已进入子 Bot 的对话与任务队列，不代表它已完成。")
                        "saved" -> done(d, "accepted", "消息已保存到子 Bot 的对话，但没有开始执行。请打开对话确认。")
                        "unknown" -> done(d, "unknown", "没能确认保存，未自动重试。请先打开子 Bot 对话核对。")
                        else -> done(d, "failed", "子 Bot 的模型不可用或队列已满，未发送。")
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { done(d, "failed", "没有建立到子 Bot 的有效连接，未发送。") }
            finally { busy.remove(ownerId) }
        }
    }

    private fun sameProfile(current: Bot, reviewed: Bot): Boolean =
        current.copy(cliSessionId = "", bixTouchedAt = 0L, handoff = "") ==
            reviewed.copy(cliSessionId = "", bixTouchedAt = 0L, handoff = "")

    internal fun providerFingerprint(target: Bot): String {
        if (target.isCli) return ""
        val resolved = store.resolved(target)
        val connection = listOf(resolved.providerId, resolved.baseUrl, resolved.allowInsecureHttp.toString(), resolved.apiKey)
            .joinToString("\u0000")
        return java.security.MessageDigest.getInstance("SHA-256").digest(connection.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun stillAllowed(d: BixRelayDraft): Boolean = foreground(d.ownerId) && drafts[d.ownerId]?.id == d.id &&
        android.os.SystemClock.elapsedRealtime() - d.openedAt in 0..120_000L &&
        validTarget(d.recipientId)?.let { sameProfile(it, d.recipient) && providerFingerprint(it) == d.providerFingerprint } == true

    private suspend fun state(bot: Bot, sid: String): JSONObject {
        val r = CliHub.aget(store.appContext(), "/v1/sessions/$sid/events?after=999999999", 5)
        val meta = r.optJSONObject("meta") ?: throw IOException("status")
        if (r.optString("bridgeInstance").isBlank() || !CliChatOwner(bot.id, bot.engine).owns(meta, sid) ||
            meta.optBoolean("bixRoot") != bot.bixRoot) throw IOException("ownership")
        return r
    }

    private suspend fun deliverCli(d: BixRelayDraft, target: Bot) {
        val parent = store.bix ?: return done(d, "failed", "主 Bix 已不可用，未发送。")
        val ctx = store.appContext()
        if (store.bixDialogue.cliSelection(target, BixLane.TASK) == null) {
            val models = CliHub.models(ctx, target.engine, false)
            store.bixDialogue.reportCatalog(target, models)
        }
        val pick = store.bixDialogue.cliSelection(target, BixLane.TASK)
            ?: return done(d, "failed", "还不能验证子 Bot 的任务模型或强度，未发送。")
        // The App, not the originating CLI turn, waits for a reviewed creation to release its
        // parent. Never synchronously ask an occupied parent engine to run its own child.
        val parentSid = if (parent.isCli) CliAgents.ensureSession(store, parent.id, parent.engine) else ""
        val originState = if (parentSid.isNotBlank()) withTimeoutOrNull(15_000L) {
            var ready: JSONObject? = null
            while (ready == null && stillAllowed(d)) {
                val r = state(parent, parentSid)
                val m = r.getJSONObject("meta")
                if (m.optString("state") !in setOf("running", "starting") && (m.optJSONArray("queue")?.length() ?: 0) == 0 &&
                    (m.optJSONArray("pendingApprovals")?.length() ?: 0) == 0) ready = r
                else delay(350)
            }
            ready
        } else null
        if (parent.isCli && originState == null)
            return done(d, "failed", "主 Bix 的这一轮还没结束，未转发。稍后可重新发起。")
        if (!stillAllowed(d)) return done(d, "failed", "已离开原对话或资料已变更，未转发。")
        val sid = CliAgents.ensureSession(store, target.id, target.engine)
        val childState = state(target, sid)
        val epoch = childState.optString("bridgeInstance")
        if (!stillAllowed(d) || store.bot(target.id)?.cliSessionId != sid ||
            store.bix?.engine != parent.engine || parentSid.isNotBlank() &&
                (store.bix?.cliSessionId != parentSid || originState?.optString("bridgeInstance") != epoch))
            return done(d, "failed", "原会话的连接已变化，未转发。")

        val body = JSONObject().put("sourceBotId", parent.id).put("targetBotId", target.id).put("targetSessionId", sid)
            .put("clientMsgId", d.id).put("bridgeInstance", epoch).put("text", d.text).put("selection", pick.json())
        if (parentSid.isNotBlank()) body.put("sourceSessionId", parentSid)
        try {
            val reply = CliHub.apost(ctx, "/v1/bix/relay", body, 10)
            if (reply.optBoolean("ok") && reply.optBoolean("accepted") && reply.optString("clientMsgId") == d.id) {
                store.touchBot(target.id)
                return done(d, "accepted", "子 Bot 已接收这句话。打开它的对话看回复和执行进度。")
            }
        } catch (e: CancellationException) { throw e }
        catch (e: CliBridgeRejected) {
            if (e.status in setOf(400, 401, 403, 404, 409, 413, 422, 503, 507))
                return done(d, "failed", "没有通过会话或工作状态检查。这条话未加入子 Bot 队列。")
        } catch (_: Exception) { /* The send may have arrived. Read only; never submit a second message. */ }
        val receipt = try {
            CliHub.aget(ctx, "/v1/sessions/$sid/turn?clientMsgId=${d.id}", 5).optBoolean("received")
        } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
        if (receipt && store.bot(target.id)?.cliSessionId == sid) {
            return done(d, "accepted", "已从子 Bot 的真实会话确认收到。未重复发送。")
        }
        done(d, "unknown", "暂没收到可核实的回执，没有自动重发。请先打开子 Bot 的对话查看。")
    }

    private fun done(d: BixRelayDraft, phase: String, text: String) {
        if (drafts[d.ownerId]?.id != d.id) return
        drafts.remove(d.ownerId)
        show(d.ownerId, d.recipientId, d.recipientName, phase, text, d.id)
    }

    private fun show(ownerId: String, recipientId: String, name: String, phase: String, text: String, id: String?) {
        results[ownerId] = BixRelayResult(recipientId, name, phase, text)
        if (store.bot(ownerId) != null) {
            val target = name.takeIf(String::isNotBlank)?.let { "「$it」" }.orEmpty()
            val messages = store.chat("bot:$ownerId")
            val note = "relay_note_" + (id ?: UUID.randomUUID().toString())
            if (messages.none { it.id == note }) messages.add(
                Msg(id = note, role = "assistant", text = "转交回执$target：$text", from = ownerId)
            )
            store.save()
        }
    }
}
