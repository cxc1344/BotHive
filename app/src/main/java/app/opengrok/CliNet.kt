package app.opengrok

import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

/**
 * v0.9.2: network settings of the local CLI environment. A user-configured proxy (http://, https://
 * or socks5:// URL) is passed to the bridge and to every engine process as HTTPS_PROXY / HTTP_PROXY /
 * ALL_PROXY / NO_PROXY. Kill-switch: when a proxy is set but does not answer, the runtime stays offline
 * instead of falling back to a direct connection. This changes where traffic leaves from; it is not an
 * account-safety guarantee, and a program that ignores proxy variables could still connect directly.
 */
object CliNet {
    /** Parses and validates a proxy URL; null when it is not one we can use. */
    fun parse(url: String): Triple<String, String, Int>? {
        val u = url.trim()
        if (u.isEmpty()) return null
        return try {
            val uri = URI(u)
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme !in setOf("http", "https", "socks5", "socks5h")) return null
            val host = uri.host ?: return null
            val port = if (uri.port > 0) uri.port else when (scheme) { "https" -> 443; "http" -> 80; else -> 1080 }
            Triple(scheme, host, port)
        } catch (_: Exception) {
            null
        }
    }

    /** Env for the bridge process (inherited by engines). Empty when no proxy is set. */
    fun proxyEnv(url: String, noProxy: String): Map<String, String> {
        val p = parse(url) ?: return emptyMap()
        val u = url.trim()
        val np = noProxy.ifBlank { "localhost,127.0.0.1,::1" }
        val env = linkedMapOf(
            "BOTHIVE_PROXY" to u,
            "ALL_PROXY" to u, "all_proxy" to u,
            "NO_PROXY" to np, "no_proxy" to np,
            // Node 22.21+/24: lets the bridge's own fetch (installers, InstaBox calls) use the proxy too.
            "NODE_USE_ENV_PROXY" to "1"
        )
        // Many CLIs only understand an HTTP proxy in HTTPS_PROXY; a SOCKS URL is set there as well,
        // the network check shows whether it is honoured.
        env["HTTPS_PROXY"] = u; env["https_proxy"] = u
        env["HTTP_PROXY"] = u; env["http_proxy"] = u
        if (p.first.startsWith("socks")) env["BOTHIVE_PROXY_KIND"] = "socks"
        return env
    }

    /**
     * Effective proxy of one engine process. Precedence: the agent's override, then the engine's,
     * then the global proxy. Returns (url, source) where url "" means a direct connection and source is
     * "agent" / "engine" / "global". Mirrors resolveProxy in assets/cli/cli-bridge.js (keep in sync).
     */
    fun resolve(global: String, engine: ProxyOverride?, agent: ProxyOverride?): Pair<String, String> {
        val a = agent?.takeIf { it.isActive }
        val e = engine?.takeIf { it.isActive }
        return when {
            a != null -> a.effectiveUrl to "agent"
            e != null -> e.effectiveUrl to "engine"
            else -> global.trim() to "global"
        }
    }

    /** Null when [o] can be saved, else why not. */
    fun validate(o: ProxyOverride): String? = when (o.mode) {
        ProxyOverride.INHERIT, ProxyOverride.NONE -> null
        ProxyOverride.CUSTOM -> if (parse(o.url) == null) "代理地址无效：只支持 http:// https:// socks5:// 开头的地址" else null
        else -> "未知的代理模式 ${o.mode}"
    }

    fun sourceLabel(source: String): String = when (source) { "agent" -> "Agent 单独设置"; "engine" -> "引擎单独设置"; else -> "跟随全局" }

    /** Null when the proxy accepts a TCP connection within [timeoutMs], else a readable reason. */
    fun reachError(url: String, timeoutMs: Int = 4000): String? {
        val p = parse(url) ?: return "代理地址无效：只支持 http:// https:// socks5:// 开头的地址"
        return try {
            Socket().use { it.connect(InetSocketAddress(p.second, p.third), timeoutMs) }
            null
        } catch (e: Exception) {
            "连不上代理 ${p.second}:${p.third}（${e.javaClass.simpleName}）"
        }
    }
}

/** v0.9.2: a per-engine or per-agent proxy choice. mode: inherit (follow the next level) · none (direct) · custom ([url]). */
data class ProxyOverride(val mode: String = INHERIT, val url: String = "") {
    /** inherit, or custom without a URL, defers to the next level. */
    val isActive: Boolean get() = mode == NONE || (mode == CUSTOM && url.isNotBlank())
    val effectiveUrl: String get() = if (mode == CUSTOM) url.trim() else ""
    fun toJson(): org.json.JSONObject = org.json.JSONObject().put("mode", mode).put("url", url.trim())

    companion object {
        const val INHERIT = "inherit"
        const val NONE = "none"
        const val CUSTOM = "custom"
        fun fromJson(o: org.json.JSONObject?): ProxyOverride =
            if (o == null) ProxyOverride() else ProxyOverride(o.optString("mode").ifBlank { INHERIT }, o.optString("url"))
    }
}

/**
 * v0.9.2: the three CLIs, their installers and their logins must never reach a cloud machine (accounts
 * get flagged from datacenter IPs). Every command BotHive sends to an InstaBox machine passes this check.
 * Mirrored in assets/cli/bothive-computer-mcp.js (keep both in sync).
 */
object CloudGuard {
    private val RULES = listOf(
        Regex("""(^|[\s;&|(`$])(codex|claude|agy|antigravity|gemini)(\s|$|;|&|\|)""", RegexOption.IGNORE_CASE),
        Regex("""@openai/codex|@anthropic-ai/claude-code|@anthropic-ai/claude-agent-sdk|@google/gemini-cli""", RegexOption.IGNORE_CASE),
        Regex("""claude\.ai/install\.sh|antigravity\.google/cli|antigravity-cli-auto-updater|github\.com/openai/codex/releases""", RegexOption.IGNORE_CASE),
        Regex("""(^|[\s"'=:/])\.(codex|claude|gemini)(/|\s|$|["'])""", RegexOption.IGNORE_CASE),
        Regex("""\.claude\.json|auth\.json|antigravity-oauth-token|CLAUDE_CODE_OAUTH_TOKEN|OPENAI_API_KEY|ANTHROPIC_API_KEY|GEMINI_API_KEY""", RegexOption.IGNORE_CASE)
    )

    const val REASON = "拒绝：Codex / Claude Code / Antigravity 及其登录凭据只能在手机本机运行，不能在云端电脑安装、运行或复制"

    fun check(text: String): String? = if (RULES.any { it.containsMatchIn(text) }) REASON else null
}
