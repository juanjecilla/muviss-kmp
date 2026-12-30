package com.codingpit.muviss.export

import androidx.core.content.FileProvider

/** Serves the last export to the app it was shared with (#1547). Its own class, so a library's `FileProvider` cannot collide with it in the merged manifest. */
class ExportFileProvider : FileProvider()
