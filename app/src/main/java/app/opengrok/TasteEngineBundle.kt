package app.opengrok

import android.content.Context
import java.security.MessageDigest
import org.json.JSONObject

/** Immutable, offline BotHive asset. Loading text never installs or runs upstream hooks. */
internal object TasteEngineBundle {
    const val ID = "preset-taste-engine"
    const val VERSION = "5.5.0"
    private const val DIRECTORY = "skills/taste-engine/"
    // Name, description and content in the old v5.1 stock Store record, NUL-separated UTF-8.
    private const val LEGACY_STOCK = "79fa488981290111ec6d65a532d91279608d1f93cdcd76a5660ca6977495f21a"
    private const val UPSTREAM_SKILL = "840d0090037be1baa54ba1557af4e3dcdf785250470b3c6f8b8abd8eb3a564a4"
    private val reference = Regex("references/[0-9]{2}-[a-z0-9-]{1,72}\\.md")
    private val specimen = Regex("assets/styles/[a-z0-9-]{1,72}\\.html")
    private val styleIdentifier = Regex("[a-z0-9-]{1,72}")
    private val supportingData = setOf("data/styles.json", "data/mutations.json", "data/plain-talk.json")

    fun stock(ctx: Context): Skill? {
        val published = read(ctx, "SKILL.md", 24_000) ?: return null
        if (digest(published) != UPSTREAM_SKILL) return null
        val raw = published.toString(Charsets.UTF_8)
        val body = raw.removePrefix("---\n").substringAfter("\n---\n", missingDelimiterValue = "").trim()
        if (!body.startsWith("# Taste Engine v$VERSION\n")) return null
        return Skill(
            id = ID,
            name = "Taste Engine v$VERSION 审美引擎",
            description = "29 个原创设计世界（含经纬织场）、艺术指导复核与真实浏览器交互验收。适用于页面、界面与交互设计。",
            content = """BotHive 内置离线版：加载技能只提供文本，不安装工具，也不会自动执行脚本或钩子。
可用 use_skill(name="Taste Engine", path="data/styles.json") 查看 29 个世界，或同时传 style="<目录中的 id>" 查该世界完整规范。参考文档（references/…）和样板（assets/styles/…）也可按 path 读取。先原创构图，再只用样板校准。宿主未提供浏览器或脚本能力时，明确哪些验收尚未完成，不把未跑测试说成已通过。

$body"""
        )
    }

    fun isLegacyStock(existing: Skill): Boolean = existing.id == ID && fingerprint(existing) == LEGACY_STOCK
    fun fingerprint(skill: Skill): String =
        digest(listOf(skill.name, skill.description, skill.content).joinToString("\u0000").toByteArray(Charsets.UTF_8))

    /** Existing local edits and explicit deletions must survive an APK upgrade. */
    fun installation(existing: Skill?, shipped: Skill?, firstSeed: Boolean): Skill? =
        when {
            shipped == null -> existing
            existing == null -> shipped.takeIf { firstSeed }
            isLegacyStock(existing) -> shipped
            else -> existing
        }

    fun supportingText(ctx: Context, skill: Skill, path: String, style: String): String? {
        if (skill.id != ID || skill != stock(ctx)) return null
        if (path !in supportingData && !reference.matches(path) && !specimen.matches(path)) return null
        if (style.isNotEmpty() && (path != "data/styles.json" || !styleIdentifier.matches(style))) return null
        val asset = read(ctx, path, if (path == "data/styles.json") 100_000 else 45_000) ?: return null
        val text = asset.toString(Charsets.UTF_8)
        if (path != "data/styles.json") return text
        return runCatching {
            val json = JSONObject(text)
            val styles = json.getJSONArray("styles")
            if (json.getString("version") != VERSION || styles.length() != 29) return null
            val rows = List(styles.length()) { styles.getJSONObject(it) }
            if (style.isNotBlank()) rows.singleOrNull { it.optString("id") == style }?.toString(2)
            else "Taste Engine v$VERSION · ${rows.size} 个设计世界\n" +
                rows.joinToString("\n") { row ->
                    "- ${row.getString("id")} · ${row.getString("name")} · ${row.optString("energy")}" +
                        " · 适合 ${row.opt("best_for")} · 避免 ${row.opt("avoid_for")}"
                }
        }.getOrNull()
    }

    private fun read(ctx: Context, path: String, limit: Int): ByteArray? = runCatching {
        ctx.assets.open(DIRECTORY + path).use { stream ->
            val out = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(4096)
            while (true) {
                val n = stream.read(chunk)
                if (n < 0) break
                if (out.size() + n > limit) return null
                out.write(chunk, 0, n)
            }
            out.toByteArray()
        }
    }.getOrNull()

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
