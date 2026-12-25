package dev.ide.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.activity.result.contract.ActivityResultContract
import dev.ide.ui.backend.TreeNode

/**
 * Small, self-contained host helpers split out of [MainActivity]: the "Save As"
 * document contract and the source-root search (the boot splash is LaunchSplash). None of them belong to the activity's
 * lifecycle, so they live here to keep [MainActivity] to bootstrap + the Compose host.
 */

/** Depth-first search for the first source root (a node carrying a source-root path) in the tree. */
internal fun firstSourceRoot(root: TreeNode): String? {
    root.sourceRootPath?.let { return it }
    for (child in root.children) firstSourceRoot(child)?.let { return it }
    return null
}

/**
 * "Save As" contract that derives the document MIME type from the file's own extension instead of a fixed
 * generic one. This is what keeps a collision-renamed export as `app-debug (1).apk` rather than
 * `app-debug.apk (1)`: DocumentsUI only splits off the extension before appending ` (n)` when the requested
 * MIME type maps back to the title's extension. With a mismatched type (e.g. `application/octet-stream` for an
 * `.apk`, which maps to `application/vnd.android.package-archive`) it treats the whole `app-debug.apk` as the
 * base name. Requesting `getMimeTypeFromExtension(ext) ?: octet-stream` mirrors exactly how the system
 * re-derives the type from the extension, so the two always agree and the ` (n)` lands before the extension.
 * Input is the suggested file name; result is the chosen document URI (or null if cancelled).
 */
internal class ExportDocumentContract : ActivityResultContract<String, android.net.Uri?>() {
    override fun createIntent(context: Context, input: String): Intent {
        val ext = input.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        return Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mime)
            .putExtra(Intent.EXTRA_TITLE, input)
    }

    override fun parseResult(resultCode: Int, intent: Intent?): android.net.Uri? =
        intent.takeIf { resultCode == Activity.RESULT_OK }?.data
}
