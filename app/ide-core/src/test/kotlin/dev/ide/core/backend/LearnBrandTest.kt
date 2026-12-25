package dev.ide.core.backend

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LearnBrandTest {
    private val brand = LearnBrand()
    // LearnContent builds a new catalog on every access; the store hands out one and keeps it.
    private val upstream = LearnContent.catalog
    private val renamed = brand.apply(upstream)

    @Test
    fun noLessonNamesTheUpstreamApp() {
        val text = LearnCatalogCodec.encode(renamed)
        assertFalse("CodeAssist" in text)
        assertTrue("FuchsBau" in text)
    }

    @Test
    fun onlyTheNameChanges() {
        assertEquals(
            LearnCatalogCodec.encode(LearnContent.catalog).replace("CodeAssist", "FuchsBau"),
            LearnCatalogCodec.encode(renamed),
        )
        assertEquals(LearnContent.tracks.map { it.id }, renamed.tracks.map { it.id })
        assertEquals(LearnContent.tracks.map { it.lessons.size }, renamed.tracks.map { it.lessons.size })
    }

    @Test
    fun theSameCatalogIsRenamedOnce() = assertSame(renamed, brand.apply(upstream))
}
