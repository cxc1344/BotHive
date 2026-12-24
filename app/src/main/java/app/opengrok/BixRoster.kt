package app.opengrok

import org.json.JSONArray
import org.json.JSONObject

/** Read-only child roster the App attaches to each root turn. Never includes credentials. */
internal object BixRoster {
    data class Entry(val id: String, val name: String, val role: String)

    private val identity = Regex("[A-Za-z0-9_-]{1,64}")
    private val unsafe = Regex("[\\p{Cc}\\p{Cf}]")

    fun snapshot(store: Store): List<Entry> = store.bots.mapNotNull { bot ->
        if (!BixRetention.eligible(bot) || bot.id in store.changingBots || !identity.matches(bot.id)) return@mapNotNull null
        val name = bot.name.trim()
        if (name.length !in 1..32 || unsafe.containsMatchIn(name) || BixRelayIntent.containsCredential(name)) return@mapNotNull null
        Entry(bot.id, name, roleOf(bot))
    }

    fun json(store: Store): JSONArray = JSONArray(snapshot(store).map {
        JSONObject().put("id", it.id).put("name", it.name).put("role", it.role)
    })

    fun roleOf(bot: Bot): String {
        val raw = bot.prompt.lineSequence().map { it.trim() }.firstOrNull { it.isNotBlank() }.orEmpty()
        val cleaned = LeakGuard.mask(Vault.redact(raw)).replace(unsafe, "").trim()
        if (cleaned.isBlank() || BixRelayIntent.containsCredential(cleaned)) return "本机助手"
        return cleaned.take(80)
    }
}
