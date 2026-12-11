package app.opengrok

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v0.8.0 Bix Evolution & Holographic Hive Report Card.
 *
 * Computes Bix's live XP and evolution rank from real on-device activity (SuperAgent tickets,
 * HivePipeline runs, MemoryPod entries, HiveForge tools, War Room rounds, Model Arena battles,
 * and HiveBlackboard notes), tracks 8-bit pixel accessories, and renders a crisp Titanium
 * Obsidian Liquid Glass PNG report card exported directly to the gallery & share sheet.
 */
data class BixRankTier(
    val level: Int,
    val title: String,
    val minXp: Int,
    val accentHex: Long,
    val unlockHint: String
)

data class BixEvolutionSnapshot(
    val xp: Int,
    val tier: BixRankTier,
    val nextTier: BixRankTier?,
    val progress: Float,
    val ticketsCount: Int,
    val pipelinesCount: Int,
    val memoriesCount: Int,
    val forgedToolsCount: Int,
    val warRoomsCount: Int,
    val arenaMatchesCount: Int,
    val blackboardNotesCount: Int
)

object BixEvolution {
    val tiers = listOf(
        BixRankTier(1, "工蜂学徒 · Worker", 0, 0xFFFFD166, "基础原味 / 墨镜 / 安全帽"),
        BixRankTier(2, "斥候巡航 · Scout", 80, 0xFF9DDC77, "里程碑配饰：英雄披风"),
        BixRankTier(3, "调度长 · Dispatcher", 220, 0xFF5CE1E6, "里程碑配饰：宇航头盔"),
        BixRankTier(4, "蜂巢架构师 · Architect", 450, 0xFFC8FF00, "里程碑配饰：赛博光环"),
        BixRankTier(5, "创世蜂王 · Genesis Queen", 800, 0xFFFF8F5C, "全图鉴满级 · 蜂巢创世徽章")
    )

    fun snapshot(): BixEvolutionSnapshot {
        val tickets = SuperAgent.tickets.size
        val pipelines = HivePipeline.pipelines.size
        val memories = MemoryPod.records.size
        val forged = HiveForge.tools.size
        val warRooms = HiveWarRoom.sessions.size
        val arena = ModelArena.history.size
        val board = HiveBlackboard.notes.size

        val xp = tickets * 25 +
            pipelines * 40 +
            memories * 12 +
            forged * 35 +
            warRooms * 30 +
            arena * 20 +
            board * 10

        val current = tiers.lastOrNull { xp >= it.minXp } ?: tiers.first()
        val next = tiers.firstOrNull { it.minXp > current.minXp }
        val progress = if (next == null) 1f else {
            ((xp - current.minXp).toFloat() / (next.minXp - current.minXp).coerceAtLeast(1)).coerceIn(0f, 1f)
        }
        return BixEvolutionSnapshot(
            xp = xp,
            tier = current,
            nextTier = next,
            progress = progress,
            ticketsCount = tickets,
            pipelinesCount = pipelines,
            memoriesCount = memories,
            forgedToolsCount = forged,
            warRoomsCount = warRooms,
            arenaMatchesCount = arena,
            blackboardNotesCount = board
        )
    }

    fun isMilestoneEarned(acc: BixAccessory, xp: Int): Boolean = when (acc) {
        BixAccessory.Cape -> xp >= 80
        BixAccessory.Astronaut -> xp >= 220
        BixAccessory.CyberHalo -> xp >= 450
        else -> true
    }

    /** Renders a 1080x1440 Titanium Obsidian Liquid Glass PNG report card with authentic 8-bit Bix. */
    fun renderReportBitmap(snap: BixEvolutionSnapshot, accessory: BixAccessory): Bitmap {
        val w = 1080
        val h = 1440
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        bgPaint.shader = LinearGradient(
            0f, 0f, w.toFloat(), h.toFloat(),
            intArrayOf(0xFF090B0F.toInt(), 0xFF131722.toInt(), 0xFF0B0C0E.toInt()),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

        val hexPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x12FFD166
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        for (row in 0..8) {
            for (col in 0..6) {
                val cx = col * 190f + (if (row % 2 == 1) 95f else 0f)
                val cy = row * 170f
                c.drawCircle(cx, cy, 46f, hexPaint)
            }
        }

        val cardRect = RectF(64f, 84f, w - 64f, h - 84f)
        val cardFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                cardRect.left, cardRect.top, cardRect.right, cardRect.bottom,
                intArrayOf(0xE81A1E28.toInt(), 0xE012151C.toInt()),
                null,
                Shader.TileMode.CLAMP
            )
        }
        val cardStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x38FFFFFF
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        c.drawRoundRect(cardRect, 48f, 48f, cardFill)
        c.drawRoundRect(cardRect, 48f, 48f, cardStroke)

        val accent = snap.tier.accentHex.toInt()
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF6F7F9.toInt()
            textSize = 54f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF969BA6.toInt()
            textSize = 30f
        }
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accent
            textSize = 38f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }

        c.drawText("BotHive v0.8.0 · 创世蜂巢战报", 120f, 188f, titlePaint)
        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
        c.drawText("HIVE GENESIS TELEMETRY  ·  $dateStr", 120f, 238f, subPaint)

        drawPixelBixOnCanvas(c, 390f, 290f, 22f, accessory)

        c.drawText("LV.${snap.tier.level}  ${snap.tier.title}", 120f, 648f, accentPaint)
        c.drawText("当前蜂巢经验：${snap.xp} XP   ·   配饰：${accessory.label}", 120f, 700f, subPaint)

        val barBg = RectF(120f, 736f, w - 120f, 766f)
        val barFill = RectF(120f, 736f, 120f + (w - 240f) * snap.progress.coerceAtLeast(0.06f), 766f)
        c.drawRoundRect(barBg, 15f, 15f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26FFFFFF })
        c.drawRoundRect(barFill, 15f, 15f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent })

        val metrics = listOf(
            "调度工单" to "${snap.ticketsCount}",
            "接力流水线" to "${snap.pipelinesCount}",
            "记忆档案" to "${snap.memoriesCount}",
            "自造工具" to "${snap.forgedToolsCount}",
            "圆桌会议" to "${snap.warRoomsCount}",
            "盲测擂台" to "${snap.arenaMatchesCount}"
        )
        val tileBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1AFFFFFF }
        val tileStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x28FFFFFF
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF6F7F9.toInt()
            textSize = 56f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        metrics.forEachIndexed { idx, (label, value) ->
            val col = idx % 2
            val row = idx / 2
            val left = 120f + col * 435f
            val top = 820f + row * 155f
            val r = RectF(left, top, left + 405f, top + 130f)
            c.drawRoundRect(r, 28f, 28f, tileBg)
            c.drawRoundRect(r, 28f, 28f, tileStroke)
            c.drawText(label, left + 30f, top + 50f, subPaint)
            c.drawText(value, left + 30f, top + 106f, numPaint)
        }

        c.drawText("Built on Android · Titanium Liquid Glass + 8-bit Bix", 120f, h - 128f, subPaint)
        return bmp
    }

    private fun drawPixelBixOnCanvas(c: Canvas, ox: Float, oy: Float, u: Float, acc: BixAccessory) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun p(x: Float, y: Float, w: Float, h: Float, col: Int) {
            paint.color = col
            c.drawRect(ox + x * u, oy + y * u, ox + (x + w) * u, oy + (y + h) * u, paint)
        }
        val outline = 0xFF2B2118.toInt()
        val gold = 0xFFFFC83D.toInt()
        val goldLight = 0xFFFFE88A.toInt()
        val stripe = 0xFF4A3322.toInt()
        val coral = 0xFFFF8F5C.toInt()
        val wing = 0xFFEAF8FB.toInt()
        val wingEdge = 0xFF9AD3E3.toInt()
        val cheek = 0xFFFF9AA8.toInt()

        if (acc == BixAccessory.Cape) {
            p(1.6f, 6.2f, 2.0f, 5.2f, 0xFFD93B48.toInt())
            p(10.4f, 6.2f, 2.0f, 5.2f, 0xFFD93B48.toInt())
            p(2.4f, 10.6f, 9.2f, 1.8f, 0xFFB02533.toInt())
        }

        p(0f, 2f, 3f, 3f, wingEdge); p(0.6f, 2.5f, 2f, 2f, wing)
        p(11f, 2f, 3f, 3f, wingEdge); p(11.4f, 2.5f, 2f, 2f, wing)

        when (acc) {
            BixAccessory.Crown -> {
                p(3.5f, 0.4f, 1.4f, 2.2f, goldLight)
                p(6.3f, 0f, 1.4f, 2.6f, goldLight)
                p(9.1f, 0.4f, 1.4f, 2.2f, goldLight)
                p(3.5f, 1.8f, 7.0f, 1.1f, gold)
            }
            BixAccessory.CyberHalo -> {
                p(3.0f, 0.2f, 8.0f, 0.9f, 0xFF5CE1E6.toInt())
                p(4.2f, 1.1f, 5.6f, 0.5f, 0xFFC8FF00.toInt())
            }
            else -> {
                p(4f, 0f, 1f, 2f, coral); p(9f, 0f, 1f, 2f, coral)
                p(4f, 2f, 1f, 1f, outline); p(9f, 2f, 1f, 1f, outline)
            }
        }

        p(3f, 3f, 8f, 1f, outline); p(2f, 4f, 10f, 6f, outline)
        p(3f, 10f, 8f, 2f, outline); p(5f, 12f, 4f, 1f, outline)
        p(3f, 4f, 8f, 2f, goldLight); p(3f, 6f, 8f, 3f, gold)
        p(3f, 9f, 8f, 1.3f, stripe); p(4f, 10.3f, 6f, 1f, gold)

        p(3.2f, 7.6f, 1.2f, 0.9f, cheek); p(9.6f, 7.6f, 1.2f, 0.9f, cheek)
        p(4.7f, 6.0f, 1.3f, 1.5f, outline); p(8.0f, 6.0f, 1.3f, 1.5f, outline)
        p(4.9f, 6.1f, 0.5f, 0.5f, 0xFFFFFFFF.toInt()); p(8.2f, 6.1f, 0.5f, 0.5f, 0xFFFFFFFF.toInt())
        p(6.2f, 7.9f, 1.6f, 0.7f, outline)

        if (acc == BixAccessory.Shades) {
            p(3.2f, 5.8f, 7.6f, 0.6f, 0xFF14161A.toInt())
            p(3.7f, 6.2f, 2.8f, 1.4f, 0xFF14161A.toInt())
            p(7.5f, 6.2f, 2.8f, 1.4f, 0xFF14161A.toInt())
        } else if (acc == BixAccessory.Astronaut) {
            p(2.2f, 2.4f, 9.6f, 0.8f, 0xFFE6F4FA.toInt())
            p(2.2f, 2.4f, 0.8f, 7.0f, 0xFFE6F4FA.toInt())
            p(11.0f, 2.4f, 0.8f, 7.0f, 0xFFE6F4FA.toInt())
            p(3.0f, 3.2f, 8.0f, 5.4f, 0x385CE1E6)
        }
    }

    /** Saves the report card PNG into MediaStore Pictures/BotHive and opens the Android share sheet. */
    fun exportAndShareReport(ctx: Context): Result<String> = runCatching {
        val snap = snapshot()
        val bmp = renderReportBitmap(snap, BixPrefs.accessory)
        val fileName = "BotHive_Genesis_${System.currentTimeMillis()}.png"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/BotHive")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("无法创建相册图片条目")
            resolver.openOutputStream(uri)?.use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 96, out)
            } ?: error("无法写入图片流")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)

            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, "我的 BotHive v0.8.0 创世蜂巢战报：LV.${snap.tier.level} ${snap.tier.title}（${snap.xp} XP）")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(Intent.createChooser(intent, "分享蜂巢战报").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "已保存到相册 Pictures/BotHive/$fileName"
        } else {
            val outDir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: ctx.filesDir, "BotHive").apply { mkdirs() }
            val outFile = File(outDir, fileName)
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 96, fos)
            }
            "已保存战报到 ${outFile.name}"
        }
    }
}
