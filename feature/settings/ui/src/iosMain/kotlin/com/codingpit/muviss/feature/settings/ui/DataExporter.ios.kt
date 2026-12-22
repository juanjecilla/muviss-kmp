package com.codingpit.muviss.feature.settings.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.uikit.LocalUIViewController
import com.codingpit.muviss.core.common.erase.DataEraseFence
import com.codingpit.muviss.core.common.erase.IosExportedFiles
import com.codingpit.muviss.core.designsystem.share.presentShareSheet
import platform.Foundation.NSURL
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIViewController

/**
 * Writes the export to a temp file ([IosExportedFiles]) and hands it to the system share sheet
 * (`UIActivityViewController`) — same "let the OS pick a destination" as
 * the Android `ACTION_SEND` chooser, but sharing a real file (so the
 * receiving app/AirDrop/Files sees a proper `.json` with [fileName]) rather
 * than plain text.
 */
private class IosDataExporter(private val host: UIViewController) : DataExporter {
    private val files = IosExportedFiles()

    override suspend fun export(export: DataEraseFence.Guarded<String>, fileName: String) {
        // Null when erased since it was read: there is nothing left to hand over.
        val filePath = files.write(export, fileName) ?: return
        val fileUrl = NSURL.fileURLWithPath(filePath)
        // Anchored for iPad and presented from the top controller by the shared presenter.
        // No usable window after the write: nothing was shown, so the hand-off failed and the screen says so.
        check(presentShareSheet(UIActivityViewController(activityItems = listOf(fileUrl), applicationActivities = null), host)) {
            "Could not present the share sheet"
        }
    }
}

@Composable
actual fun rememberDataExporter(): DataExporter {
    val host = LocalUIViewController.current
    return remember(host) { IosDataExporter(host) }
}
