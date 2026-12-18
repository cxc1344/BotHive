package app.opengrok

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * v0.9.2: agent avatars. A Bot's [Bot.avatar] is one of
 *  - "" : the generated pixel bee (as before),
 *  - "img:<file>:circle|square" : a photo the user picked (Android photo picker, no storage permission),
 *    cropped to a square and stored as a private copy under files/avatars/,
 *  - "mono:<n>" : a monogram (first letter of the name, never an emoji) on palette colour n.
 * Pure parts are unit-tested in V092ExtrasTest.
 */
object AvatarSpec {
    const val DIR = "avatars"
    const val OUT_PX = 320

    /** Background colours of monograms (ARGB). Chosen for white text contrast. */
    val PALETTE: List<Long> = listOf(0xFF3B5BDB, 0xFF0C8599, 0xFF2B8A3E, 0xFFE8590C, 0xFFC2255C, 0xFF7048E8, 0xFF495057, 0xFFB08800)

    sealed class Kind {
        object Bee : Kind()
        data class Little(val id: String) : Kind()
        data class Image(val file: String, val circle: Boolean) : Kind()
        data class Monogram(val color: Int) : Kind()
    }

    fun parse(spec: String): Kind {
        val s = spec.trim()
        if (s.startsWith("bix:") && s.removePrefix("bix:") in LittleBix.variants + "honey") return Kind.Little(s.removePrefix("bix:"))
        if (s.startsWith("img:")) {
            val parts = s.removePrefix("img:").split(':')
            val file = parts.getOrNull(0).orEmpty()
            if (file.matches(Regex("[A-Za-z0-9_.-]{1,80}")) && !file.startsWith(".")) return Kind.Image(file, parts.getOrNull(1) != "square")
        }
        if (s.startsWith("mono:")) {
            val n = s.removePrefix("mono:").toIntOrNull() ?: 0
            return Kind.Monogram(Math.floorMod(n, PALETTE.size))
        }
        return Kind.Bee
    }

    fun image(file: String, circle: Boolean) = "img:$file:" + if (circle) "circle" else "square"
    fun monogram(color: Int) = "mono:" + Math.floorMod(color, PALETTE.size)

    /** Default monogram colour of an agent, stable per id. */
    fun defaultColor(id: String): Int = Math.floorMod(id.hashCode(), PALETTE.size)

    /**
     * The monogram text: the first letter or CJK character of the name (Latin upper-cased); emoji,
     * symbols and punctuation are skipped. "?" when the name has none.
     */
    fun monogramText(name: String): String {
        var i = 0
        while (i < name.length) {
            val cp = name.codePointAt(i)
            i += Character.charCount(cp)
            if (Character.isLetterOrDigit(cp) && Character.charCount(cp) == 1 && Character.getType(cp) != Character.OTHER_SYMBOL.toInt()) {
                return String(Character.toChars(cp)).uppercase()
            }
        }
        return "?"
    }

    /**
     * Square crop rectangle (left, top, side) inside a w×h image: [zoom] ≥ 1 shrinks the square,
     * [cx]/[cy] in 0..1 move its centre; always kept inside the image.
     */
    fun cropRect(w: Int, h: Int, zoom: Float, cx: Float, cy: Float): Triple<Int, Int, Int> {
        val side = (minOf(w, h) / zoom.coerceIn(1f, 4f)).toInt().coerceAtLeast(1)
        val left = ((w * cx.coerceIn(0f, 1f)) - side / 2f).toInt().coerceIn(0, w - side)
        val top = ((h * cy.coerceIn(0f, 1f)) - side / 2f).toInt().coerceIn(0, h - side)
        return Triple(left, top, side)
    }

    fun dir(ctx: Context) = File(ctx.applicationContext.filesDir, DIR).apply { mkdirs() }

    /** Reads a picked image (downsampled to ~2048 px) — no storage permission: the picker grants this Uri. */
    fun decode(ctx: Context, uri: Uri): Bitmap? = runCatching {
        val cr = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
    }.getOrNull()

    /** Crops, scales to [OUT_PX] and writes a PNG copy for [botId]; returns the file name. Old copies are removed. */
    fun save(ctx: Context, botId: String, src: Bitmap, zoom: Float, cx: Float, cy: Float): String {
        val (l, t, side) = cropRect(src.width, src.height, zoom, cx, cy)
        val out = Bitmap.createBitmap(OUT_PX, OUT_PX, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(src, Rect(l, t, l + side, t + side), Rect(0, 0, OUT_PX, OUT_PX), Paint(Paint.FILTER_BITMAP_FLAG))
        val safe = botId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(40)
        val name = "${safe}_${System.currentTimeMillis().toString(36)}.png"
        val d = dir(ctx)
        File(d, name).outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
        d.listFiles()?.filter { it.name.startsWith(safe + "_") && it.name != name }?.forEach { it.delete() }
        return name
    }

    fun deleteFor(ctx: Context, botId: String) {
        val safe = botId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(40)
        dir(ctx).listFiles()?.filter { it.name.startsWith(safe + "_") }?.forEach { it.delete() }
    }
}

/** Decoded avatar images, keyed by file name (they are small and immutable: a new pick is a new file). */
private object AvatarCache {
    val map = java.util.concurrent.ConcurrentHashMap<String, ImageBitmap>()
}

/** The agent behind an Avatar seed ("bot:<id>" or the main agent's id): (spec, name) when it has a custom avatar. */
internal fun avatarSpecFor(ctx: Context, seed: String): Pair<String, String>? {
    val app = ctx.applicationContext as? OgApp ?: return null
    val store = runCatching { app.store }.getOrNull() ?: return null
    val b = when {
        seed == AGENT_ID -> store.agent.value
        seed.startsWith("bot:") -> store.bot(seed.removePrefix("bot:"))
        else -> null
    } ?: return null
    return if (AvatarSpec.parse(b.avatar) is AvatarSpec.Kind.Bee) null else b.avatar to b.name
}

/** Draws a monogram or photo avatar ([spec] must not be the bee). */
@Composable
fun AvatarFace(spec: String, name: String, size: Dp, idForColor: String) {
    val ctx = LocalContext.current
    val k = AvatarSpec.parse(spec)
    if (k is AvatarSpec.Kind.Little) { LittleBixFace(k.id, size); return }
    if (k is AvatarSpec.Kind.Image) {
        var img by remember(k.file) { mutableStateOf(AvatarCache.map[k.file]) }
        LaunchedEffect(k.file) {
            if (img == null) img = withContext(Dispatchers.IO) {
                runCatching { BitmapFactory.decodeFile(File(AvatarSpec.dir(ctx), k.file).absolutePath)?.asImageBitmap() }.getOrNull()
            }?.also { AvatarCache.map[k.file] = it }
        }
        val shape: Shape = if (k.circle) CircleShape else RoundedCornerShape(size * 0.22f)
        val i = img
        if (i != null) {
            Image(i, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(size).clip(shape))
            return
        }
    }
    val color = (k as? AvatarSpec.Kind.Monogram)?.color ?: AvatarSpec.defaultColor(idForColor)
    Box(Modifier.size(size).clip(CircleShape).background(Color(AvatarSpec.PALETTE[color])), contentAlignment = Alignment.Center) {
        Text(AvatarSpec.monogramText(name), color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = (size.value * 0.42f).sp)
    }
}

/**
 * Avatar editor: pick a photo (photo picker → square crop with zoom/position, circle or rounded
 * square), a monogram colour, or go back to the generated bee. [onSave] gets the new spec.
 */
@Composable
fun AvatarEditorDialog(bot: Bot, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    val ctx = LocalContext.current
    var picked by remember { mutableStateOf<Bitmap?>(null) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var cx by remember { mutableFloatStateOf(0.5f) }
    var cy by remember { mutableFloatStateOf(0.5f) }
    var circle by remember { mutableStateOf(true) }
    var color by remember { mutableIntStateOf((AvatarSpec.parse(bot.avatar) as? AvatarSpec.Kind.Monogram)?.color ?: AvatarSpec.defaultColor(bot.id)) }
    var error by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            val b = AvatarSpec.decode(ctx, uri)
            if (b == null) error = "读不了这张图片" else { picked = b; zoom = 1f; cx = 0.5f; cy = 0.5f; error = "" }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("头像") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val src = picked
                if (src != null) {
                    val (l, t, side) = AvatarSpec.cropRect(src.width, src.height, zoom, cx, cy)
                    val preview = remember(src, l, t, side) { Bitmap.createBitmap(src, l, t, side, side).asImageBitmap() }
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Image(preview, null, contentScale = ContentScale.Crop,
                            modifier = Modifier.size(140.dp).clip(if (circle) CircleShape else RoundedCornerShape(30.dp)))
                    }
                    Text("缩放", style = HiveType.caption); Slider(zoom, { zoom = it }, valueRange = 1f..4f)
                    Text("左右", style = HiveType.caption); Slider(cx, { cx = it })
                    Text("上下", style = HiveType.caption); Slider(cy, { cy = it })
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HiveChipPill("圆形", circle, onClick = { circle = true })
                        HiveChipPill("圆角方形", !circle, onClick = { circle = false })
                    }
                } else {
                    HiveButton("从相册选一张照片", compact = true, kind = HiveButtonKind.Secondary) {
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }
                    Text("只读取你选中的那一张，不需要存储权限；会在 App 里保存一份裁好的副本。", style = HiveType.micro)
                    Spacer(Modifier.height(4.dp))
                    Text("或者用字母头像：", style = HiveType.caption)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        AvatarSpec.PALETTE.forEachIndexed { i, c ->
                            Box(Modifier.size(40.dp).clip(CircleShape).background(Color(c))
                                .border(if (i == color) 3.dp else 0.dp, if (i == color) HiveColors.accentInk else Color.Transparent, CircleShape)
                                .clickable { color = i }, contentAlignment = Alignment.Center) {
                                Text(AvatarSpec.monogramText(bot.name), color = Color.White, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
                if (error.isNotBlank()) Text(error, color = HiveColors.danger, style = HiveType.caption)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val src = picked
                if (src != null) {
                    val file = runCatching { AvatarSpec.save(ctx, bot.id, src, zoom, cx, cy) }.getOrElse { error = "保存失败：${it.message}"; return@TextButton }
                    onSave(AvatarSpec.image(file, circle))
                } else onSave(AvatarSpec.monogram(color))
            }) { Text(if (picked != null) "用这张" else "用字母头像") }
        },
        dismissButton = {
            Row {
                if (bot.avatar.isNotBlank()) TextButton(onClick = { AvatarSpec.deleteFor(ctx, bot.id); onSave("") }) { Text("恢复默认") }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}
