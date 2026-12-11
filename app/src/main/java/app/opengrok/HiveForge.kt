package app.opengrok

import android.content.Context
import androidx.compose.runtime.mutableStateListOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * v0.8.0 Hive Forge (蜂巢自造工具工坊).
 *
 * Lets users—or Agents themselves via `forge_create`—forge reusable custom tools (Sandbox Shell
 * script, HTTP GET/POST request, or Parameterized Template) that are hot-registered into Agent.kt
 * as `forge_<name>` and governed by Policy.kt.
 */
enum class ForgeToolKind(val label: String) {
    SHELL("沙盒脚本"),
    HTTP("HTTP 请求"),
    TEMPLATE("文本模板")
}

data class ForgeTool(
    val id: String,
    val name: String,            // snake_case identifier, invoked as forge_<name>
    val title: String,
    val description: String,
    val kind: ForgeToolKind,
    val body: String,            // shell command / URL (with optional "POST " prefix) / template text
    val params: List<String>,    // placeholder parameter names like ["url", "query"]
    val enabled: Boolean = true,
    val calls: Int = 0,
    val lastOutput: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

object HiveForge {
    val tools = mutableStateListOf<ForgeTool>()
    private var file: File? = null

    fun init(ctx: Context) {
        val f = File(ctx.filesDir, "hive_forge.json")
        file = f
        if (tools.isNotEmpty()) return
        if (f.exists()) {
            runCatching {
                val arr = JSONArray(f.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val pArr = o.optJSONArray("params") ?: JSONArray()
                    val params = (0 until pArr.length()).map { pArr.optString(it) }.filter { it.isNotBlank() }
                    tools.add(
                        ForgeTool(
                            id = o.optString("id", UUID.randomUUID().toString().take(8)),
                            name = sanitizeName(o.optString("name", "tool")),
                            title = o.optString("title", "自定义工具"),
                            description = o.optString("description", ""),
                            kind = ForgeToolKind.entries.firstOrNull { it.name == o.optString("kind") } ?: ForgeToolKind.SHELL,
                            body = o.optString("body", ""),
                            params = params,
                            enabled = o.optBoolean("enabled", true),
                            calls = o.optInt("calls", 0),
                            lastOutput = o.optString("lastOutput", ""),
                            createdAt = o.optLong("createdAt", System.currentTimeMillis())
                        )
                    )
                }
            }
        }
        if (tools.isEmpty()) {
            // Seed 3 immediately useful starter tools
            tools.addAll(
                listOf(
                    ForgeTool(
                        id = "fg_sysinfo",
                        name = "sys_probe",
                        title = "沙盒环境体检",
                        description = "检查当前 Bot 的 Ubuntu 沙盒系统版本、内存与磁盘占用。",
                        kind = ForgeToolKind.SHELL,
                        body = "uname -a && free -h && df -h /workspace 2>/dev/null || df -h .",
                        params = emptyList()
                    ),
                    ForgeTool(
                        id = "fg_http_ping",
                        name = "http_probe",
                        title = "网页状态探测",
                        description = "向目标 URL 发起轻量 HTTP GET 探测并返回状态码与响应片段。",
                        kind = ForgeToolKind.HTTP,
                        body = "{{url}}",
                        params = listOf("url")
                    ),
                    ForgeTool(
                        id = "fg_brief_tpl",
                        name = "brief_card",
                        title = "结构化简报模板",
                        description = "将主题与要点快速格式化为标准蜂巢简报卡片。",
                        kind = ForgeToolKind.TEMPLATE,
                        body = "【蜂巢简报 · {{topic}}】\n核心结论：{{summary}}\n下一步动作：{{next_step}}",
                        params = listOf("topic", "summary", "next_step")
                    )
                )
            )
            save()
        }
    }

    private fun save() {
        val f = file ?: return
        runCatching {
            val arr = JSONArray()
            tools.forEach { t ->
                arr.put(
                    JSONObject()
                        .put("id", t.id)
                        .put("name", t.name)
                        .put("title", t.title)
                        .put("description", t.description)
                        .put("kind", t.kind.name)
                        .put("body", t.body)
                        .put("params", JSONArray(t.params))
                        .put("enabled", t.enabled)
                        .put("calls", t.calls)
                        .put("lastOutput", t.lastOutput.take(600))
                        .put("createdAt", t.createdAt)
                )
            }
            f.writeText(arr.toString())
        }
    }

    fun sanitizeName(raw: String): String =
        raw.trim().lowercase().replace(Regex("[^a-z0-9_]+"), "_").trim('_').ifBlank { "custom_tool" }.take(32)

    fun extractParams(body: String): List<String> =
        Regex("\\{\\{\\s*([a-zA-Z0-9_]+)\\s*\\}\\}")
            .findAll(body)
            .map { it.groupValues[1] }
            .distinct()
            .toList()

    fun createOrUpdate(
        name: String,
        title: String,
        description: String,
        kind: ForgeToolKind,
        body: String
    ): ForgeTool {
        val cleanName = sanitizeName(name)
        val params = extractParams(body)
        val existingIdx = tools.indexOfFirst { it.name == cleanName }
        val tool = ForgeTool(
            id = if (existingIdx >= 0) tools[existingIdx].id else "fg_" + UUID.randomUUID().toString().take(6),
            name = cleanName,
            title = title.trim().ifBlank { cleanName },
            description = description.trim().ifBlank { "蜂巢自造工具 ($cleanName)" },
            kind = kind,
            body = body.trim(),
            params = params,
            enabled = true,
            calls = if (existingIdx >= 0) tools[existingIdx].calls else 0
        )
        if (existingIdx >= 0) tools[existingIdx] = tool else tools.add(0, tool)
        save()
        return tool
    }

    fun toggle(id: String) {
        val idx = tools.indexOfFirst { it.id == id }
        if (idx < 0) return
        tools[idx] = tools[idx].copy(enabled = !tools[idx].enabled)
        save()
    }

    fun delete(id: String) {
        tools.removeAll { it.id == id }
        save()
    }

    fun findByAgentToolName(agentToolName: String): ForgeTool? {
        if (!agentToolName.startsWith("forge_")) return null
        val key = agentToolName.removePrefix("forge_")
        return tools.firstOrNull { it.enabled && it.name == key }
    }

    /** Generates OpenAI-compatible function tool definitions for all enabled forged tools. */
    fun buildAgentToolSchemas(): List<JSONObject> = tools.filter { it.enabled }.map { t ->
        val props = JSONObject()
        val req = JSONArray()
        t.params.forEach { p ->
            props.put(p, JSONObject().put("type", "string").put("description", "参数 $p"))
            req.put(p)
        }
        val paramsObj = JSONObject()
            .put("type", "object")
            .put("properties", props)
        if (req.length() > 0) paramsObj.put("required", req)
        JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", "forge_${t.name}")
                    .put("description", "[蜂巢自造工具 · ${t.kind.label}] ${t.title}：${t.description}")
                    .put("parameters", paramsObj)
            )
    }

    /** Executes a forged tool with the given argument map and records telemetry. */
    suspend fun execute(
        ctx: Context,
        botId: String,
        tool: ForgeTool,
        args: Map<String, String>
    ): String = withContext(Dispatchers.IO) {
        var rendered = tool.body
        tool.params.forEach { key ->
            val value = args[key].orEmpty()
            rendered = rendered.replace(Regex("\\{\\{\\s*$key\\s*\\}\\}"), value)
        }
        val output = when (tool.kind) {
            ForgeToolKind.TEMPLATE -> rendered
            ForgeToolKind.SHELL -> {
                val safeBotId = botId.ifBlank { "forge_default" }.replace(Regex("[^A-Za-z0-9_-]"), "_")
                runCatching { Sandbox(ctx, safeBotId).exec(rendered, timeoutSec = 25) }
                    .getOrElse { "沙盒执行失败：${it.message ?: "未知错误"}" }
            }
            ForgeToolKind.HTTP -> runHttpRequest(rendered)
        }.take(4000)

        val idx = tools.indexOfFirst { it.id == tool.id }
        if (idx >= 0) {
            tools[idx] = tools[idx].copy(calls = tools[idx].calls + 1, lastOutput = output)
            save()
        }
        output
    }

    private fun runHttpRequest(spec: String): String = runCatching {
        val trimmed = spec.trim()
        val isPost = trimmed.startsWith("POST ", ignoreCase = true)
        val urlStr = if (isPost) trimmed.substring(5).trim() else trimmed.removePrefix("GET ").trim()
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = if (isPost) "POST" else "GET"
            connectTimeout = 10_000
            readTimeout = 12_000
            setRequestProperty("User-Agent", "BotHive-Forge/0.8.0")
        }
        val code = conn.responseCode
        val stream = if (code in 200..399) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty().take(2800)
        conn.disconnect()
        "HTTP $code\n$body"
    }.getOrElse { "HTTP 请求失败：${it.message ?: "未知错误"}" }
}
