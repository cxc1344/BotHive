package app.opengrok

import java.net.URI
import java.net.URLDecoder

/**
 * v0.9.2: reads a Clash / Mihomo subscription (the YAML `proxies:` list, or a base64 / plain list of
 * share links) so the user can pick one node as the CLI proxy.
 *
 * Only http and socks5 nodes are proxies an engine process can use directly (HTTPS_PROXY / ALL_PROXY).
 * Every other kind (ss, vmess, vless, trojan, hysteria, tuic, wireguard…) needs a local proxy client such
 * as Clash running on the phone; for those the user enters that client's http/socks port on 127.0.0.1.
 * No proxy core is bundled, and nothing here changes timezone, locale or device fingerprints.
 *
 * A small purpose-built reader, not a general YAML parser: it understands the two shapes subscriptions
 * use for `proxies:` (block mappings and one-line flow mappings). Pure Kotlin, unit-tested in V092ExtrasTest.
 */
object ClashSub {
    const val NEEDS_LOCAL = "需要本地代理客户端（如 Clash）提供的 http/socks 端口"

    data class Node(
        val name: String,
        val type: String,
        val server: String,
        val port: Int,
        val username: String = "",
        val password: String = "",
        val tls: Boolean = false
    ) {
        val usable: Boolean get() = type == "http" || type == "socks5"

        /** Proxy URL for the engines, or null when this kind of node needs a local client. */
        fun proxyUrl(): String? {
            if (!usable || server.isBlank() || port !in 1..65535) return null
            val scheme = if (type == "socks5") "socks5" else if (tls) "https" else "http"
            val auth = if (username.isNotEmpty()) enc(username) + (if (password.isNotEmpty()) ":" + enc(password) else "") + "@" else ""
            val host = if (server.contains(':') && !server.startsWith("[")) "[$server]" else server
            return "$scheme://$auth$host:$port"
        }

        /** What the picker shows; never includes the password. */
        fun label(): String = "$name · ${type.uppercase()} · $server:$port" + if (usable) "" else "（$NEEDS_LOCAL）"
    }

    data class Result(val nodes: List<Node>, val error: String = "") {
        val usable: List<Node> get() = nodes.filter { it.usable }
        val unsupported: List<Node> get() = nodes.filter { !it.usable }
    }

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** Parses whatever the subscription returned. */
    fun parse(text: String): Result {
        val t = text.removePrefix("\uFEFF").trim()
        if (t.isEmpty()) return Result(emptyList(), "内容是空的")
        if (Regex("(?m)^proxies\\s*:").containsMatchIn(t)) {
            val nodes = parseYamlProxies(t)
            return if (nodes.isEmpty()) Result(emptyList(), "找到了 proxies: 但没有读到节点") else Result(nodes)
        }
        // Not YAML: a list of share links, often base64-encoded as a whole.
        val decoded = if (t.contains("://")) t else decodeBase64(t) ?: return Result(emptyList(), "看不懂这个内容：既不是 Clash YAML，也不是节点链接列表")
        val nodes = decoded.lines().mapNotNull { parseLink(it.trim()) }
        return if (nodes.isEmpty()) Result(emptyList(), "没有读到节点") else Result(nodes)
    }

    // ---------------------------------------------------------------- YAML `proxies:`

    internal fun parseYamlProxies(yaml: String): List<Node> {
        val lines = yaml.lines()
        val start = lines.indexOfFirst { Regex("^proxies\\s*:").containsMatchIn(it) }
        if (start < 0) return emptyList()
        // `proxies: [ {..}, {..} ]` on one line.
        val inline = lines[start].substringAfter(':').trim()
        if (inline.startsWith("[")) return splitFlowList(inline.removePrefix("[").substringBeforeLast("]")).mapNotNull { toNode(parseFlowMap(it)) }
        val maps = mutableListOf<MutableMap<String, String>>()
        var cur: MutableMap<String, String>? = null
        var itemIndent = -1
        var nested = -1 // indent of a nested block (e.g. ws-opts:) we skip
        for (i in start + 1 until lines.size) {
            val raw = lines[i]
            if (raw.isBlank() || raw.trimStart().startsWith("#")) continue
            val indent = raw.length - raw.trimStart().length
            if (indent == 0 && !raw.startsWith("-")) break // next top-level key
            val line = raw.trim()
            if (line.startsWith("- ") || line == "-") {
                if (itemIndent < 0) itemIndent = indent
                if (indent == itemIndent) {
                    nested = -1
                    val rest = line.removePrefix("-").trim()
                    if (rest.startsWith("{")) { maps.add(parseFlowMap(rest)); cur = null; continue }
                    cur = mutableMapOf<String, String>().also { maps.add(it) }
                    if (rest.isNotEmpty()) kv(rest)?.let { (k, v) -> cur[k] = v }
                    continue
                }
            }
            val c = cur ?: continue
            if (nested in 0 until indent) continue
            nested = -1
            val p = kv(line) ?: continue
            if (p.second.isEmpty()) { nested = indent; continue } // `ws-opts:` opens a nested map
            c.putIfAbsent(p.first, p.second)
        }
        return maps.mapNotNull { toNode(it) }
    }

    private fun kv(s: String): Pair<String, String>? {
        val i = s.indexOf(':')
        if (i <= 0) return null
        return s.substring(0, i).trim().trim('"', '\'') to unquote(stripComment(s.substring(i + 1).trim()))
    }

    private fun stripComment(v: String): String {
        if (v.startsWith("\"") || v.startsWith("'")) return v
        val i = v.indexOf(" #")
        return if (i >= 0) v.substring(0, i).trim() else v
    }

    private fun unquote(v: String): String {
        if (v.length >= 2 && ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'")))) {
            val inner = v.substring(1, v.length - 1)
            return if (v.startsWith("\"")) inner.replace("\\\"", "\"").replace("\\\\", "\\") else inner.replace("''", "'")
        }
        return v
    }

    /** Splits `a, b, {c, d}` at top-level commas, respecting quotes and braces. */
    private fun splitFlowList(s: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        var depth = 0
        var q: Char? = null
        for (ch in s) {
            when {
                q != null -> { sb.append(ch); if (ch == q) q = null }
                ch == '"' || ch == '\'' -> { q = ch; sb.append(ch) }
                ch == '{' || ch == '[' -> { depth++; sb.append(ch) }
                ch == '}' || ch == ']' -> { depth--; sb.append(ch) }
                ch == ',' && depth == 0 -> { out.add(sb.toString().trim()); sb.clear() }
                else -> sb.append(ch)
            }
        }
        if (sb.isNotBlank()) out.add(sb.toString().trim())
        return out.filter { it.isNotEmpty() }
    }

    internal fun parseFlowMap(s: String): MutableMap<String, String> {
        val body = s.trim().removePrefix("{").substringBeforeLast("}")
        val m = mutableMapOf<String, String>()
        for (part in splitFlowList(body)) {
            if (part.startsWith("{") || part.startsWith("[")) continue
            kv(part)?.let { (k, v) -> if (!v.startsWith("{") && !v.startsWith("[")) m[k] = v }
        }
        return m
    }

    private fun toNode(m: Map<String, String>): Node? {
        val type = m["type"]?.lowercase()?.trim() ?: return null
        val server = m["server"]?.trim().orEmpty()
        val port = m["port"]?.trim()?.toIntOrNull() ?: 0
        if (server.isEmpty()) return null
        return Node(
            name = m["name"].orEmpty().ifBlank { "$type $server:$port" }.take(80),
            type = if (type == "socks" || type == "socks5h") "socks5" else if (type == "https") "http" else type,
            server = server, port = port,
            username = m["username"].orEmpty(), password = m["password"].orEmpty(),
            tls = m["tls"]?.trim() == "true" || type == "https"
        )
    }

    // ---------------------------------------------------------------- share links

    private fun decodeBase64(s: String, requireLinks: Boolean = true): String? = runCatching {
        val clean = s.replace(Regex("\\s"), "")
        val pad = clean + "=".repeat((4 - clean.length % 4) % 4)
        val bytes = try { java.util.Base64.getDecoder().decode(pad) } catch (_: IllegalArgumentException) { java.util.Base64.getUrlDecoder().decode(pad) }
        String(bytes, Charsets.UTF_8).takeIf { !requireLinks || it.contains("://") }
    }.getOrNull()

    internal fun parseLink(line: String): Node? {
        if (!line.contains("://")) return null
        val scheme = line.substringBefore("://").lowercase()
        val name = line.substringAfter('#', "").let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
        if (scheme == "vmess") {
            // vmess://base64(json)
            val json = decodeBase64(line.substringAfter("://").substringBefore('#'), requireLinks = false) ?: return Node(name.ifBlank { "vmess" }, "vmess", "?", 0)
            return runCatching {
                val o = org.json.JSONObject(json)
                Node(o.optString("ps").ifBlank { name.ifBlank { "vmess" } }, "vmess", o.optString("add"), o.optString("port").toIntOrNull() ?: 0)
            }.getOrElse { Node(name.ifBlank { "vmess" }, "vmess", "?", 0) }
        }
        return runCatching {
            val u = URI(line.substringBefore('#'))
            val host = u.host ?: return@runCatching null
            val type = when (scheme) { "socks", "socks5", "socks5h" -> "socks5"; "http", "https" -> "http"; else -> scheme }
            val info = u.rawUserInfo.orEmpty()
            val (user, pass) = if (type == "http" || type == "socks5") {
                val dec = URLDecoder.decode(info, "UTF-8")
                dec.substringBefore(':') to dec.substringAfter(':', "")
            } else "" to ""
            Node(name.ifBlank { "$type $host:${u.port}" }, type, host, u.port, user, pass, tls = scheme == "https")
        }.getOrNull()
    }

    /** "127.0.0.1:7890" / "7890" / a full URL → proxy URL for a local client's port; null when not a port. */
    fun localPortUrl(input: String, socks: Boolean): String? {
        val t = input.trim()
        if (t.contains("://")) return t.takeIf { CliNet.parse(it) != null }
        val port = t.substringAfterLast(':').toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        val host = if (t.contains(':')) t.substringBeforeLast(':').ifBlank { "127.0.0.1" } else "127.0.0.1"
        return (if (socks) "socks5://" else "http://") + "$host:$port"
    }
}
