package com.pooldrive.app

import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Fetches a file with the app's own saved access, so no browser or account picker is needed. */
object Opener {
    suspend fun intent(c: Context, pool: Pool, file: DriveFile): Intent {
        val (url, auth) = Cloud.download(c, pool, file)
        val kind = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(file.name.substringAfterLast('.', "").lowercase()).orEmpty()
        if (kind.startsWith("video/") || kind.startsWith("audio/")) {
            return Intent(c, PlayerActivity::class.java).putExtra("url", url).putExtra("auth", auth)
        }
        val local = withContext(Dispatchers.IO) {
            val root = File(c.cacheDir, "open")
            val folder = File(root, pool.key(file).hashCode().toString())
            val name = file.name.replace('/', '_').trimStart('.').ifEmpty { "file" }
            val target = File(folder, name)
            if (!target.exists() || target.length() != file.size) {
                // Keep only one opened file, so the cache doesn't fill the phone.
                root.deleteRecursively()
                folder.mkdirs()
                val part = File(folder, "download.part")
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 30_000
                connection.readTimeout = 120_000
                if (auth.isNotEmpty()) connection.setRequestProperty("Authorization", auth)
                if (connection.responseCode !in 200..299) throw IOException("Could not open: error ${connection.responseCode}")
                connection.inputStream.use { input ->
                    part.outputStream().use { out ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            ensureActive()
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                        }
                    }
                }
                if (!part.renameTo(target)) throw IOException("Could not save the file.")
            }
            target
        }
        val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(local.extension.lowercase()) ?: "*/*"
        val uri = FileProvider.getUriForFile(c, "${c.packageName}.files", local)
        return Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
