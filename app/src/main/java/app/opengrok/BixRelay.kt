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

    /** Composer-only. An explicit combined create stays in the v99 profile flow and is not sent here. */
    fun isInput(ownerId: String, raw: String): Boolean =
        store.bix?.id == ownerId && (BixRelayFollowupIntent.matches(raw) ||
            (BixRelayIntent.combined(raw) == null && BixRelayIntent.direct(raw, store.bots.filter(::eligible).map { it.name }) != null))

    fun fromComposer(ownerId: String, raw: String, previousHuman: String? = null): Boolean {
        if (!foreground(ownerId) || ownerId in drafts || ownerId in followups || busy[ownerId] == true) return false
        val known = store.bots.filter(::eligible)
        if (BixRelayFollowupIntent.matches(raw)) return followUp(ownerId, raw, previousHuman, known)
        if (BixRelayIntent.combined(raw) != null) return false
        val r = BixRelayIntent.direct(raw, known.map { it.name }) ?: return false
        // Pronouns may only point to the latest durable profile from this conversation, never to
        // model prose or a default first bot. Old chats may mention completed/removed recipients.
        val chosen = if (r.recipient in setOf("它", "他", "她", "这个子 Bot")) store.bixDelegation.profileReceipts
            .firstOrNull { it.ownerId == ownerId && System.currentTimeMillis() - it.at in 0..900_000L }
            ?.let { receipt -> known.singleOrNull { it.id == receipt.childId } }
        else known.singleOrNull { it.name.equals(r.recipient, true) }
        if (BixRelayIntent.containsCredential(r.text)) {
            show(ownerId, "", "", "failed", "这段话疑似包含凭据，没有保存或转发。请去掉凭据后重试。", null)
            return true
        }
        recordHuman(ownerId, raw)
        if (chosen == null) {
            show(ownerId, "", "", "failed", "没有找到唯一可用的本地子 Bot。请用侧栏里的完整名字，例如「告诉巡检蜂：你好」。", null)
            return true
        }
        return stage(ownerId, chosen, r.text)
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
        results.remove(ownerId)
        followups[ownerId] = BixRelayFollowupDraft("relay_pick_" + UUID.randomUUID(), ownerId,
            known.map { BixRelayRecipient(it.id, it.name) }, exact, chosen?.id)
        return true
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
