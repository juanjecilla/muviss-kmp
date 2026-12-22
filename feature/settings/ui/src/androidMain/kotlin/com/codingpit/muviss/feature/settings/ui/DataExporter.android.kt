package com.codingpit.muviss.feature.settings.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import com.codingpit.muviss.core.common.erase.AndroidExportedFiles
import com.codingpit.muviss.core.common.erase.DataEraseFence

/**
 * Writes the JSON to a file in the app's cache and shares its `content://` URI
 * through the system share sheet. The text itself must never go in the intent
 * (#1547): an intent travels through a Binder buffer of about 1 MB, and a large
 * library is several times that, which crashed the app.
 *
 * The receiver may read this one file and nothing else: the provider is not
 * exported, and the read grant travels with the intent. The grant follows
 * `ClipData`, which the chooser copies; `EXTRA_STREAM` is what receivers read.
 */
private class AndroidDataExporter(private val context: Context) : DataExporter {
    private val files = AndroidExportedFiles(context.cacheDir)

    override suspend fun export(export: DataEraseFence.Guarded<String>, fileName: String) {
        // Erased since it was read: there is nothing left to hand over.
        val file = files.write(export, fileName) ?: return
        // The authority is declared in :app:androidApp's manifest, on the export provider.
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.exports", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_SUBJECT, fileName)
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri(fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Export Muviss data").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

@Composable
actual fun rememberDataExporter(): DataExporter {
    val context = LocalContext.current
    return remember(context) { AndroidDataExporter(context) }
}
