package dev.ide.ui.screens

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The UI finds and reads its backend-text tables the way the app does: through the Compose resources. */
class BackendTextTablesTest {

    @Test
    fun theGermanTableLoadsFromTheResources() = runBlocking {
        val de = BackendTextTables.load("de")
        assertTrue(de.entries.size > 500, "the German table should load, got ${de.entries.size} entries")
        assertEquals("Kotlin-Konsolen-App", de.translate("Kotlin Console App"))
    }

    /** Upstream's other tables stay in the source tree and out of the build. */
    @Test
    fun aTableThatIsNotPackedLoadsAsNothing() = runBlocking {
        for (language in listOf("ar", "es", "id", "ja", "pt", "ru", "zh")) {
            assertTrue(BackendTextTables.load(language).isEmpty, "$language should not be packed")
        }
    }

    @Test
    fun aLanguageWithoutATableShowsTheEnglish() = runBlocking {
        assertTrue(BackendTextTables.load("en").isEmpty)
        assertEquals("Kotlin Console App", BackendTextTables.load("xx").tr("Kotlin Console App"))
    }

    @Test
    fun callsInPlainArabicTextStayLeftToRight() {
        val lri = '\u2066'; val pdi = '\u2069'
        assertEquals("نقطة دخول ${lri}main()$pdi.", isolateLatinCalls("نقطة دخول main()."))
        assertEquals("مصفوفة ${lri}int[]$pdi و`run()`", isolateLatinCalls("مصفوفة int[] و`run()`"))
        assertEquals("بلا أقواس", isolateLatinCalls("بلا أقواس"))
    }

    @Test
    fun inlineCodeSpansAreIsolatedForRtl() {
        assertEquals("استخدم `\u2066println(...)\u2069` هنا", isolateCodeSpans("استخدم `println(...)` هنا"))
    }
}
