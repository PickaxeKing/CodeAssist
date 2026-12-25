package dev.ide.build

import org.gradle.api.Project
import org.gradle.api.file.Directory
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Sync

/**
 * The languages FuchsBau ships: English (`values`, the source) and German. Upstream's other translations stay in
 * the source tree untouched, so merging from upstream never conflicts over them; they are just never compiled in.
 */
private val KEPT_LANGUAGES = setOf("de")

/**
 * `src/commonMain/composeResources` without the languages that are not shipped. Hand it to the Compose plugin:
 * `compose.resources { customDirectory("commonMain", keptLanguageResources()) }`.
 *
 * Filtering here, before the `Res` class is generated, matters: a language that is only missing from the APK would
 * still be listed there, and a device set to it would crash on the missing file instead of falling back to English.
 */
fun Project.keptLanguageResources(): Provider<Directory> {
    val out = layout.buildDirectory.dir("keptLanguageResources")
    // `map`, not `flatMap`: only that keeps the task as the directory's producer, so consumers depend on it.
    return tasks.register("keptLanguageResources", Sync::class.java) {
        description = "Copies the Compose resources without the translations this build does not ship."
        from("src/commonMain/composeResources") {
            exclude { file ->
                val folder = file.relativePath.segments.firstOrNull().orEmpty()
                val table = Regex("backend-([a-z]+)\\.json").matchEntire(file.name)
                (folder.startsWith("values-") && folder.removePrefix("values-") !in KEPT_LANGUAGES) ||
                    (table != null && table.groupValues[1] !in KEPT_LANGUAGES)
            }
        }
        into(out)
    }.map { out.get() }
}
