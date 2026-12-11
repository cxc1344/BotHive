package app.opengrok

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * v0.8.2 Automatic Skill Update Checker for `github.com/cxc1344/taste-engine`.
 *
 * Runs asynchronously on every app launch:
 *  - Fetches `SKILL.md` from GitHub (`main`, falling back to `master`) and checks `releases/latest`.
 *  - Parses YAML frontmatter `version:` (e.g. `5.1.0`) and compares against the locally installed version.
 *  - Whenever a newer version is found, sets [pendingUpdate] so the root UI displays a confirmation
 *    dialog asking the user whether to update immediately.
 */
data class SkillUpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val rawSkillMd: String,
    val releaseNotes: String,
    val repoUrl: String = "https://github.com/cxc1344/taste-engine"
)

object SkillUpdater {
    private const val PREFS = "taste_engine_updater"
    private const val KEY_VERSION = "installed_version"
    private const val DEFAULT_VERSION = "5.1.0"
    private const val REPO = "cxc1344/taste-engine"

    val pendingUpdate = mutableStateOf<SkillUpdateInfo?>(null)
    val checking = mutableStateOf(false)
    val lastStatus = mutableStateOf("")

    fun installedVersion(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_VERSION, DEFAULT_VERSION)
            ?.trim()
            ?.ifBlank { DEFAULT_VERSION }
            ?: DEFAULT_VERSION

    private fun saveInstalledVersion(ctx: Context, version: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_VERSION, version)
            .apply()
    }

    /** Checks GitHub for a newer Taste Engine skill version. Safe to call on every app open. */
    suspend fun checkForUpdate(ctx: Context, manual: Boolean = false): String = withContext(Dispatchers.IO) {
        if (checking.value) return@withContext "正在检查更新…"
        checking.value = true
        try {
            val localVer = installedVersion(ctx)
            val rawMd = fetchText("https://raw.githubusercontent.com/$REPO/main/SKILL.md")
                ?: fetchText("https://raw.githubusercontent.com/$REPO/master/SKILL.md")
            val releaseJson = fetchText("https://api.github.com/repos/$REPO/releases/latest")
                ?.let { runCatching { JSONObject(it) }.getOrNull() }

            val mdVer = rawMd?.let { extractFrontmatterVersion(it) }.orEmpty()
            val relTag = releaseJson?.optString("tag_name", "").orEmpty().trim().removePrefix("v").removePrefix("V")
            val relNotes = releaseJson?.optString("body", "").orEmpty().trim()

            val remoteVer = when {
                mdVer.isNotBlank() && relTag.isNotBlank() ->
                    if (compareSemver(relTag, mdVer) > 0) relTag else mdVer
                mdVer.isNotBlank() -> mdVer
                relTag.isNotBlank() -> relTag
                else -> ""
            }

            if (remoteVer.isBlank()) {
                val msg = "无法连接 GitHub 检查 Taste Engine 更新"
                if (manual) lastStatus.value = msg
                return@withContext msg
            }

            if (compareSemver(remoteVer, localVer) > 0) {
                val content = rawMd?.takeIf { it.isNotBlank() }
                    ?: "Taste Engine v$remoteVer 已发布，请前往 https://github.com/$REPO 查看更新详情。\n\n$relNotes"
                pendingUpdate.value = SkillUpdateInfo(
                    currentVersion = localVer,
                    latestVersion = remoteVer,
                    rawSkillMd = content,
                    releaseNotes = relNotes.ifBlank { extractSummaryPreview(content) }
                )
                val msg = "发现 Taste Engine 新版本 v$remoteVer（当前 v$localVer）"
                lastStatus.value = msg
                msg
            } else {
                val msg = "Taste Engine 已是最新版（v$localVer）"
                lastStatus.value = msg
                msg
            }
        } catch (e: Throwable) {
            val msg = "检查更新失败：${e.message?.take(60) ?: "网络错误"}"
            if (manual) lastStatus.value = msg
            msg
        } finally {
            checking.value = false
        }
    }

    /** Applies the pending update into BotHive's `preset-taste-engine` skill and persists the version. */
    fun applyUpdate(ctx: Context, store: Store) {
        val info = pendingUpdate.value ?: return
        val existing = store.skills.firstOrNull { it.id == "preset-taste-engine" }
        val updatedSkill = Skill(
            id = "preset-taste-engine",
            name = "Taste Engine v${info.latestVersion} 审美引擎",
            description = existing?.description?.ifBlank {
                "艺术总监级 UI/网页/App/动效审美引擎（来自 github.com/cxc1344/taste-engine）。"
            } ?: "艺术总监级 UI/网页/App/动效审美引擎（来自 github.com/cxc1344/taste-engine）。",
            content = info.rawSkillMd.trim()
        )
        store.saveSkill(updatedSkill)
        saveInstalledVersion(ctx, info.latestVersion)
        lastStatus.value = "已更新至 Taste Engine v${info.latestVersion}"
        pendingUpdate.value = null
    }

    fun dismissUpdate() {
        pendingUpdate.value = null
    }

    internal fun extractFrontmatterVersion(md: String): String {
        val fm = Regex("^---\\s*\\n([\\s\\S]*?)\\n---").find(md.trimStart())?.groupValues?.get(1) ?: return ""
        val ver = Regex("(?m)^version\\s*:\\s*['\"]?([0-9]+(?:\\.[0-9]+)*)['\"]?").find(fm)?.groupValues?.get(1)
        return ver?.trim().orEmpty()
    }

    internal fun compareSemver(a: String, b: String): Int {
        val pa = a.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun extractSummaryPreview(md: String): String {
        val body = md.replace(Regex("^---\\s*\\n[\\s\\S]*?\\n---\\s*"), "").trim()
        return body.lines().filter { it.isNotBlank() }.take(6).joinToString("\n").take(360)
    }

    private fun fetchText(urlStr: String): String? = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 7_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", "BotHive-SkillUpdater/0.8.2")
            setRequestProperty("Accept", "application/vnd.github+json, text/plain")
        }
        try {
            if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else null
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}

/** Root-level Liquid Glass update confirmation dialog shown automatically when a new Taste Engine version is detected. */
@Composable
fun SkillUpdateDialog(store: Store) {
    val info = SkillUpdater.pendingUpdate.value ?: return
    val ctx = LocalContext.current
    AlertDialog(
        onDismissRequest = { SkillUpdater.dismissUpdate() },
        containerColor = Card,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BixScene(action = BixAction.Briefing, compact = true)
                Column {
                    Text("发现 Taste Engine 技能更新", color = Fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Text("github.com/cxc1344/taste-engine", color = Sub, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            }
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                TasteEventBadge("v${info.currentVersion}  →  v${info.latestVersion}", Color(0xFFC8FF00))
                if (info.releaseNotes.isNotBlank()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .tasteMatteCard(radius = 12.dp)
                            .padding(10.dp)
                    ) {
                        Text(info.releaseNotes, color = Color(0xFFD6DAE3), fontSize = 12.sp, lineHeight = 18.sp)
                    }
                }
                Text("确认后会自动更新 BotHive 内置的 Taste Engine 审美技能，并在下一次发消息时立即生效。", color = Sub, fontSize = 11.5.sp)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                SkillUpdater.applyUpdate(ctx, store)
                Toast.makeText(ctx, "已更新 Taste Engine 至 v${info.latestVersion}", Toast.LENGTH_SHORT).show()
            }) {
                Text("立即更新", color = Color(0xFFC8FF00), fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = { SkillUpdater.dismissUpdate() }) {
                Text("稍后再说", color = Sub)
            }
        }
    )
}
