package dev.ide.android
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.activity.result.contract.ActivityResultContract
import dev.ide.ui.backend.TreeNode

internal fun initAds(context: Context) {}

/** Depth-first search for the first source root (a node carrying a source-root path) in the tree. */
internal fun firstSourceRoot(root: TreeNode): String? {
    root.sourceRootPath?.let { return it }
    for (child in root.children) firstSourceRoot(child)?.let { return it }
    return null
}

/**
 * "Save As" contract that derives the document MIME type from the file's own extension instead of a fixed
 * generic one. Input is the suggested file name; result is the chosen document URI (or null if cancelled).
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
