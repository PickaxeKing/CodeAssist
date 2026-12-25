package dev.ide.core.backend

/**
 * Puts this app's name into the lessons. The bundled catalog and the one the server sends both say
 * "CodeAssist"; renaming on the way out covers both and leaves `LearnContent` as upstream wrote it, so its
 * updates still merge. Going through the codec reaches every field at once, so an exercise's starter code,
 * solution and expected output always change together.
 */
internal class LearnBrand(private val from: String = "CodeAssist", private val to: String = "FuchsBau") {
    @Volatile
    private var last: Pair<LearnCatalogDef, LearnCatalogDef>? = null

    fun apply(catalog: LearnCatalogDef): LearnCatalogDef {
        last?.let { (source, renamed) -> if (source === catalog) return renamed }
        val renamed = runCatching { LearnCatalogCodec.decode(LearnCatalogCodec.encode(catalog).replace(from, to)) }
            .getOrDefault(catalog)
        last = catalog to renamed
        return renamed
    }
}
