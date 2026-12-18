package app.opengrok

import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

/**
 * Transport settings for CLI connections, not Android system networking. The local bridge must
 * always be able to listen, even if a legacy or unreachable proxy blocks external operations.
 */
object CliNet {
    const val ADDRESS_HINT = "代理须是 http://、https://、socks5:// 或 socks5h:// 的主机和端口 不是订阅链接 不能带路径、查询参数或片段"
    const val LOOPBACK = "localhost,127.0.0.1,::1,[::1]"
    // The guest login shell can source /etc/profile before exec; scrub inherited transport
    // variables here too. Configuration arrives only via the private BOTHIVE_ variables.
    fun bridgeCommand(node: String): String {
        require(node in setOf("/opt/node/bin/node", "/opt/bothive-node/bin/node", "/usr/bin/node"))
        return "unset HTTP_PROXY HTTPS_PROXY ALL_PROXY NO_PROXY http_proxy https_proxy all_proxy no_proxy " +
            "NODE_OPTIONS NODE_USE_ENV_PROXY; export BOTHIVE_NET_PENDING=1; exec $node /root/.bothive-cli/cli-bridge.js"
    }

    private val endpoint = Regex("^(https?|socks5h?)://[^/?#]+/?$", RegexOption.IGNORE_CASE)
    private val schemes = setOf("http", "https", "socks5", "socks5h")

    /** Reject ambiguous endpoints; don't strip a subscription path/query into a different proxy. */
    fun parse(url: String): Triple<String, String, Int>? {
        val u = url.trim()
        if (u.length > 2048 || !endpoint.matches(u) || u.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        return try {
            val uri = URI(u)
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme !in schemes || uri.rawAuthority.orEmpty().endsWith(':') || uri.port == 0 || uri.port > 65535 ||
                uri.rawPath !in setOf("", "/") || uri.rawQuery != null || uri.rawFragment != null) return null
            val host = uri.host?.removeSurrounding("[", "]") ?: return null
            if (host.contains('%')) return null
            val port = if (uri.port > 0) uri.port else when (scheme) { "https" -> 443; "http" -> 80; else -> 1080 }
            Triple(scheme, host, port)
        } catch (_: Exception) { null }
    }

    fun addressError(url: String): String? = if (url.isBlank() || parse(url) != null) null else ADDRESS_HINT

    fun displayProxy(url: String): String {
        if (url.isBlank()) return "直连"
        val (scheme, host, port) = parse(url) ?: return "无效代理地址"
        val printableHost = if (':' in host) "[$host]" else host
        return "$scheme://$printableHost:$port"
    }

    /** Settings (including legacy-invalid values) are pushed over authenticated loopback, never argv or env. */
    fun launchEnv(): Map<String, String> = mapOf("BOTHIVE_NET_PENDING" to "1")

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
        ProxyOverride.CUSTOM -> if (parse(o.url) == null) ADDRESS_HINT else null
        else -> "未知的代理模式 ${o.mode}"
    }

    fun sourceLabel(source: String): String = when (source) { "agent" -> "Agent 单独设置"; "engine" -> "引擎单独设置"; else -> "跟随全局" }

    /** Null when the proxy accepts a TCP connection within [timeoutMs], else a readable reason. */
    fun reachError(url: String, timeoutMs: Int = 4000): String? {
        val p = parse(url) ?: return ADDRESS_HINT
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
