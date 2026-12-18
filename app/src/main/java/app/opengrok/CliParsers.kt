package app.opengrok

import org.json.JSONArray
import org.json.JSONObject

/**
 * v0.9.2「CLI 舱」: pure parsers for what the CLI bridge returns (no Android types, unit-tested in
 * V092CliTest). The bridge hands back each CLI's own payload ([CliModelList.format] says which) and
 * these functions turn it into one model list, so nothing here is a hard-coded model catalogue.
 */
data class CliModel(
    /** What goes to the CLI (`--model`, model/list id, ACP value). */
    val id: String,
    val displayName: String,
    val description: String = "",
    /** Reasoning / effort levels in the CLI's own order. Empty = the model has none. */
    val efforts: List<String> = emptyList(),
    val defaultEffort: String = "",
    val isDefault: Boolean = false,
    /** False for Claude's "default" entry: no --model is passed, the CLI picks. */
    val passModel: Boolean = true,
    /** For models whose effort is part of the id (agy text list): effort → concrete id. */
    val effortIds: Map<String, String> = emptyMap()
) {
    /** The id to send for [effort] (agy variants carry the effort in the id). */
    fun idFor(effort: String): String = effortIds[effort] ?: id
}

data class CliModelList(
    val engine: String,
    val models: List<CliModel>,
    /** True only when the list was read from the CLI (now or from the cache of an earlier read). */
    val fromCli: Boolean,
    val fetchedAt: Long,
    val source: String,
    val error: String = ""
)

/** Unified permission modes; each engine maps them to its real options in the bridge. */
data class CliMode(val id: String, val label: String, val hint: String)

object CliParsers {
    private val EFFORT_SUFFIXES = listOf("none", "minimal", "low", "medium", "high", "xhigh", "extra", "max")

    // ---------------------------------------------------------------------------------- models

    /** Dispatches on the bridge's `format` field. Unknown or missing payloads give an empty list. */
    fun parseModels(engine: String, format: String, raw: Any?): List<CliModel> = try {
        when (format) {
            "codex-model-list" -> parseCodexModelList(raw as JSONObject)
            "claude-initialize" -> parseClaudeInitialize(raw as JSONObject)
            "acp-session" -> parseAcpSession(raw as JSONObject)
            "agy-models-text" -> parseAgyModelsText(raw as String)
            else -> emptyList()
        }
    } catch (_: Exception) {
        emptyList()
    }

    /** Whole `/v1/models` response → list with its provenance. */
    fun parseModelsResponse(engine: String, json: JSONObject): CliModelList {
        val format = json.optString("format")
        val raw = if (json.isNull("raw")) null else json.opt("raw")
        val models = parseModels(engine, format, raw)
        val source = json.optString("source")
        return CliModelList(
            engine = engine,
            models = models,
            fromCli = models.isNotEmpty() && (source == "cli" || source == "cache"),
            fetchedAt = json.optLong("fetchedAt"),
            source = source,
            error = json.optString("error")
        )
    }

    /**
     * Codex app-server `model/list`: `{data:[{id, displayName, supportedReasoningEfforts:[{reasoningEffort}],
     * defaultReasoningEffort, isDefault, hidden}]}`; also accepts the JSON-RPC envelope `{result:{...}}`.
     */
    fun parseCodexModelList(json: JSONObject): List<CliModel> {
        val root = json.optJSONObject("result") ?: json
        val data = root.optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<CliModel>()
        for (i in 0 until data.length()) {
            val m = data.optJSONObject(i) ?: continue
            if (m.optBoolean("hidden", false)) continue
            val id = m.optString("id").ifBlank { m.optString("model") }
            if (id.isBlank()) continue
            val efforts = mutableListOf<String>()
            val arr = m.optJSONArray("supportedReasoningEfforts") ?: JSONArray()
            for (j in 0 until arr.length()) {
                val e = arr.opt(j)
                val name = when (e) {
                    is JSONObject -> e.optString("reasoningEffort").ifBlank { e.optString("effort") }
                    is String -> e
                    else -> ""
                }
                if (name.isNotBlank() && name !in efforts) efforts.add(name)
            }
            out.add(
                CliModel(
                    id = id,
                    displayName = m.optString("displayName").ifBlank { id },
                    description = m.optString("description"),
                    efforts = efforts,
                    defaultEffort = m.optString("defaultReasoningEffort").takeIf { it.isNotBlank() && it != "null" } ?: "",
                    isDefault = m.optBoolean("isDefault", false)
                )
            )
        }
        return out
    }

    /**
     * Claude Code initialize response (SDK `initializationResult()` or the CLI control_response
     * `{type:"control_response", response:{response:{models:[...]}}}`). `value == "default"` means
     * "let the CLI choose": the app does not pass --model for it.
     */
    fun parseClaudeInitialize(json: JSONObject): List<CliModel> {
        val inner = json.optJSONObject("response")?.let { it.optJSONObject("response") ?: it } ?: json
        val arr = inner.optJSONArray("models") ?: return emptyList()
        val out = mutableListOf<CliModel>()
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val value = m.optString("value")
            if (value.isBlank()) continue
            val supports = !m.has("supportsEffort") || m.optBoolean("supportsEffort", true)
            val levels = mutableListOf<String>()
            val la = m.optJSONArray("supportedEffortLevels")
            if (supports && la != null) for (j in 0 until la.length()) la.optString(j).takeIf { it.isNotBlank() }?.let { if (it !in levels) levels.add(it) }
            out.add(
                CliModel(
                    id = value,
                    displayName = m.optString("displayName").ifBlank { value },
                    description = m.optString("description"),
                    efforts = levels,
                    isDefault = value == "default",
                    passModel = value != "default"
                )
            )
        }
        return out
    }

    /**
     * ACP session setup / `session/options` result. Prefers `configOptions` (model + thought level),
     * falls back to the older `models.availableModels`. A session-global thought option is
     * evidence only for the model currently selected by that ACP session.
     */
    fun parseAcpSession(json: JSONObject): List<CliModel> {
        val opts = json.optJSONArray("configOptions")
        if (opts != null) {
            var modelOpt: JSONObject? = null
            var levelOpt: JSONObject? = null
            for (i in 0 until opts.length()) {
                val o = opts.optJSONObject(i) ?: continue
                val id = o.optString("id")
                val cat = o.optString("category")
                if (modelOpt == null && (id == "model" || cat == "model")) modelOpt = o
                if (levelOpt == null && (cat == "thought_level" || id == "thought_level" || id == "reasoning" || id == "effort")) levelOpt = o
            }
            val levels = levelOpt?.let { flatSelect(it).map { (v, _) -> v } } ?: emptyList()
            val levelDefault = levelOpt?.optString("currentValue").orEmpty()
            if (modelOpt != null) {
                val current = modelOpt.optString("currentValue")
                val values = flatSelect(modelOpt)
                if (values.isNotEmpty()) return values.map { (v, name) ->
                    CliModel(id = v, displayName = name.ifBlank { v },
                        efforts = if (v == current) levels else emptyList(),
                        defaultEffort = if (v == current) levelDefault else "", isDefault = v == current)
                }
            }
        }
        val models = json.optJSONObject("models") ?: return emptyList()
        val cur = models.optString("currentModelId")
        val av = models.optJSONArray("availableModels") ?: return emptyList()
        val out = mutableListOf<CliModel>()
        for (i in 0 until av.length()) {
            val m = av.optJSONObject(i) ?: continue
            val id = m.optString("modelId")
            if (id.isBlank()) continue
            out.add(CliModel(id = id, displayName = m.optString("name").ifBlank { id }, description = m.optString("description"), isDefault = id == cur))
        }
        return out
    }

    /** select options: a flat list of {value,name} or groups of them. */
    private fun flatSelect(o: JSONObject): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val arr = o.optJSONArray("options") ?: return out
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            val inner = e.optJSONArray("options")
            if (inner != null) {
                for (j in 0 until inner.length()) inner.optJSONObject(j)?.let { x -> x.optString("value").takeIf { it.isNotBlank() }?.let { out.add(it to x.optString("name")) } }
            } else {
                e.optString("value").takeIf { it.isNotBlank() }?.let { out.add(it to e.optString("name")) }
            }
        }
        return out
    }

    /**
     * `agy models` plain text. The exact layout is not documented, so this is tolerant: every line
     * whose first token looks like a model id (letters, digits, `.-_:/`, containing a digit or '-')
     * counts; bullets, numbering and table bars are stripped; header/error lines are skipped. Ids that
     * end in an effort word (`gemini-3.8-flash-high`) are grouped under their base model with that
     * effort, preserving first-seen order.
     */
    fun parseAgyModelsText(text: String): List<CliModel> {
        data class Row(val id: String, val name: String, val current: Boolean)
        val rows = mutableListOf<Row>()
        val idRe = Regex("^[A-Za-z][A-Za-z0-9._:/-]*$")
        for (raw in text.lines()) {
            var line = raw.trim()
            if (line.isEmpty()) continue
            val lower = line.lowercase()
            if (lower.startsWith("fetching") || lower.startsWith("error") || lower.startsWith("available") ||
                lower.startsWith("models") || lower.startsWith("usage") || lower.startsWith("model ") || lower.startsWith("id ") ||
                line.all { it == '-' || it == '=' || it == '|' || it == '+' || it == ' ' }
            ) continue
            var current = false
            line = line.trimStart('|', ' ')
            if (line.startsWith("*") || line.startsWith("●") || line.startsWith("→") || line.startsWith(">")) { current = true; line = line.drop(1).trim() }
            line = line.removePrefix("-").removePrefix("•").removePrefix("›").trim()
            line = line.replace(Regex("^\\d+[.)]\\s+"), "")
            val parts = line.split(Regex("\\s*\\|\\s*|\\s{2,}|\\s+[-–—:]\\s+|\\t")).map { it.trim() }.filter { it.isNotEmpty() }
            val first = parts.firstOrNull()?.split(' ')?.firstOrNull()?.trim().orEmpty()
            if (!idRe.matches(first) || (first.none { it.isDigit() } && '-' !in first)) continue
            if (lower.contains("(current)") || lower.contains("(default)") || lower.contains("[current]")) current = true
            val name = parts.drop(1).firstOrNull { !it.startsWith("(") }?.removeSurrounding("(", ")").orEmpty()
            rows.add(Row(first, name, current))
        }
        val order = mutableListOf<String>()
        val groups = linkedMapOf<String, MutableList<Pair<String, Row>>>()
        for (r in rows) {
            val (base, effort) = splitEffort(r.id)
            if (base !in groups) { groups[base] = mutableListOf(); order.add(base) }
            if (groups.getValue(base).none { it.second.id == r.id }) groups.getValue(base).add(effort to r)
        }
        return order.map { base ->
            val variants = groups.getValue(base)
            val efforts = variants.map { it.first }.filter { it.isNotEmpty() }
            val plain = variants.firstOrNull { it.first.isEmpty() }
            val currentVariant = variants.firstOrNull { it.second.current }
            CliModel(
                id = plain?.second?.id ?: variants.first().second.id,
                displayName = (plain ?: variants.first()).second.name.takeIf { it.isNotBlank() && efforts.isEmpty() } ?: base,
                efforts = if (efforts.isEmpty()) emptyList() else (if (plain != null) listOf("") else emptyList()) + efforts,
                defaultEffort = currentVariant?.first ?: (if (plain != null) "" else efforts.firstOrNull().orEmpty()),
                isDefault = currentVariant != null,
                effortIds = variants.associate { it.first to it.second.id }
            )
        }
    }

    /** "gemini-3.8-flash-high" → ("gemini-3.8-flash", "high"); ids without an effort suffix stay whole. */
    fun splitEffort(id: String): Pair<String, String> {
        val dash = id.lastIndexOf('-')
        if (dash <= 0) return id to ""
        val suffix = id.substring(dash + 1).lowercase()
        return if (suffix in EFFORT_SUFFIXES) id.substring(0, dash) to suffix else id to ""
    }

    // ---------------------------------------------------------------------------------- login

    /**
     * The sign-in URL in a CLI's login output. Prefers OAuth/authorize/device URLs over any other link
     * (docs, release notes), strips trailing punctuation, ignores plain http.
     */
    fun extractAuthUrl(lines: List<String>): String {
        val all = lines.flatMap { l -> Regex("https://[^\\s\"'<>`]+").findAll(l.replace(Regex("\u001B\\[[0-9;?]*[a-zA-Z]"), "")).map { it.value.trimEnd(')', '.', ',', ';', ']') }.toList() }
        val preferred = all.firstOrNull { u ->
            val x = u.lowercase()
            "oauth" in x || "authorize" in x || "/device" in x || "login" in x || "auth." in x
        }
        return preferred ?: all.firstOrNull().orEmpty()
    }

    /** One-time device code such as "ABCD-1234" / "46UW-LJU6P" in login output. */
    fun extractUserCode(lines: List<String>): String =
        lines.asSequence().mapNotNull { Regex("\\b([A-Z0-9]{4}-[A-Z0-9]{4,6})\\b").find(it)?.groupValues?.get(1) }.firstOrNull().orEmpty()

    /**
     * What the user pastes back can be the bare code or the whole callback URL; CLIs accept both,
     * but a URL pasted with surrounding text or a trailing newline is trimmed to the URL itself.
     */
    fun normalizePastedCode(input: String): String {
        val t = input.trim()
        val url = Regex("https?://\\S+").find(t)?.value
        return url ?: t.lines().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }

    // ---------------------------------------------------------------------------------- modes

    val MODES = listOf(
        CliMode("default", "每次询问", "改文件、跑命令前都先问你（推荐）"),
        CliMode("accept_edits", "自动接受编辑", "改文件不再问，跑命令仍然问"),
        CliMode("plan", "计划", "只读和规划，先给方案"),
        CliMode("read_only", "只读", "改文件、跑命令一律拒绝"),
        CliMode("auto", "自动", "交给 CLI 自己的自动判断"),
        CliMode("bypass", "跳过所有确认", "不再询问任何操作，只在可信目录里用")
    )

    /** Which unified modes an engine really has (Codex has no separate auto: its full access is bypass). */
    fun modesFor(engine: String): List<CliMode> = when (engine) {
        "codex" -> MODES.filter { it.id != "auto" }.map { if (it.id == "bypass") it.copy(label = "完全访问", hint = "不再审批、不限制文件系统（PRoot 里 bubblewrap 可能不可用）") else it }
        else -> MODES
    }

    fun modeLabel(id: String): String = MODES.firstOrNull { it.id == id }?.label ?: id

    /** Readable effort names; unknown levels show as the CLI wrote them. */
    fun effortLabel(e: String): String = when (e.lowercase()) {
        "" -> "默认"
        "none" -> "关闭"
        "minimal" -> "最低"
        "low" -> "低"
        "medium" -> "中"
        "high" -> "高"
        "xhigh", "extra" -> "超高"
        "max" -> "最高"
        "ultra" -> "极限"
        "persistent" -> "持续"
        else -> e
    }

    fun engineLabel(id: String): String = when (id) {
        "codex" -> "Codex"
        "claude" -> "Claude Code"
        "antigravity" -> "Antigravity"
        else -> id.removePrefix("acp:")
    }

    /** Context usage line for the session header, e.g. "上下文 37%". */
    fun contextLabel(meta: JSONObject?): String {
        val c = meta?.optJSONObject("context") ?: return ""
        if (c.has("percent") && !c.isNull("percent")) return "上下文 ${c.optInt("percent")}%"
        val used = c.optLong("usedTokens", -1)
        return if (used >= 0) "上下文 ${used / 1000}k" else ""
    }

    /** Account line from a backend status / session meta, without secrets. */
    fun accountLabel(account: JSONObject?): String {
        if (account == null) return ""
        val email = account.optString("email").takeIf { it.isNotBlank() && it != "null" }
        val plan = account.optString("planType").ifBlank { account.optString("subscriptionType") }.takeIf { it.isNotBlank() && it != "null" }
        val type = account.optString("type").ifBlank { account.optString("authMethod") }.takeIf { it.isNotBlank() && it != "null" && it != "none" }
        return listOfNotNull(email, plan, if (email == null) type else null).joinToString(" · ")
    }
}

/**
 * v0.9.2: login state machine shared by the engine screens (unit-tested).
 * idle → awaiting_browser (URL opened) → awaiting_code (back in BotHive and the CLI wants a code)
 * → verifying (code sent to the waiting login process) → logged_in / failed. A localhost callback that
 * lands by itself goes straight from awaiting_browser to logged_in.
 */
enum class LoginStage { IDLE, AWAITING_BROWSER, AWAITING_CODE, VERIFYING, LOGGED_IN, FAILED }

object LoginFlow {
    /** The bridge's login state ("starting/waiting/success/failed/cancelled") folded into the stage. */
    fun onBridge(stage: LoginStage, bridgeState: String, needsCode: Boolean, returned: Boolean): LoginStage = when (bridgeState) {
        "success" -> LoginStage.LOGGED_IN
        "failed", "cancelled" -> if (stage == LoginStage.IDLE) LoginStage.IDLE else LoginStage.FAILED
        "waiting", "starting" -> when (stage) {
            LoginStage.VERIFYING -> LoginStage.VERIFYING
            LoginStage.IDLE, LoginStage.AWAITING_BROWSER -> if (returned && needsCode) LoginStage.AWAITING_CODE else LoginStage.AWAITING_BROWSER
            else -> stage
        }
        else -> stage
    }

    /** The user came back from the browser (onResume). */
    fun onResume(stage: LoginStage, needsCode: Boolean): LoginStage =
        if (stage == LoginStage.AWAITING_BROWSER && needsCode) LoginStage.AWAITING_CODE else stage

    fun onSubmit(stage: LoginStage): LoginStage = if (stage == LoginStage.AWAITING_CODE || stage == LoginStage.FAILED) LoginStage.VERIFYING else stage

    fun label(stage: LoginStage): String = when (stage) {
        LoginStage.IDLE -> "未登录"
        LoginStage.AWAITING_BROWSER -> "请在浏览器里完成登录"
        LoginStage.AWAITING_CODE -> "粘贴授权码 (Auth Code)"
        LoginStage.VERIFYING -> "验证中…"
        LoginStage.LOGGED_IN -> "已登录"
        LoginStage.FAILED -> "登录失败"
    }

    private val CODE_URL = Regex("^https?://\\S*[?&#]code=[^&\\s]+\\S*$")
    private val CODE = Regex("^[A-Za-z0-9/_\\-#.~+=:%]{10,2048}$")

    /**
     * Whether clipboard text looks like an authorization code or a callback URL carrying one (Google
     * "4/0A…", Anthropic "abc#def", OAuth ?code=…). Plain words, sentences and other URLs do not count.
     */
    fun looksLikeAuthCode(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty() || t.length > 2048 || t.contains(' ') || t.contains('\n')) return false
        if (t.startsWith("http://") || t.startsWith("https://")) return CODE_URL.matches(t)
        if (!CODE.matches(t)) return false
        // A code mixes character classes; a single long lowercase word is not one.
        val classes = listOf(t.any { it.isUpperCase() }, t.any { it.isLowerCase() }, t.any { it.isDigit() }, t.any { !it.isLetterOrDigit() }).count { it }
        return classes >= 2
    }
}
