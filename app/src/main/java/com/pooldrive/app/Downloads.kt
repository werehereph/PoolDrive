package com.pooldrive.app

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import java.io.File

/** Hands files to Android's download manager, so they keep downloading after the app is closed. */
object Downloads {
    /** [taken] holds names already used in this batch, so same-named files don't overwrite each other. */
    suspend fun start(c: Context, pool: Pool, file: DriveFile, taken: MutableSet<String>) {
        val (url, auth) = Cloud.download(c, pool, file)
        val name = freeName(file.name, taken)
        val request = DownloadManager.Request(Uri.parse(url))
            .apply { if (auth.isNotEmpty()) addRequestHeader("Authorization", auth) }
            .setTitle(name)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "PoolDrive/$name")
        c.getSystemService(DownloadManager::class.java).enqueue(request)
    }

    private fun freeName(original: String, taken: MutableSet<String>): String {
        val clean = original.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimStart('.').ifEmpty { "file" }
        val dot = clean.lastIndexOf('.')
        val base = if (dot > 0) clean.substring(0, dot) else clean
        val ext = if (dot > 0) clean.substring(dot) else ""
        val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "PoolDrive")
        var name = clean
        var n = 2
        while (name.lowercase() in taken || File(folder, name).exists()) name = "$base ($n)$ext".also { n++ }
        taken.add(name.lowercase())
        return name
    }
}
