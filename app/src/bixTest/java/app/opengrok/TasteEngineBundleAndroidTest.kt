package app.opengrok

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.UUID
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, shadows = [BixOsShadow::class])
class TasteEngineBundleAndroidTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun profile(previous: Skill? = null, seeded: Boolean = false): Context {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val folder = tmp.newFolder()
        if (seeded) {
            val entries = JSONArray()
            if (previous != null) entries.put(JSONObject().put("id", previous.id).put("name", previous.name)
                .put("description", previous.description).put("content", previous.content))
            File(folder, "state.json").writeText(JSONObject().put("skillsSeeded", true).put("skills", entries).toString())
        }
        return object : ContextWrapper(base) {
            private val prefix = "taste55-fixture-" + UUID.randomUUID().toString()
            override fun getFilesDir(): File = folder
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
                super.getSharedPreferences("$prefix-${name.orEmpty()}", mode)
        }
    }

    private fun Store.taste(): Skill? = skills.singleOrNull { it.id == TasteEngineBundle.ID }
    private fun priorStock() = PRESET_SKILLS.single { it.id == TasteEngineBundle.ID }

    @Test fun freshProfileLoadsOfficialOfflineSkillAndReadsItsActualCatalog() {
        val ctx = profile()
        val store = Store(ctx)
        try {
            val taste = store.taste()!!
            assertEquals("5.5.0", SkillUpdater.installedVersion(ctx))
            assertTrue(taste.content.contains("# Taste Engine v5.5.0"))
            assertFalse(taste.content.contains("hooks:"))
            val index = TasteEngineBundle.supportingText(ctx, taste, "data/styles.json", "")!!
            assertEquals(29, index.lineSequence().count { it.startsWith("- ") })
            assertTrue(index.contains("loom-selvedge · 经纬织场"))
            val loom = JSONObject(TasteEngineBundle.supportingText(ctx, taste, "data/styles.json", "loom-selvedge")!!)
            assertEquals("assets/styles/loom-selvedge.html", loom.getString("specimen"))
            assertNotNull(TasteEngineBundle.supportingText(ctx, taste, "references/21-art-direction-review.md", ""))
            assertTrue(TasteEngineBundle.supportingText(ctx, taste, loom.getString("specimen"), "")!!.contains("Loom"))
            assertNull(TasteEngineBundle.supportingText(ctx, taste, "references/../SKILL.md", ""))
            assertNull(TasteEngineBundle.supportingText(ctx, taste, "scripts/slop-check.mjs", ""))
            assertNull(TasteEngineBundle.supportingText(ctx, taste, "data/styles.json", "../secrets"))
        } finally { store.scope.cancel() }
    }

    @Test fun untouchedV51StockIsUpgradedButLocalEditsStayByteForByte() {
        val original = priorStock()
        assertTrue(TasteEngineBundle.isLegacyStock(original))
        val oldCtx = profile(original, seeded = true)
        val oldStore = Store(oldCtx)
        try {
            assertEquals(TasteEngineBundle.stock(oldCtx), oldStore.taste())
            assertEquals("5.5.0", SkillUpdater.installedVersion(oldCtx))
        } finally { oldStore.scope.cancel() }
        for (edited in listOf(original.copy(content = original.content + "\n用户的原创要求"),
            original.copy(description = "用户的本地说明"), original.copy(name = "我的审美技能"))) {
            val ctx = profile(edited, seeded = true)
            val store = Store(ctx)
            try {
                assertEquals(edited, store.taste())
                assertEquals("5.1.0", SkillUpdater.installedVersion(ctx))
                assertNull(TasteEngineBundle.supportingText(ctx, edited, "data/styles.json", ""))
            } finally { store.scope.cancel() }
        }
    }

    @Test fun previouslyDeletedBuiltinIsNotSilentlyRestored() {
        val store = Store(profile(seeded = true))
        try { assertNull(store.taste()) } finally { store.scope.cancel() }
    }
}
