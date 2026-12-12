package app.opengrok

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.9.0「瘦身」: skill injection is attached-only, and the update check is gated to 24 h. */
class V090SlimTest {
    private val big = "x".repeat(9_000)
    private val skills = listOf(
        Skill(id = "a", name = "写作规范", content = "A-CONTENT", description = "写文章时用"),
        Skill(id = "b", name = "代码审查", content = "B-CONTENT", description = "审 PR 时用"),
        Skill(id = "c", name = "长技能", content = big)
    )

    @Test
    fun attachedSkillsAreInjectedInFull() {
        val s = buildSkillSuffix(skills, listOf("a"))
        assertTrue(s.contains("A-CONTENT"))
        assertTrue(s.contains("## 技能：写作规范"))
    }

    @Test
    fun otherSkillsAreListedByNameOnly() {
        val s = buildSkillSuffix(skills, listOf("a"))
        assertFalse("unattached content must not be injected", s.contains("B-CONTENT"))
        assertTrue(s.contains("- 代码审查：审 PR 时用"))
        assertTrue(s.contains("use_skill"))
        assertFalse(s.contains(big.take(200)))
    }

    @Test
    fun attachedContentKeepsTheCap() {
        val s = buildSkillSuffix(skills, listOf("c"))
        assertTrue(s.contains("x".repeat(8_000)))
        assertFalse(s.contains("x".repeat(8_001)))
    }

    @Test
    fun noSkillsNoSuffix() {
        assertEquals("", buildSkillSuffix(emptyList(), emptyList()))
    }

    @Test
    fun updateCheckRunsAtMostOncePerDay() {
        val day = SkillUpdater.AUTO_INTERVAL_MS
        val now = 1_800_000_000_000L
        assertTrue(SkillUpdater.autoCheckDue(0L, now))
        assertFalse(SkillUpdater.autoCheckDue(now - 1_000L, now))
        assertFalse(SkillUpdater.autoCheckDue(now - day + 1, now))
        assertTrue(SkillUpdater.autoCheckDue(now - day, now))
        // A clock that moved backwards must not block checks forever.
        assertTrue(SkillUpdater.autoCheckDue(now + 60_000L, now))
    }
}
