package app.opengrok

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import kotlinx.coroutines.launch
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.opengrok.liquid.drawGlassRim
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

// =====================================================================================================
// BotHive 0.9.1「水珠」wallpaper.
//
// The wallpaper is what every glass surface ultimately sits on. Default: a quiet honeycomb line field with
// a few warm honey light points (dark and light versions). The user may pick a photo from the gallery
// (PickVisualMedia); it is copied into the app's files, never referenced by URI.
//
// The wallpaper is rendered ONCE per size/theme into a bitmap (drawing it each frame is one texture blit).
// A 1/8-size, box-blurred copy ("frosted") is kept as well: Android 8-11 glass and all content cards sample
// it, so there is no per-frame blur for them.
// =====================================================================================================

object HiveWallpaper {
    private const val PREFS = "hive_wallpaper"
    private const val KEY_CUSTOM = "custom"
    const val FROST_SCALE = 8

    /** True when the user picked a photo. */
    val custom = mutableStateOf(false)
    /** Bumped whenever the picked photo changes. */
    val version = mutableIntStateOf(0)

    /** Frosted copy of the current wallpaper at 1/[FROST_SCALE] size, in root (window) coordinates. */
    val frosted = mutableStateOf<ImageBitmap?>(null, neverEqualPolicy())

    fun file(ctx: Context): File = File(ctx.filesDir, "wallpaper/wall.jpg")

    fun init(ctx: Context) {
        val on = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_CUSTOM, false)
        custom.value = on && file(ctx).exists()
    }

    /** Copies a picked image into app storage (long edge at most 2560 px). Returns false on failure. */
    suspend fun importFrom(ctx: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val bmp = decodeScaled(ctx, uri, 2560) ?: return@runCatching false
            val f = file(ctx)
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "wall.tmp")
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            bmp.recycle()
            if (!tmp.renameTo(f)) {
                tmp.copyTo(f, overwrite = true)
                tmp.delete()
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_CUSTOM, true).apply()
            withContext(Dispatchers.Main) {
                custom.value = true
                version.intValue++
            }
            true
        }.getOrDefault(false)
    }

    fun reset(ctx: Context) {
        runCatching { file(ctx).delete() }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_CUSTOM, false).apply()
        custom.value = false
        version.intValue++
    }

    private fun decodeScaled(ctx: Context, uri: Uri, maxEdge: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // ImageDecoder applies the EXIF rotation.
            return runCatching {
                val src = android.graphics.ImageDecoder.createSource(ctx.contentResolver, uri)
                android.graphics.ImageDecoder.decodeBitmap(src) { dec, info, _ ->
                    val w = info.size.width
                    val h = info.size.height
                    val edge = max(w, h)
                    if (edge > maxEdge) {
                        val s = maxEdge.toFloat() / edge
                        dec.setTargetSize((w * s).roundToInt().coerceAtLeast(1), (h * s).roundToInt().coerceAtLeast(1))
                    }
                    dec.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                }
            }.getOrNull()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val edge = max(bounds.outWidth, bounds.outHeight)
        if (edge <= 0) return null
        var sample = 1
        while (edge / sample > maxEdge) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    /** Renders the wallpaper for a [w]x[h] px window. Runs off the main thread. */
    internal fun render(ctx: Context, w: Int, h: Int, dark: Boolean, density: Density, useCustom: Boolean): Bitmap {
        val img = ImageBitmap(w, h)
        val canvas = Canvas(img)
        val photo = if (useCustom) runCatching {
            val f = file(ctx)
            val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.absolutePath, b)
            var sample = 1
            while (b.outWidth / (sample * 2) >= w && b.outHeight / (sample * 2) >= h) sample *= 2
            BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull() else null
        CanvasDrawScope().draw(density, LayoutDirection.Ltr, canvas, Size(w.toFloat(), h.toFloat())) {
            if (photo != null) drawPhoto(photo.asImageBitmap(), dark) else drawHoneycomb(dark)
        }
        photo?.recycle()
        return img.asAndroidBitmap()
    }

    /** The 1/8-size frosted copy. */
    internal fun frost(full: Bitmap): Bitmap {
        val sw = (full.width / FROST_SCALE).coerceAtLeast(1)
        val sh = (full.height / FROST_SCALE).coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(full, sw, sh, true)
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        FrostBlur.blur(px, sw, sh, radius = 3, passes = 3)
        val out = small.copy(Bitmap.Config.ARGB_8888, true)
        out.setPixels(px, 0, sw, 0, 0, sw, sh)
        if (out !== small) small.recycle()
        return out
    }
}

/** Separable box blur on ARGB pixels (three passes approximate a gaussian). Pure, unit-testable. */
object FrostBlur {
    fun blur(px: IntArray, w: Int, h: Int, radius: Int, passes: Int) {
        if (w <= 0 || h <= 0 || radius <= 0) return
        val tmp = IntArray(px.size)
        repeat(passes) {
            pass(px, tmp, w, h, radius, horizontal = true)
            pass(tmp, px, w, h, radius, horizontal = false)
        }
    }

    private fun pass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
        val len = if (horizontal) w else h
        val lines = if (horizontal) h else w
        val win = 2 * r + 1
        for (line in 0 until lines) {
            var sa = 0; var sr = 0; var sg = 0; var sb = 0
            fun at(i: Int): Int {
                val c = i.coerceIn(0, len - 1)
                return if (horizontal) src[line * w + c] else src[c * w + line]
            }
            for (i in -r..r) {
                val p = at(i)
                sa += p ushr 24; sr += (p shr 16) and 0xFF; sg += (p shr 8) and 0xFF; sb += p and 0xFF
            }
            for (i in 0 until len) {
                val idx = if (horizontal) line * w + i else i * w + line
                dst[idx] = ((sa / win) shl 24) or ((sr / win) shl 16) or ((sg / win) shl 8) or (sb / win)
                val out = at(i - r)
                val inn = at(i + r + 1)
                sa += (inn ushr 24) - (out ushr 24)
                sr += ((inn shr 16) and 0xFF) - ((out shr 16) and 0xFF)
                sg += ((inn shr 8) and 0xFF) - ((out shr 8) and 0xFF)
                sb += (inn and 0xFF) - (out and 0xFF)
            }
        }
    }
}

private val HONEY = Color(0xFFFFB020)

/** Warm light points: (x, y) as fractions of the window, radius in dp. */
private val LIGHTS = listOf(
    Triple(0.16f, 0.13f, 170f),
    Triple(0.86f, 0.36f, 130f),
    Triple(0.28f, 0.66f, 190f),
    Triple(0.78f, 0.88f, 140f)
)

private fun DrawScope.honeycombPath(cell: Float): Path {
    // pointy-top hexagons of circumradius [cell]
    val hw = sqrt(3f) * cell
    val rowH = 1.5f * cell
    val p = Path()
    val cols = ceil(size.width / hw).toInt() + 2
    val rows = ceil(size.height / rowH).toInt() + 2
    for (row in -1 until rows) {
        val cy = row * rowH
        val off = if (row % 2 != 0) hw / 2f else 0f
        for (col in -1 until cols) {
            val cx = col * hw + off
            p.moveTo(cx, cy - cell)
            p.lineTo(cx + hw / 2f, cy - cell / 2f)
            p.lineTo(cx + hw / 2f, cy + cell / 2f)
            p.lineTo(cx, cy + cell)
            p.lineTo(cx - hw / 2f, cy + cell / 2f)
            p.lineTo(cx - hw / 2f, cy - cell / 2f)
            p.close()
        }
    }
    return p
}

/** The default wallpaper: honeycomb line field + a few warm honey light points. Not a colour blob. */
internal fun DrawScope.drawHoneycomb(dark: Boolean) {
    val top = if (dark) Color(0xFF0F0E0C) else Color(0xFFF7F5F0)
    val bottom = if (dark) Color(0xFF09090B) else Color(0xFFEEEBE4)
    drawRect(Brush.verticalGradient(listOf(top, bottom)))
    val hex = honeycombPath(26.dp.toPx())
    val line = Stroke(width = 1.dp.toPx())
    // base line field: barely there
    drawPath(hex, if (dark) Color(0xFFFFE4B0).copy(alpha = 0.05f) else Color(0xFF6B5A3A).copy(alpha = 0.075f), style = line)
    for ((fx, fy, rdp) in LIGHTS) {
        val c = Offset(size.width * fx, size.height * fy)
        val r = rdp.dp.toPx()
        // the honeycomb lights up around each point (lines only, no filled glow)
        drawPath(
            hex,
            Brush.radialGradient(
                0f to HONEY.copy(alpha = if (dark) 0.42f else 0.34f),
                0.45f to HONEY.copy(alpha = if (dark) 0.14f else 0.12f),
                1f to Color.Transparent,
                center = c, radius = r
            ),
            style = Stroke(width = 1.2.dp.toPx())
        )
        // a small warm point with a tight halo
        val halo = 20.dp.toPx()
        drawCircle(
            Brush.radialGradient(
                0f to HONEY.copy(alpha = if (dark) 0.30f else 0.22f), 1f to Color.Transparent,
                center = c, radius = halo
            ),
            radius = halo, center = c
        )
        drawCircle(Color(0xFFFFE3A3).copy(alpha = if (dark) 0.95f else 0.85f), radius = 1.8.dp.toPx(), center = c)
    }
}

/** A user photo, centre-cropped, dimmed (dark) or lifted (light) so text on glass stays legible. */
private fun DrawScope.drawPhoto(img: ImageBitmap, dark: Boolean) {
    val s = max(size.width / img.width, size.height / img.height)
    val dw = img.width * s
    val dh = img.height * s
    drawImage(
        img,
        dstOffset = IntOffset(((size.width - dw) / 2f).roundToInt(), ((size.height - dh) / 2f).roundToInt()),
        dstSize = IntSize(dw.roundToInt(), dh.roundToInt()),
        filterQuality = FilterQuality.Medium
    )
    drawRect(if (dark) Color.Black.copy(alpha = 0.38f) else Color.White.copy(alpha = 0.30f))
}

/**
 * Fullscreen wallpaper. Put it at the root, at window position (0,0): the frosted copy is mapped in root
 * coordinates.
 */
@Composable
fun HiveWallpaperLayer(modifier: Modifier = Modifier) {
    if (StartupHealth.recovery) return
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val dark = HiveTheme.isDark
    val custom = HiveWallpaper.custom.value
    val ver = HiveWallpaper.version.intValue
    var size by remember { mutableStateOf(IntSize.Zero) }
    val image by produceState<ImageBitmap?>(null, size, dark, custom, ver) {
        val sz = size
        if (sz.width <= 0 || sz.height <= 0) return@produceState
        val result = withContext(Dispatchers.Default) {
            runCatching {
                val full = HiveWallpaper.render(ctx, sz.width, sz.height, dark, density, custom)
                full to HiveWallpaper.frost(full)
            }.getOrNull()
        } ?: return@produceState
        value = result.first.asImageBitmap()
        HiveWallpaper.frosted.value = result.second.asImageBitmap()
    }
    val bg = HiveColors.bg
    Box(
        modifier.fillMaxSize()
            .onSizeChanged { if (it != size) size = it }
            .drawBehind {
                val img = image
                if (img == null || img.width != size.width.toInt() || img.height != size.height.toInt()) {
                    drawRect(bg)
                    if (img != null) drawImage(img, dstSize = IntSize(size.width.toInt(), size.height.toInt()))
                } else {
                    drawImage(img)
                }
            }
    )
}

/** Draws the frosted wallpaper under a surface whose origin sits at [rootPos] in the window. */
internal fun DrawScope.drawFrostedWallpaper(rootPos: Offset, rect: Rect, radius: Float): Boolean {
    val img = HiveWallpaper.frosted.value ?: return false
    val k = HiveWallpaper.FROST_SCALE.toFloat()
    val sx = ((rootPos.x + rect.left) / k)
    val sy = ((rootPos.y + rect.top) / k)
    val sw = (rect.width / k).coerceAtLeast(1f)
    val sh = (rect.height / k).coerceAtLeast(1f)
    val ix = sx.roundToInt().coerceIn(0, (img.width - 1).coerceAtLeast(0))
    val iy = sy.roundToInt().coerceIn(0, (img.height - 1).coerceAtLeast(0))
    val iw = sw.roundToInt().coerceIn(1, img.width - ix)
    val ih = sh.roundToInt().coerceIn(1, img.height - iy)
    val path = Path().apply { addRoundRect(RoundRect(rect, CornerRadius(radius, radius))) }
    clipPath(path) {
        drawImage(
            img,
            srcOffset = IntOffset(ix, iy), srcSize = IntSize(iw, ih),
            dstOffset = IntOffset(rect.left.roundToInt(), rect.top.roundToInt()),
            dstSize = IntSize(rect.width.roundToInt(), rect.height.roundToInt()),
            filterQuality = FilterQuality.Low
        )
    }
    return true
}

private class RootPos {
    var pos by mutableStateOf(Offset.Zero)
}

/**
 * Content glass (「常规」frosted glass) for cards and rows that sit on the page: samples the pre-frosted
 * wallpaper (no per-frame blur, any Android version), tints it with [color] for legibility and adds a
 * hairline rim. Off tier = matte.
 */
fun Modifier.contentGlass(radius: Dp = HiveSpace.radiusRow, color: Color? = null, hairline: Boolean = true): Modifier = composed {
    val shape = RoundedCornerShape(radius)
    val base = color ?: HiveColors.surface
    val tier = GlassStyle.tier.value
    if (!tier.glassLayers || HiveWallpaper.frosted.value == null) {
        var m = this.clip(shape).background(base)
        if (hairline) m = m.border(1.dp, HiveColors.hairline, shape)
        return@composed m
    }
    val holder = remember { RootPos() }
    val dark = HiveTheme.isDark
    val k = GlassStyle.effectiveIntensity
    // More see-through as the user raises glass intensity, but never below ~66% cover for text.
    val cover = ((if (dark) 0.84f else 0.80f) - 0.16f * k).coerceIn(0.66f, 0.86f) * base.alpha.coerceIn(0f, 1f).let { if (it < 0.01f) 1f else it }
    val density = LocalDensity.current
    val rPx = with(density) { radius.toPx() }
    this
        .onGloballyPositioned { val p = it.positionInRoot(); if (p != holder.pos) holder.pos = p }
        .drawWithContent {
            val rect = Rect(Offset.Zero, size)
            val r = rPx.coerceAtMost(size.minDimension / 2f)
            val ok = drawFrostedWallpaper(holder.pos, rect, r)
            drawRoundRect(base.copy(alpha = if (ok) cover else 1f), cornerRadius = CornerRadius(r, r))
            if (hairline) drawGlassRim(rect, r, strength = 0.55f, dark = dark)
            drawContent()
        }
        .clip(shape)
}

/** Settings → 外观 →「壁纸」: default honeycomb or a photo from the gallery. */
@Composable
fun WallpaperCard() {
    val ctx = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            busy = true
            error = null
            scope.launch {
                val ok = HiveWallpaper.importFrom(ctx, uri)
                busy = false
                if (!ok) error = "这张图片读不出来，换一张试试。"
            }
        }
    }
    val custom = HiveWallpaper.custom.value
    androidx.compose.foundation.layout.Column(
        Modifier.fillMaxWidth().matte().padding(16.dp),
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)
    ) {
        androidx.compose.material3.Text("壁纸", style = HiveType.headline)
        androidx.compose.material3.Text(
            if (custom) "当前：相册里的图片（已存进应用，自动压暗/提亮保证文字看得清）"
            else "当前：默认蜂巢（深色、浅色各一版）",
            style = HiveType.caption
        )
        error?.let { androidx.compose.material3.Text(it, style = HiveType.caption.copy(color = HiveColors.danger)) }
        androidx.compose.foundation.layout.Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
            HiveButton(if (busy) "处理中…" else "从相册选择", compact = true, enabled = !busy) {
                picker.launch(
                    androidx.activity.result.PickVisualMediaRequest(
                        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly
                    )
                )
            }
            if (custom) HiveButton("恢复默认", compact = true, kind = HiveButtonKind.Secondary) { HiveWallpaper.reset(ctx) }
        }
    }
}

